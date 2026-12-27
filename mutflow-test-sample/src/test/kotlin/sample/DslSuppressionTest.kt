package sample

import io.github.anschnapp.mutflow.MutFlow
import io.github.anschnapp.mutflow.MutationRegistry
import io.github.anschnapp.mutflow.Selection
import io.github.anschnapp.mutflow.Shuffle
import kotlin.test.*

/**
 * Exclusions from the build configuration (mutflow { ignore; falsePositive }) remove exactly
 * the mutations they name, under the names the runtime reports.
 */
class DslSuppressionTest {

    private val target = DslSuppressionTarget()

    @BeforeTest
    fun setup() {
        MutationRegistry.reset()
        MutFlow.reset()
    }

    /** The names the runtime reports for every mutation [block] discovers on [line]. */
    private fun reportedNames(line: Int, block: () -> Unit): List<String> {
        val sessionId = MutFlow.createSession(
            selection = Selection.MostLikelyStable, shuffle = Shuffle.PerChange, maxRuns = Int.MAX_VALUE
        )
        val session = checkNotNull(MutFlow.getSession(sessionId))
        val names = mutableListOf<String>()
        try {
            MutFlow.startRun(sessionId, 0)
            session.runTest("block") { session.underTest { block() } }
            MutFlow.endRun(sessionId)

            var run = 1
            while (true) {
                val mutation = MutFlow.selectMutationForRun(sessionId, run) ?: break
                names += session.getDisplayName(mutation)
                MutFlow.startRun(sessionId, run, mutation)
                session.recordMutationResult()
                MutFlow.endRun(sessionId)
                run++
            }
        } finally {
            MutFlow.closeSession(sessionId)
        }
        return names.filter { it.startsWith("(DslSuppressionTarget.kt:$line) ") }
    }

    @Test
    fun `the runtime reports a mutation by the name an entry uses`() {
        val names = reportedNames(19) { target.isPositive(5) }

        // Built like SuppressionEntries.displayName; fails when it and the runtime drift apart.
        assertTrue("(DslSuppressionTarget.kt:19) 0 → 1" in names, names.toString())
    }

    @Test
    fun `an entry excludes only the mutation it names`() {
        val names = reportedNames(13) { target.isPositiveOneExcluded(5) }

        assertFalse("(DslSuppressionTarget.kt:13) 0 → 1" in names, names.toString())
        assertTrue("(DslSuppressionTarget.kt:13) 0 → -1" in names, names.toString())
        assertTrue("(DslSuppressionTarget.kt:13) > → >=" in names, names.toString())
    }

    @Test
    fun `excluding every variant of a mutation removes it`() {
        val names = reportedNames(15) { target.isLargeRelationalExcluded(150) }

        assertTrue(names.none { it.startsWith("(DslSuppressionTarget.kt:15) > → ") }, names.toString())
        assertTrue(names.any { it.startsWith("(DslSuppressionTarget.kt:15) 100 → ") }, names.toString())
    }

    @Test
    fun `excluding a second occurrence keeps the names on its line`() {
        val names = reportedNames(17) { target.bothPositive(5, 5) }

        assertFalse("(DslSuppressionTarget.kt:17) 0 → 1 #2" in names, names.toString())
        assertTrue("(DslSuppressionTarget.kt:17) 0 → -1 #2" in names, names.toString())
        assertTrue("(DslSuppressionTarget.kt:17) 0 → 1" in names, names.toString())
        assertTrue("(DslSuppressionTarget.kt:17) 0 → -1" in names, names.toString())
    }

    @Test
    fun `excluded code keeps its original behavior`() {
        assertTrue(target.isPositiveOneExcluded(1))
        assertFalse(target.isPositiveOneExcluded(0))
        assertTrue(target.isLargeRelationalExcluded(101))
        assertFalse(target.isLargeRelationalExcluded(100))
    }
}
