package com.example.anidld

import android.content.Context
import android.os.Build
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** TDLib-based source: works for channels that hide their public web preview. */
object TgTdlib {
    data class Message(
        override val text: String,
        override val messageId: Long,
        val fileId: Int,
        val fileSize: Long
    ) : EpisodeParser.Source {
    }

    private var cachedClient: Client? = null
    private var cachedKey: Pair<Int, String>? = null

    private fun databaseDir(context: Context): File {
        val dir = File(context.filesDir, "tdlib")
        dir.mkdirs()
        return dir
    }

    @Synchronized
    fun clientFor(context: Context, apiId: Int, apiHash: String): Client {
        val key = apiId to apiHash
        if (cachedClient != null && cachedKey == key) return cachedClient!!

        val client = Client.create({ }, { }, { })
        val base = databaseDir(context)
        val db = File(base, "db")
        val files = File(base, "files")
        db.mkdirs()
        files.mkdirs()

        val params = TdApi.SetTdlibParameters().apply {
            useTestDc = false
            databaseDirectory = db.absolutePath
            filesDirectory = files.absolutePath
            databaseEncryptionKey = null
            useFileDatabase = true
            useChatInfoDatabase = true
            useMessageDatabase = true
            useSecretChats = false
            this.apiId = apiId
            this.apiHash = apiHash
            systemLanguageCode = "ru"
            deviceModel = "Android"
            systemVersion = Build.VERSION.RELEASE
            applicationVersion = "1.0"
        }
        client.send(params, { result ->
            if (result is TdApi.Error) {
                android.util.Log.e("TgTdlib", "setTdlibParameters: ${result.code} ${result.message}")
            }
        }, { error -> android.util.Log.e("TgTdlib", "init error", error) })

        cachedClient = client
        cachedKey = key
        return client
    }

    suspend fun <T : TdApi.Object> send(client: Client, function: TdApi.Function<T>): T =
        suspendCancellableCoroutine { continuation ->
            client.send(function, object : Client.ResultHandler {
                override fun onResult(result: TdApi.Object) {
                    if (result is TdApi.Error) {
                        continuation.resumeWithException(
                            IOException("Telegram: ${result.code} ${result.message}")
                        )
                    } else {
                        @Suppress("UNCHECKED_CAST")
                        continuation.resume(result as T)
                    }
                }
            })
        }

    suspend fun authState(client: Client): TdApi.AuthorizationState =
        send(client, TdApi.GetAuthorizationState())

    suspend fun waitForReady(client: Client, timeoutMs: Long = 20_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (authState(client) is TdApi.AuthorizationStateReady) return
            delay(300)
        }
        throw IOException("Таймаут ожидания входа в Telegram")
    }

    suspend fun fetchMessages(
        context: Context,
        apiId: Int,
        apiHash: String,
        channel: String,
        onStatus: (String) -> Unit
    ): List<Message> {
        if (apiId == 0 || apiHash.isBlank()) throw IOException("Сначала войдите в Telegram")
        val client = clientFor(context, apiId, apiHash)
        if (authState(client) !is TdApi.AuthorizationStateReady) {
            throw IOException("Нужен вход в Telegram")
        }

        val username = if (channel.startsWith("@")) channel else "@$channel"
        val chat = send(client, TdApi.SearchPublicChat(username))
        onStatus("Канал найден: ${chat.title}")

        val result = mutableListOf<Message>()
        var fromMessageId = 0L
        for (page in 0 until 120) {
            val history = send(client, TdApi.GetChatHistory(chat.id, fromMessageId, 0, 100, false))
            if (history.messages.isEmpty()) break
            val previousMessageId = fromMessageId
            for (message in history.messages) {
                fromMessageId = message.id
                val content = message.content as? TdApi.MessageVideo ?: continue
                val file = content.video?.video ?: continue
                result.add(
                    Message(
                        text = content.caption?.text ?: "",
                        messageId = message.id,
                        fileId = file.id,
                        fileSize = file.size
                    )
                )
            }
            onStatus("Страница ${page + 1}: видео найдено ${result.size}")
            if (fromMessageId == previousMessageId) break
        }
        return result.distinctBy { it.messageId }.sortedByDescending { it.messageId }
    }

    suspend fun downloadToFile(
        context: Context,
        apiId: Int,
        apiHash: String,
        fileId: Int,
        target: VideoTarget,
        onProgress: (Int) -> Unit,
        isCancelled: () -> Boolean
    ) {
        val client = clientFor(context, apiId, apiHash)
        if (authState(client) !is TdApi.AuthorizationStateReady) {
            throw IOException("Нужен вход в Telegram")
        }

        client.send(TdApi.DownloadFile(fileId, 32, 0, 0, false), { })

        val deadline = System.currentTimeMillis() + 20 * 60 * 1000
        var lastProgress = -1
        var lastFile: TdApi.File? = null
        while (System.currentTimeMillis() < deadline) {
            if (isCancelled()) throw IOException("Отменено")
            val file = send(client, TdApi.GetFile(fileId))
            lastFile = file
            val total = file.expectedSize
            val downloaded = file.local?.downloadedSize ?: 0
            if (total > 0) {
                val progress = (downloaded * 100 / total).toInt().coerceIn(0, 99)
                if (progress != lastProgress) {
                    lastProgress = progress
                    onProgress(progress)
                }
            }
            if (file.local?.isDownloadingCompleted == true) break
            delay(500)
        }

        if (isCancelled()) throw IOException("Отменено")

        if (lastFile?.local?.isDownloadingCompleted != true) {
            client.send(TdApi.CancelDownloadFile(fileId, false), { })
            throw IOException("Истекло время загрузки видео")
        }

        val path = lastFile?.local?.path?.takeIf { it.isNotBlank() && File(it).exists() }
            ?: throw IOException("Видео не скачалось")
        File(path).inputStream().use { input -> input.copyTo(target.stream) }
        target.finish(true)
    }
}
