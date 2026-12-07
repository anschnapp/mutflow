package sample

import io.github.anschnapp.mutflow.MutFlow
import io.github.anschnapp.mutflow.MutationRegistry
import io.github.anschnapp.mutflow.Selection
import io.github.anschnapp.mutflow.Shuffle
import kotlin.test.*

/**
 * Exclusions from the build configuration (mutflow { ignore; falsePositive }) discover the
 * same mutations as the source comments they stand for in [CommentSuppressionTest].
 */
class DslSuppressionTest {

    private val calculator = Calculator()
    private val target = DslSuppressionTarget()

    @BeforeTest
    fun setup() {
        MutationRegistry.reset()
        MutFlow.reset()
    }

    /** Variant counts of the mutation points [block] discovers, sorted. */
    private fun discoveredVariantCounts(block: () -> Unit): List<Int> {
        MutationRegistry.reset()
        MutFlow.reset()
        MutFlow.underTest(run = 0, selection = Selection.MostLikelyStable, shuffle = Shuffle.PerChange) { block() }
        return MutFlow.getRegistryState().discoveredPoints.values.sorted()
    }

    @Test
    fun `line entries discover the same mutations as the comments`() {
        assertEquals(
            discoveredVariantCounts { calculator.isLargeIgnored(150) },
            discoveredVariantCounts { target.isLargeIgnored(150) }
        )
        assertEquals(
            discoveredVariantCounts { calculator.isSmallFalsePositive(5) },
            discoveredVariantCounts { target.isSmallFalsePositive(5) }
        )
        assertEquals(
            discoveredVariantCounts { calculator.mixedSuppression(5, 5) },
            discoveredVariantCounts { target.mixedSuppression(5, 5) }
        )
        assertEquals(emptyList(), discoveredVariantCounts { target.isLargeIgnored(150) })
    }

    @Test
    fun `a mutation name entry excludes only that mutation`() {
        // x > 0: relational (>=, <) and constant boundary (1, -1). Excluding "0 → 1" leaves
        // the boundary point with -1 only.
        assertEquals(listOf(2, 2), discoveredVariantCounts { target.isPositive(5) })
        assertEquals(listOf(1, 2), discoveredVariantCounts { target.isPositiveOneExcluded(5) })
    }

    @Test
    fun `excluded code keeps its original behavior`() {
        assertTrue(target.isLargeIgnored(150))
        assertFalse(target.isSmallFalsePositive(15))
        assertTrue(target.isPositiveOneExcluded(1))
        assertFalse(target.isPositiveOneExcluded(0))
    }
}
