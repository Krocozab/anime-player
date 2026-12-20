package com.example.anidld

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

class DownloadService : Service() {
    companion object {
        const val ACTION_START = "com.example.anidld.START"
        const val ACTION_CANCEL = "com.example.anidld.CANCEL"
        const val EXTRA_CHANNEL = "channel"
        const val EXTRA_ANIME = "anime"
        const val BROADCAST = "com.example.anidld.STATUS"
        const val EXTRA_TEXT = "text"
        const val EXTRA_PROGRESS = "progress"
        const val EXTRA_DONE = "done"
        const val EXTRA_FROM_QUEUE = "from_queue"
        private const val CHANNEL_ID = "anidld_downloads"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var cancelled = false
    private var downloadJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                if (downloadJob?.isActive == true) return START_NOT_STICKY
                cancelled = false
                startForeground(1, notification("Запуск...", 0))
                val channel = intent.getStringExtra(EXTRA_CHANNEL).orEmpty()
                val anime = intent.getStringExtra(EXTRA_ANIME).orEmpty()
                val fromQueue = intent.getBooleanExtra(EXTRA_FROM_QUEUE, false)
                downloadJob = scope.launch { runDownload(channel, anime, fromQueue) }
            }

            ACTION_CANCEL -> {
                cancelled = true
                DownloadQueue.take()
                downloadJob?.cancel()
                sendStatus("Отменено", -1, done = true)
                stopForeground(Service.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        cancelled = true
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun runDownload(channelRaw: String, animeRaw: String, fromQueue: Boolean) {
        try {
            val channel = TelegramScraper.normalizeChannel(channelRaw)
            if (channel.isBlank()) throw IOException("Укажите канал")
            val anime = animeRaw.trim()

            val prefs = getSharedPreferences("anidld", MODE_PRIVATE)
            val loggedIn = prefs.getBoolean(LoginActivity.KEY_LOGGED_IN, false)
            val apiId = prefs.getInt(LoginActivity.KEY_API_ID, 0)
            val apiHash = prefs.getString(LoginActivity.KEY_API_HASH, "").orEmpty()

            val episodes: List<EpisodeParser.Episode> = if (fromQueue) {
                DownloadQueue.take()
            } else {
                if (loggedIn && (apiId == 0 || apiHash.isBlank())) {
                    throw IOException("Нужен вход в Telegram (api_id / api_hash)")
                }

                sendStatus("Ищу видео на канале @$channel...", -1)

                val fetched = if (loggedIn) {
                    val messages = TgTdlib.fetchMessages(this, apiId, apiHash, channel) { text ->
                        sendStatus(text, -1)
                    }
                    EpisodeParser.parse<TgTdlib.Message>(messages, anime) { msg ->
                        EpisodeParser.Location(fileId = msg.fileId)
                    }
                } else {
                    val messages = TelegramScraper.fetchMessages(channel, 80) { page, found ->
                        sendStatus("Страница $page · сообщений: $found", -1)
                    }
                    EpisodeParser.parse(messages, anime) { EpisodeParser.Location(url = it.videoUrl) }
                }

                if (fetched.isEmpty()) {
                    val hint = if (anime.isNotBlank()) {
                        "По названию «$anime» на канале @$channel ничего не найдено."
                    } else {
                        "Видео с сериями не найдено."
                    }
                    sendStatus("$hint Ожидаемый формат: «Название ✔️ N серия M сезон».", 0, done = true)
                    return
                }
                fetched
            }

            if (episodes.isEmpty()) {
                sendStatus("Нет серий для скачивания", 0, done = true)
                return
            }

            val folderAnime = anime.ifBlank { episodes.first().title }.ifBlank { "Аниме" }
            sendStatus("Серий к загрузке: ${episodes.size}. Папка: $folderAnime", -1)

            var completed = 0
            for (episode in episodes) {
                ensureDownloadActive()
                val episodeFolder = anime.ifBlank { episode.title }
                val label = "Сезон ${episode.season} · Серия ${episode.number}"

                if (MediaStoreHelper.exists(this, episodeFolder, episode.season, episode.number)) {
                    completed++
                    sendStatus("$label — уже есть, пропуск ($completed/${episodes.size})", pct(completed, episodes.size))
                    continue
                }

                sendStatus("$label — загрузка ($completed/${episodes.size})", pct(completed, episodes.size))
                val target = MediaStoreHelper.open(this, episodeFolder, episode.season, episode.number)
                var finished = false

                try {
                    if (episode.location.fileId != 0) {
                        TgTdlib.downloadToFile(
                            this,
                            apiId,
                            apiHash,
                            episode.location.fileId,
                            target,
                            { progress -> sendStatus("$label — $progress%", progress) },
                            { cancelled }
                        )
                        finished = true
                    } else {
                        val url = episode.location.url
                            ?: throw IOException("У видео нет ссылки")
                        val request = Request.Builder().url(url).build()
                        client.newCall(request).execute().use { response ->
                            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                            val body = response.body ?: throw IOException("Пустой ответ сервера")
                            val total = body.contentLength()
                            val buffer = ByteArray(64 * 1024)
                            var downloaded = 0L
                            var lastReport = 0L

                            body.byteStream().use { input ->
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read == -1) break
                                    if (cancelled) throw IOException("Отменено")
                                    target.stream.write(buffer, 0, read)
                                    downloaded += read
                                    if (total > 0 && downloaded - lastReport >= total / 20) {
                                        lastReport = downloaded
                                        val progress = (downloaded * 100 / total).toInt().coerceIn(0, 99)
                                        sendStatus("$label — $progress%", progress)
                                    }
                                }
                            }
                        }
                        target.finish(true)
                        finished = true
                    }
                    completed++
                    sendStatus("$label — готово ($completed/${episodes.size})", pct(completed, episodes.size))
                } catch (e: Exception) {
                    if (!finished) target.finish(false)
                    if (e is CancellationException || cancelled) throw e
                    sendStatus("$label — ошибка: ${e.message}", pct(completed, episodes.size))
                }
            }

            if (cancelled) {
                sendStatus("Отменено", -1, done = true)
            } else {
                sendStatus("Готово! Загружено $completed из ${episodes.size}", 100, done = true)
            }
        } catch (e: CancellationException) {
            cancelled = true
        } catch (e: Exception) {
            if (cancelled) {
                sendStatus("Отменено", -1, done = true)
                return
            }
            sendStatus("Ошибка: ${e.message}", -1, done = true)
        } finally {
            downloadJob = null
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun pct(done: Int, total: Int): Int =
        if (total == 0) 0 else (done * 100 / total).coerceIn(0, 100)

    private suspend fun ensureDownloadActive() {
        coroutineContext.ensureActive()
        if (cancelled) throw CancellationException("Отменено")
    }

    private fun sendStatus(text: String, progress: Int, done: Boolean = false) {
        val broadcast = Intent(BROADCAST)
            .setPackage(packageName)
            .putExtra(EXTRA_TEXT, text)
            .putExtra(EXTRA_PROGRESS, progress)
            .putExtra(EXTRA_DONE, done)
        sendBroadcast(broadcast)

        if (progress >= 0) {
            getSystemService(NotificationManager::class.java).notify(1, notification(text, progress))
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Загрузка аниме",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun notification(text: String, progress: Int): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("Аниме-загрузчик")
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
        if (progress >= 0) builder.setProgress(100, progress, false)
        return builder.build()
    }
}
