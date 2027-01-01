package dev.n2k02.updater

/**
 * Separate user-facing release notes from machine metadata and installation instructions.
 * This affects display only, never version/digest/asset selection or verification.
 */
internal object ReleaseNotes {
    private const val MAX_NOTES = 8
    private const val MAX_LINE = 280
    private val heading = Regex("^#{1,6}\\s+(.+)$")
    private val sections = setOf("what's new", "what’s new", "changes", "release notes", "changelog")
    private val categorical = setOf("added", "fixed", "improved", "changed", "removed", "new", "fixes", "improvements")
    private val metadata = Regex("(?i)^(version code|experimental sequence|built from|commit|sha-?256|digest|architecture|track|run id|download the apk|install the apk|installation instructions)[\\s:_-]")
    private val bullet = Regex("^(?:[-*•]\\s+|\\d+[.)]\\s+)")
    private fun clean(raw: String): String? {
        val text = raw.trim().replace(bullet, "").trim().removeSurrounding("_").trim()
        if (text.isEmpty() || text.length > MAX_LINE || text.startsWith("#") ||
            text.startsWith("<!--") || text.startsWith("```") || metadata.containsMatchIn(text)) return null
        return text
    }

    fun fromBody(body: String): List<String> {
        val result = ArrayList<String>(MAX_NOTES)
        val legacy = ArrayList<String>(MAX_NOTES)
        var declared = false
        var active = false
        var category: String? = null
        for (raw in body.lineSequence()) {
            val line = raw.trim()
            val title = heading.matchEntire(line)?.groupValues?.get(1)?.trim()?.lowercase()
            if (title != null) {
                if (!declared && (title.startsWith("previous ") || title.startsWith("older ") ||
                    title == "history" || title == "past releases")) break
                if (title in sections) {
                    // Exactly one user-facing section per release; never merge histories.
                    if (declared) break
                    declared = true; active = true; category = null
                } else if (active && title in categorical) {
                    category = title.replaceFirstChar { it.uppercase() }
                } else if (active) {
                    break
                }
                continue
            }
            val note = clean(line) ?: continue
            if (active) {
                if (bullet.containsMatchIn(line)) {
                    val withCategory = category?.let { "$it: $note" } ?: note
                    if (withCategory.length <= MAX_LINE && withCategory !in result) result.add(withCategory)
                    if (result.size >= MAX_NOTES) break
                }
            } else if (!declared && bullet.containsMatchIn(line) && legacy.size < MAX_NOTES && note !in legacy) {
                legacy.add(note)
            }
        }
        return if (declared) result else legacy
    }

    fun fromEntries(notes: Iterable<String>): List<String> =
        notes.asSequence().mapNotNull(::clean).distinct().take(MAX_NOTES).toList()
}
