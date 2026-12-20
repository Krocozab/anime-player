package com.example.anidld

/** Временное хранилище выбранных пользователем серий между экраном и сервисом загрузки. */
object DownloadQueue {
    @Volatile
    private var episodes: List<EpisodeParser.Episode> = emptyList()

    fun set(list: List<EpisodeParser.Episode>) {
        episodes = list
    }

    fun take(): List<EpisodeParser.Episode> {
        val result = episodes
        episodes = emptyList()
        return result
    }

    val isEmpty: Boolean get() = episodes.isEmpty()
    val size: Int get() = episodes.size
}
