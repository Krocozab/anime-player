package com.example.anidld

import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Reads a PUBLIC Telegram channel through its web preview (t.me/s/<channel>).
 * No login, no MTProto library needed. The preview contains direct video URLs.
 */
object TelegramScraper {
    data class RawMessage(
        val id: Long,
        override val text: String,
        val videoUrl: String?
    ) : EpisodeParser.Source {
        override val messageId: Long get() = id
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .build()

    fun normalizeChannel(input: String): String {
        var s = input.trim()
        s = s.replace(Regex("^https?://t\\.me/", RegexOption.IGNORE_CASE), "")
        s = s.replace(Regex("^t\\.me/", RegexOption.IGNORE_CASE), "")
        s = s.removePrefix("@")
        s = s.removePrefix("s/")
        s = s.substringBefore("/").substringBefore("?").substringBefore("#")
        return s.trim()
    }

    fun fetchMessages(
        channel: String,
        maxPages: Int = 60,
        onPage: (page: Int, found: Int) -> Unit = { _, _ -> }
    ): List<RawMessage> {
        val all = LinkedHashMap<Long, RawMessage>()
        var before: String? = null
        var page = 0

        while (page < maxPages) {
            page++
            val url = "https://t.me/s/$channel" + (before?.let { "?before=$it" } ?: "")
            val request = Request.Builder()
                .url(url)
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
                )
                .build()

            val html = client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code} при чтении $url")
                // Если канал закрыл публичный предпросмотр, Telegram редиректит
                // с /s/... на обычную страницу канала — сообщений там нет
                val finalUrl = response.request.url.toString()
                if (!finalUrl.contains("/s/")) {
                    throw IOException(
                        "Канал @$channel закрыл публичный предпросмотр. " +
                            "Нужен вход в Telegram через аккаунт."
                    )
                }
                response.body?.string() ?: throw IOException("Пустой ответ от Telegram")
            }

            val doc = Jsoup.parse(html)
            for (wrap in doc.select("div.tgme_widget_message_wrap")) {
                val post = wrap.selectFirst("[data-post]")?.attr("data-post") ?: continue
                val id = post.substringAfterLast("/").toLongOrNull() ?: continue
                val text = wrap.selectFirst(".tgme_widget_message_text")?.text()?.trim() ?: ""
                val video = wrap.selectFirst("video.tgme_widget_message_video[src]")
                    ?.attr("src")
                    ?.takeIf { it.startsWith("http") }
                all.putIfAbsent(id, RawMessage(id, text, video))
            }

            onPage(page, all.size)

            val prev = doc.selectFirst("link[rel=prev]")?.attr("href")
            val nextBefore = prev?.substringAfter("before=", "")?.takeWhile { it.isDigit() }
            if (nextBefore.isNullOrBlank() || nextBefore == before) break
            before = nextBefore
        }

        return all.values.sortedByDescending { it.id }
    }
}
