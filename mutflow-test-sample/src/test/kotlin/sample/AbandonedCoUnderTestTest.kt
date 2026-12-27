package sample

import io.github.anschnapp.mutflow.MutFlow
import io.github.anschnapp.mutflow.MutFlowSession
import io.github.anschnapp.mutflow.MutationStatus
import io.github.anschnapp.mutflow.MutationTimedOutException
import io.github.anschnapp.mutflow.MutflowFiles
import io.github.anschnapp.mutflow.VerificationMode
import io.github.anschnapp.mutflow.junit.MutFlowTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.platform.engine.TestExecutionResult
import org.junit.platform.engine.discovery.DiscoverySelectors.selectClass
import org.junit.platform.testkit.engine.EngineTestKit
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A mutant that leaves a `coUnderTest` block suspended forever: the test budget ends the test,
 * but the block's session is never closed by the coroutine. The fixture asserts nothing, so no
 * mutant can be killed; before the run boundary closed such a session, every later mutant failed
 * with "Session already active" and was counted as killed. The trap runs the hanging mutant first.
 */
class AbandonedCoUnderTestTest {

    @Test
    fun `mutants after a hanging coUnderTest block are not falsely killed`() {
        val file = File(MutFlowSession.DEFAULT_RESULTS_DIRECTORY, "${AbandonedCoUnderTestFixture::class.java.name}.json")
        file.delete()

        val failures = EngineTestKit.engine("junit-jupiter")
            .selectors(selectClass(AbandonedCoUnderTestFixture::class.java))
            .execute()
            .testEvents()
            .failed()
            .list()
            .map { it.getPayload(TestExecutionResult::class.java).get().throwable.get() }

        assertTrue(failures.isNotEmpty() && failures.all { it is MutationTimedOutException }, "only timeouts fail the class, got $failures")
        val byStatus = MutflowFiles.parseSessionResultsJson(file.readText()).mutations.groupBy { it.status }
        assertEquals(emptyList(), byStatus[MutationStatus.KILLED].orEmpty(), "nothing asserts, so nothing is killed")
        assertEquals(listOf(HANGING_MUTANT), byStatus[MutationStatus.TIMED_OUT].orEmpty().map { it.displayName })
        assertEquals(7, byStatus[MutationStatus.SURVIVED].orEmpty().size, "every mutant after the hang survives, got $byStatus")
    }
}

private const val HANGING_MUTANT = "(HangingSuspendTarget.kt:15) > → <"

@Tag("fixture")
@MutFlowTest(
    verificationMode = VerificationMode.ACCUMULATE,
    testBudgetFactor = 3,
    testBudgetSlackMs = 200,
    traps = [HANGING_MUTANT]
)
class AbandonedCoUnderTestFixture {
    private val target = HangingSuspendTarget()

    @Test
    fun connects() {
        runSuspending { MutFlow.coUnderTest { target.connect(10) } }
    }

    @Test
    fun `checks a value`() {
        runSuspending { MutFlow.coUnderTest { target.isPositive(3) } }
    }
}
