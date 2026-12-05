package io.github.anschnapp.mutflow.compiler

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SuppressionEntriesTest {

    @Test
    fun `a line entry suppresses its line only`() {
        val entries = SuppressionEntries(ignore = listOf("Reassembly.kt:94"))

        assertTrue(entries.suppressesLine("Reassembly.kt:94"))
        assertFalse(entries.suppressesLine("Reassembly.kt:95"))
        assertFalse(entries.suppressesLine("Other.kt:94"))
    }

    @Test
    fun `a mutation name entry matches the name mutflow reports`() {
        val entries = SuppressionEntries(falsePositive = listOf("(Reassembly.kt:94) 0 → 1", "(Reassembly.kt:94) > → >= #2"))

        assertTrue(entries.excludes(SuppressionEntries.displayName("Reassembly.kt:94", "0", "1", 1)))
        assertTrue(entries.excludes(SuppressionEntries.displayName("Reassembly.kt:94", ">", ">=", 2)))
        assertFalse(entries.excludes(SuppressionEntries.displayName("Reassembly.kt:94", "0", "-1", 1)))
        assertFalse(entries.excludes(SuppressionEntries.displayName("Reassembly.kt:94", ">", ">=", 1)))
        assertFalse(entries.suppressesLine("Reassembly.kt:94"))
    }

    @Test
    fun `entries that excluded nothing are reported by name`() {
        val entries = SuppressionEntries(
            ignore = listOf("Reassembly.kt:94", "Reassembly.kt:12"),
            falsePositive = listOf("(Reassembly.kt:94) 0 → 1", "(Reassembly.kt:94) 0 → -1")
        )
        entries.suppressesLine("Reassembly.kt:94")
        entries.excludes("(Reassembly.kt:94) 0 → 1")

        val warnings = entries.unmatched(setOf("Reassembly.kt"))

        assertEquals(2, warnings.size, warnings.toString())
        assertTrue(warnings[0].contains("ignore entry 'Reassembly.kt:12'"), warnings[0])
        assertTrue(warnings[1].contains("falsePositive entry '(Reassembly.kt:94) 0 → -1'"), warnings[1])
    }

    @Test
    fun `entries for files outside the compilation are not reported`() {
        val entries = SuppressionEntries(ignore = listOf("JvmOnly.kt:3", "(JvmOnly.kt:3) > → >="))

        assertEquals(emptyList(), entries.unmatched(setOf("Common.kt")))
    }

    @Test
    fun `malformed entries are always reported`() {
        val entries = SuppressionEntries(ignore = listOf("Reassembly.kt", "Reassembly.kt:0", "(Reassembly.kt:94 0 → 1"))

        val warnings = entries.unmatched(emptySet())

        assertEquals(3, warnings.size, warnings.toString())
        assertTrue(warnings.all { it.contains("is not a 'File.kt:line' location") }, warnings.toString())
    }
}
