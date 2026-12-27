package io.github.anschnapp.mutflow.compiler

/**
 * Mutations excluded from the build configuration (`mutflow { ignore = ...; falsePositive = ... }`)
 * rather than by a comment in the production source. Both lists behave the same; the split
 * only records why an entry is there, like the two comment forms.
 *
 * An entry is a mutation name as mutflow reports it, `(File.kt:94) 0 → 1` or
 * `(File.kt:94) > → >= #2`, and excludes that one mutation. There is no entry for a whole line:
 * when code above it moves, a line entry silently hides whatever mutations then sit on that line,
 * while a stale name only stops matching and is reported (see [unmatched]). To exclude a whole
 * line, put a `// mutflow:ignore` comment on it, which moves with the code.
 *
 * Files are matched by name, as in mutation names, so an entry applies to every file of that
 * name in the compilation.
 */
class SuppressionEntries(ignore: List<String> = emptyList(), falsePositive: List<String> = emptyList()) {

    private val entries = (ignore + falsePositive).map { it.trim() }.toSet()
    private val matched = mutableSetOf<String>()

    /** Whether an entry excludes the mutation named [displayName]; remembers the match. */
    fun excludes(displayName: String): Boolean =
        (displayName in entries).also { if (it) matched += displayName }

    /**
     * [mutation] without the variants an entry excludes; null when none is left. [location] and
     * [occurrenceOnLine] are those the mutation is reported with.
     */
    fun withoutExcludedVariants(mutation: Mutation, location: String, occurrenceOnLine: Int): Mutation? {
        val excluded = mutation.variantDescriptions.indices.filterTo(mutableSetOf()) { index ->
            excludes(displayName(location, mutation.originalDescription, mutation.variantDescriptions[index], occurrenceOnLine))
        }
        return mutation.withoutVariants(excluded)
    }

    /**
     * Warnings for malformed entries, and for entries that excluded nothing in a compilation of
     * [fileNames]. An entry for a file the compilation does not contain is left out: in a
     * multiplatform project it may name a file of another target's source set, and such an
     * entry cannot exclude anything here.
     */
    fun unmatched(fileNames: Set<String>): List<String> = entries.mapNotNull { entry ->
        val file = namePattern.matchEntire(entry)?.groupValues?.get(1)
        when {
            file == null ->
                "[mutflow] suppression entry '$entry' is not a '(File.kt:line) original → variant' mutation name"
            entry in matched || file !in fileNames -> null
            else ->
                "[mutflow] suppression entry '$entry' matches no mutation; the code may have moved, so update or remove the entry"
        }
    }

    companion object {
        private val namePattern = Regex("""\((.+):[1-9]\d*\) .+""")

        /**
         * The name mutflow reports for a mutation, built the same way as the runtime's
         * `MutFlowSession.getDisplayName`; DslSuppressionTest fails when the two drift apart.
         */
        fun displayName(sourceLocation: String, original: String, variant: String, occurrenceOnLine: Int): String {
            val occurrenceSuffix = if (occurrenceOnLine > 1) " #$occurrenceOnLine" else ""
            return "($sourceLocation) $original → $variant$occurrenceSuffix"
        }
    }
}
