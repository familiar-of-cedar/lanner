package com.droiddeck.launcher.settings

/** Finds settings by title, synonym, description, section or id. Every word of the query has to match something. */
object SettingsSearch {
    fun search(settings: List<Setting>, query: String, titleOf: (Setting) -> String = { it.title }): List<Setting> {
        val words = query.lowercase().split(Regex("[\\s,]+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return settings
        return settings.mapNotNull { s ->
            val title = titleOf(s).lowercase()
            val synonyms = s.synonyms.map { it.lowercase() }
            val description = s.description.lowercase()
            val section = SettingsRegistry.sections.firstOrNull { it.id == s.section }?.title.orEmpty().lowercase()
            val id = s.id.lowercase()
            var total = 0
            for (w in words) {
                val score = when {
                    title.startsWith(w) -> 100
                    title.split(' ').any { it.startsWith(w) } -> 80
                    title.contains(w) -> 60
                    synonyms.any { it.startsWith(w) } -> 50
                    synonyms.any { it.contains(w) } -> 40
                    id.contains(w) -> 30
                    section.contains(w) -> 15
                    description.contains(w) -> 10
                    else -> return@mapNotNull null
                }
                total += score
            }
            s to total
        }.sortedByDescending { it.second }.map { it.first }
    }
}

/** lanner://settings/<id> and https://apps.comb.chat/lab-api/s/<id>. */
object SettingsLink {
    const val SCHEME = "lanner"
    const val HOST = "settings"
    const val WEB = "https://apps.comb.chat/lab-api/s/"
    private val ID = Regex("[a-z0-9][a-z0-9_.-]{0,63}")

    fun app(id: String) = "$SCHEME://$HOST/$id"
    fun web(id: String) = WEB + id

    /** The setting id in a deep link, or null when the address is not one of ours. */
    fun idOf(uri: android.net.Uri?): String? {
        uri ?: return null
        val id = when {
            uri.scheme == SCHEME && uri.host == HOST -> uri.pathSegments.firstOrNull()
            else -> null
        }
        return id?.takeIf { ID.matches(it) }
    }
}
