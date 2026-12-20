package com.example.anidld

import java.io.Serializable

/** Parses titles like:  Код гиас ✔️ 10 серия 2 сезон  */
object EpisodeParser {
    interface Source {
        val text: String
        val messageId: Long
    }

    data class Location(val url: String? = null, val fileId: Int = 0)

    data class Episode(
        val season: Int,
        val number: Int,
        val title: String,
        val messageId: Long,
        val location: Location
    ) : Serializable

    // "Название ✔️ 10 серия 2 сезон"
    private val ruEpisodeSeason = Regex(
        "(?i)(.*?)[\\s,.;:**]*[✔✓️]*[\\s:–-]*(\\d{1,3})\\s*сери(?:я|и|ю|й)?[\\s,.;:-]*(\\d{1,2})\\s*сезон(?:а|у|ов)?"
    )

    // "Название ✔️ 2 сезон 10 серия"
    private val ruSeasonEpisode = Regex(
        "(?i)(.*?)[\\s,.;:**]*[✔✓️]*[\\s:–-]*(\\d{1,2})\\s*сезон(?:а|у|ов)?[\\s,.;:-]*(\\d{1,3})\\s*сери(?:я|и|ю|й)?"
    )

    // "Название S02E10" / "Название 2x10"
    private val enPattern = Regex(
        "(?i)(.*?)[\\s,.;:-]*[✔✓️]*[\\s:–-]*S(\\d{1,2})[\\s.-]*E(\\d{1,3})"
    )

    private val enAltPattern = Regex("(?i)(.*?)[\\s,.;:-]*(\\d{1,2})x(\\d{1,3})")

    fun <T : Source> parse(
        messages: List<T>,
        requestedAnime: String,
        locator: (T) -> Location
    ): List<Episode> {
        val parsed = mutableListOf<Episode>()

        for (message in messages) {
            val text = message.text.replace('\u00a0', ' ').replace(Regex("\\s+"), " ").trim()

            val values: MatchResult
            val season: Int
            val number: Int

            val m1 = ruEpisodeSeason.find(text)
            val m2 = ruSeasonEpisode.find(text)
            val m3 = enPattern.find(text)
            val m4 = enAltPattern.find(text)

            when {
                m1 != null -> {
                    values = m1
                    number = m1.groupValues[2].toInt()
                    season = m1.groupValues[3].toInt()
                }
                m2 != null -> {
                    values = m2
                    season = m2.groupValues[2].toInt()
                    number = m2.groupValues[3].toInt()
                }
                m3 != null -> {
                    values = m3
                    season = m3.groupValues[2].toInt()
                    number = m3.groupValues[3].toInt()
                }
                m4 != null -> {
                    values = m4
                    season = m4.groupValues[2].toInt()
                    number = m4.groupValues[3].toInt()
                }
                else -> continue
            }

            val title = cleanName(values.groupValues[1])
            val effectiveSeason = if (season < 1) 1 else season
            if (number < 1) continue
            parsed.add(
                Episode(effectiveSeason, number, title, message.messageId, locator(message))
            )
        }

        val result = if (requestedAnime.isBlank()) {
            parsed
        } else {
            val query = normalizeForCompare(requestedAnime)
            parsed.filter { episode ->
                val name = normalizeForCompare(episode.title)
                name.contains(query) || query.contains(name)
            }
        }

        return result.sortedWith(compareBy<Episode> { it.season }.thenBy { it.number })
    }

    /** Из «Монстр ✔ 3 серия 1 сезон» вернёт «Монстр». */
    fun extractAnimeName(input: String): String {
        val text = input.replace('\u00a0', ' ').replace(Regex("\\s+"), " ").trim()
        val match = ruEpisodeSeason.find(text)
            ?: ruSeasonEpisode.find(text)
            ?: enPattern.find(text)
            ?: enAltPattern.find(text)
        return if (match != null) cleanName(match.groupValues[1]) else cleanName(text)
    }

    fun sanitizeFolder(name: String): String {
        val cleaned = name.replace(Regex("[\\\\/:*?\"<>|\r\n\t]"), " ").trim().trim('.')
        return cleaned.ifBlank { "Аниме" }
    }

    private fun cleanName(raw: String): String {
        var name = raw.trim()
        name = name.trim(' ', '✔', '✓', '\uFE0F', '-', '—', ':', ',', '.', ';', '*')
        name = name.trim()
        return name.ifBlank { "Аниме" }
    }

    private fun normalizeForCompare(value: String): String =
        value.lowercase().replace(Regex("[^a-zа-я0-9]+"), "")
}
