package io.github.anschnapp.mutflow.compiler

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SuppressionEntriesTest {

    private fun boundary(vararg variants: String) = Mutation.Replace(
        "0",
        variants.map { description -> Mutation.Replace.Variant(description) { error("not built in this test") } }
    )

    @Test
    fun `an entry matches the name mutflow reports`() {
        val entries = SuppressionEntries(falsePositive = listOf("(Reassembly.kt:94) 0 → 1", "(Reassembly.kt:94) > → >= #2"))

        assertTrue(entries.excludes(SuppressionEntries.displayName("Reassembly.kt:94", "0", "1", 1)))
        assertTrue(entries.excludes(SuppressionEntries.displayName("Reassembly.kt:94", ">", ">=", 2)))
        assertFalse(entries.excludes(SuppressionEntries.displayName("Reassembly.kt:94", "0", "-1", 1)))
        assertFalse(entries.excludes(SuppressionEntries.displayName("Reassembly.kt:94", ">", ">=", 1)))
    }

    @Test
    fun `excluded variants are removed and the rest keep their descriptions`() {
        val entries = SuppressionEntries(ignore = listOf("(Calc.kt:3) 0 → 1", "(Calc.kt:4) 0 → 1 #2"))

        assertEquals(listOf("-1"), entries.withoutExcludedVariants(boundary("1", "-1"), "Calc.kt:3", 1)?.variantDescriptions)
        // The occurrence is part of the name: the first 0 on line 4 is not the excluded one.
        val first = boundary("1", "-1")
        assertSame(first, entries.withoutExcludedVariants(first, "Calc.kt:4", 1))
        assertEquals(listOf("-1"), entries.withoutExcludedVariants(boundary("1", "-1"), "Calc.kt:4", 2)?.variantDescriptions)
    }

    @Test
    fun `a mutation whose variants are all excluded is dropped`() {
        val entries = SuppressionEntries(ignore = listOf("(Calc.kt:3) 0 → 1"), falsePositive = listOf("(Calc.kt:3) 0 → -1"))

        assertNull(entries.withoutExcludedVariants(boundary("1", "-1"), "Calc.kt:3", 1))
    }

    @Test
    fun `entries that excluded nothing are reported`() {
        val entries = SuppressionEntries(
            ignore = listOf("(Reassembly.kt:12) > → >="),
            falsePositive = listOf("(Reassembly.kt:94) 0 → 1", "(Reassembly.kt:94) 0 → -1")
        )
        entries.excludes("(Reassembly.kt:94) 0 → 1")

        val warnings = entries.unmatched(setOf("Reassembly.kt"))

        assertEquals(2, warnings.size, warnings.toString())
        assertTrue(warnings[0].contains("entry '(Reassembly.kt:12) > → >=' matches no mutation"), warnings[0])
        assertTrue(warnings[1].contains("entry '(Reassembly.kt:94) 0 → -1' matches no mutation"), warnings[1])
    }

    @Test
    fun `entries for files outside the compilation are not reported`() {
        val entries = SuppressionEntries(ignore = listOf("(JvmOnly.kt:3) > → >="))

        assertEquals(emptyList(), entries.unmatched(setOf("Common.kt")))
    }

    @Test
    fun `entries that are not mutation names are reported as malformed`() {
        val entries = SuppressionEntries(
            ignore = listOf("Reassembly.kt:94", "Reassembly.kt"),
            falsePositive = listOf("(Reassembly.kt:0) 0 → 1", "(Reassembly.kt:94 0 → 1")
        )

        val warnings = entries.unmatched(setOf("Reassembly.kt"))

        assertEquals(4, warnings.size, warnings.toString())
        assertTrue(warnings.all { it.contains("is not a '(File.kt:line) original → variant' mutation name") }, warnings.toString())
    }
}
