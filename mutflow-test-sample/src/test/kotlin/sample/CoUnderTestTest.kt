package sample

import io.github.anschnapp.mutflow.MutFlow
import io.github.anschnapp.mutflow.MutFlowSession
import io.github.anschnapp.mutflow.MutationStatus
import io.github.anschnapp.mutflow.MutflowFiles
import io.github.anschnapp.mutflow.VerificationMode
import io.github.anschnapp.mutflow.junit.MutFlowTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.platform.engine.discovery.DiscoverySelectors.selectClass
import org.junit.platform.testkit.engine.EngineTestKit
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `coUnderTest` puts only the suspending Act step under test: mutations reached from the
 * Arrange step outside it are never discovered, and the ones reached after the coroutine
 * suspended (and normally resumed on another thread) are killed. The fixture runs in ACCUMULATE mode so its results
 * file lists every discovered mutation with its verdict.
 */
class CoUnderTestTest {

    @Test
    fun `only the suspending act step is mutated and its mutants are killed`() {
        val file = File(MutFlowSession.DEFAULT_RESULTS_DIRECTORY, "${CoUnderTestFixture::class.java.name}.json")
        file.delete()

        val failed = EngineTestKit.engine("junit-jupiter")
            .selectors(selectClass(CoUnderTestFixture::class.java))
            .execute()
            .testEvents()
            .failed()
            .list()

        assertEquals(emptyList(), failed, "every mutant is killed by an assertion, nothing else fails")
        val mutations = MutflowFiles.parseSessionResultsJson(file.readText()).mutations
        assertTrue(mutations.any { it.displayName == "(SuspendingTarget.kt:18) > → >=" }, "the comparison on the worker thread is discovered, got $mutations")
        assertTrue(mutations.all { it.status == MutationStatus.KILLED }, "got $mutations")
        assertTrue(mutations.all { "(SuspendingTarget.kt:18)" in it.displayName }, "only the comparison in isAbove is mutated, got $mutations")
        assertFalse(mutations.any { "(SuspendingTarget.kt:13)" in it.displayName }, "the Arrange-only limitAtLeast is not")
    }
}

@Tag("fixture")
@MutFlowTest(verificationMode = VerificationMode.ACCUMULATE)
class CoUnderTestFixture {
    private val target = SuspendingTarget()

    @Test
    fun `21 is above 20`() = runSuspending {
        val limit = target.limitAtLeast(20)
        assertTrue(MutFlow.coUnderTest { target.isAbove(21, limit) })
    }

    @Test
    fun `20 is not above 20`() = runSuspending {
        val limit = target.limitAtLeast(20)
        assertFalse(MutFlow.coUnderTest { target.isAbove(20, limit) })
    }

    @Test
    fun `19 is not above 20`() = runSuspending {
        val limit = target.limitAtLeast(20)
        assertFalse(MutFlow.coUnderTest { target.isAbove(19, limit) })
    }
}

/** A stdlib stand-in for `runBlocking`/`runTest`: starts [block] on the test thread and waits for it. */
internal fun <T> runSuspending(block: suspend () -> T): T {
    val result = CompletableFuture<T>()
    block.startCoroutine(Continuation(EmptyCoroutineContext) { outcome ->
        outcome.fold(result::complete, result::completeExceptionally)
    })
    return try {
        result.get(30, TimeUnit.SECONDS)
    } catch (e: java.util.concurrent.ExecutionException) {
        throw e.cause ?: e
    }
}
