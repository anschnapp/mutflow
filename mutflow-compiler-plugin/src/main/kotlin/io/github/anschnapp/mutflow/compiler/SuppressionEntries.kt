package io.github.anschnapp.mutflow.compiler

/**
 * Mutations excluded from the build configuration (`mutflow { ignore = ...; falsePositive = ... }`)
 * rather than by a comment in the production source. Both lists behave the same; the split
 * only records why an entry is there, like the two comment forms.
 *
 * An entry takes one of two forms:
 * - `File.kt:94` suppresses every mutation on that line, exactly like a `// mutflow:ignore`
 *   comment on it.
 * - A display name as mutflow reports it, `(File.kt:94) 0 → 1` or `(File.kt:94) > → >= #2`,
 *   excludes that one mutation and leaves the others on the line.
 *
 * Files are matched by name, as in display names, so an entry applies to every file of that
 * name in the compilation.
 *
 * Every entry remembers whether it excluded anything, so entries that no longer match after
 * the code moved can be reported (see [unmatched]).
 */
class SuppressionEntries(ignore: List<String> = emptyList(), falsePositive: List<String> = emptyList()) {

    private class Entry(val option: String, val text: String) {
        val isDisplayName = text.startsWith("(")

        /** `File.kt:94`, or null when the entry is malformed. */
        val location: String? = run {
            val location = if (isDisplayName) {
                val close = text.indexOf(')')
                if (close < 0 || !text.substring(close + 1).startsWith(" ")) return@run null
                text.substring(1, close)
            } else {
                text
            }
            val colon = location.lastIndexOf(':')
            val line = location.substring(colon + 1).toIntOrNull()
            if (colon <= 0 || line == null || line < 1) null else location
        }

        val fileName: String? get() = location?.substringBeforeLast(':')

        var used = false
    }

    private val entries = ignore.map { Entry("ignore", it.trim()) } +
        falsePositive.map { Entry("falsePositive", it.trim()) }

    private val lineEntries = entries.filter { !it.isDisplayName && it.location != null }.groupBy { it.location!! }
    private val displayNameEntries = entries.filter { it.isDisplayName && it.location != null }.groupBy { it.text }

    val isEmpty: Boolean get() = entries.isEmpty()

    /**
     * Whether a line entry suppresses [location] (`File.kt:94`). Ask only when the line has a
     * mutation to suppress: the matching entries are marked as used.
     */
    fun suppressesLine(location: String): Boolean {
        val matching = lineEntries[location] ?: return false
        matching.forEach { it.used = true }
        return true
    }

    /** Whether a display-name entry excludes the mutation named [displayName]; marks it used. */
    fun excludes(displayName: String): Boolean {
        val matching = displayNameEntries[displayName] ?: return false
        matching.forEach { it.used = true }
        return true
    }

    /**
     * Warnings for entries that excluded nothing in a compilation of [fileNames]. An entry for a
     * file the compilation does not contain is left out: in a multiplatform project it may name
     * a file of another target's source set, and such an entry cannot exclude anything here.
     */
    fun unmatched(fileNames: Set<String>): List<String> = entries.mapNotNull { entry ->
        when {
            entry.location == null ->
                "[mutflow] ${entry.option} entry '${entry.text}' is not a 'File.kt:line' location or a " +
                    "'(File.kt:line) original → variant' mutation name, so it excludes nothing"
            entry.used || entry.fileName !in fileNames -> null
            entry.isDisplayName ->
                "[mutflow] ${entry.option} entry '${entry.text}' matches no mutation; the code may have " +
                    "moved or changed, so check the current mutation names and update the entry"
            else ->
                "[mutflow] ${entry.option} entry '${entry.text}' matches no mutation on that line; the " +
                    "code may have moved, so update or remove the entry"
        }
    }

    companion object {
        /** The name mutflow reports for a mutation, built the same way as the runtime does. */
        fun displayName(sourceLocation: String, original: String, variant: String, occurrenceOnLine: Int): String {
            val occurrenceSuffix = if (occurrenceOnLine > 1) " #$occurrenceOnLine" else ""
            return "($sourceLocation) $original → $variant$occurrenceSuffix"
        }
    }
}
