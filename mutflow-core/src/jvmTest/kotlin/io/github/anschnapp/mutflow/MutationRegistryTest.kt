package io.github.anschnapp.mutflow

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.startCoroutine
import kotlin.coroutines.suspendCoroutine
import kotlin.test.*

class MutationRegistryTest {

    @BeforeTest
    fun setup() {
        MutationRegistry.reset()
    }

    // Helper to call check with default test metadata
    private fun check(pointId: String, variantCount: Int) =
        MutationRegistry.check(pointId, variantCount, "Test.kt:1", ">", ">=,<,==")

    @Test
    fun `check without session returns null`() {
        val result = check("point1", 3)
        assertNull(result)
    }

    @Test
    fun `baseline session discovers points and returns null`() {
        MutationRegistry.startSession()

        val result1 = check("point-a", 3)
        val result2 = check("point-b", 2)

        assertNull(result1, "Baseline should return null for first point")
        assertNull(result2, "Baseline should return null for second point")

        val sessionResult = MutationRegistry.endSession()
        assertEquals(2, sessionResult.mutationPointCount)
        assertEquals("point-a", sessionResult.discoveredPoints[0].pointId)
        assertEquals(3, sessionResult.discoveredPoints[0].variantCount)
        assertEquals("point-b", sessionResult.discoveredPoints[1].pointId)
        assertEquals(2, sessionResult.discoveredPoints[1].variantCount)
    }

    @Test
    fun `mutation session activates correct point by pointId`() {
        MutationRegistry.startSession(ActiveMutation(pointId = "point-b", variantIndex = 0))

        val result1 = check("point-a", 3)
        val result2 = check("point-b", 2)

        assertNull(result1, "Non-active point should return null")
        assertEquals(0, result2, "Active point should return variant index")
    }

    @Test
    fun `mutation session activates correct variant`() {
        MutationRegistry.startSession(ActiveMutation(pointId = "point-a", variantIndex = 2))

        val result = check("point-a", 3)

        assertEquals(2, result, "Should return the specified variant index")
    }

    @Test
    fun `session tracks point discovery order`() {
        MutationRegistry.startSession()

        check("z-last-alphabetically", 1)
        check("a-first-alphabetically", 2)

        val result = MutationRegistry.endSession()

        assertEquals("z-last-alphabetically", result.discoveredPoints[0].pointId)
        assertEquals("a-first-alphabetically", result.discoveredPoints[1].pointId)
    }

    @Test
    fun `cannot start session when one is active`() {
        MutationRegistry.startSession()

        assertFailsWith<IllegalStateException> {
            MutationRegistry.startSession()
        }
    }

    @Test
    fun `cannot end session when none is active`() {
        assertFailsWith<IllegalStateException> {
            MutationRegistry.endSession()
        }
    }

    @Test
    fun `hasActiveSession returns correct state`() {
        assertFalse(MutationRegistry.hasActiveSession())

        MutationRegistry.startSession()
        assertTrue(MutationRegistry.hasActiveSession())

        MutationRegistry.endSession()
        assertFalse(MutationRegistry.hasActiveSession())
    }

    @Test
    fun `can start new session after ending previous`() {
        MutationRegistry.startSession()
        check("point-a", 2)
        MutationRegistry.endSession()

        MutationRegistry.startSession()
        check("point-b", 3)
        val result = MutationRegistry.endSession()

        assertEquals(1, result.mutationPointCount)
        assertEquals("point-b", result.discoveredPoints[0].pointId)
    }

    @Test
    fun `same point checked multiple times is only discovered once`() {
        MutationRegistry.startSession()

        check("point-a", 3)
        check("point-a", 3)
        check("point-a", 3)

        val result = MutationRegistry.endSession()

        assertEquals(1, result.mutationPointCount)
        assertEquals("point-a", result.discoveredPoints[0].pointId)
    }

    @Test
    fun `discovered point includes metadata`() {
        MutationRegistry.startSession()

        MutationRegistry.check("point-a", 3, "Calculator.kt:5", ">", ">=,<,==")

        val result = MutationRegistry.endSession()

        assertEquals(1, result.mutationPointCount)
        val point = result.discoveredPoints[0]
        assertEquals("point-a", point.pointId)
        assertEquals(3, point.variantCount)
        assertEquals("Calculator.kt:5", point.sourceLocation)
        assertEquals(">", point.originalOperator)
        assertEquals(listOf(">=", "<", "=="), point.variantOperators)
    }

    @Test
    fun `withSession reports discovered points when the block returns`() {
        val reported = mutableListOf<SessionResult>()

        val (value, returned) = MutationRegistry.withSession(onSessionEnd = { reported += it }) {
            check("point-a", 2)
            "ok"
        }

        assertEquals("ok", value)
        assertEquals(1, returned.mutationPointCount)
        assertEquals(1, reported.size, "onSessionEnd should be called exactly once")
        assertEquals(listOf("point-a"), reported.single().discoveredPoints.map { it.pointId })
    }

    @Test
    fun `withSession reports discovered points when the block throws`() {
        // A test asserting an expected exception lets it escape underTest {}.
        // Points reached before the throw must still reach the runtime, otherwise
        // mutations on throwing paths are never discovered and never tested.
        val reported = mutableListOf<SessionResult>()

        assertFailsWith<IllegalStateException> {
            MutationRegistry.withSession(onSessionEnd = { reported += it }) {
                check("point-a", 2)
                check("point-b", 1)
                throw IllegalStateException("boom")
            }
        }

        assertEquals(1, reported.size, "onSessionEnd should be called exactly once")
        assertEquals(
            listOf("point-a", "point-b"),
            reported.single().discoveredPoints.map { it.pointId },
            "Points reached before the throw must be reported"
        )
    }

    @Test
    fun `withSession clears the session after a throwing block`() {
        assertFailsWith<IllegalStateException> {
            MutationRegistry.withSession { throw IllegalStateException("boom") }
        }

        assertFalse(MutationRegistry.hasActiveSession(), "Session must be cleared on the exceptional path")
    }

    @Test
    fun `nested withSession on the same thread fails instead of waiting for itself`() {
        MutationRegistry.withSession {
            val error = assertFailsWith<IllegalStateException> { MutationRegistry.withSession { } }
            assertEquals("Session already active", error.message)
        }

        MutationRegistry.withSession { check("point-a", 1) }
    }

    // ==================== coWithSession ====================

    @Test
    fun `coWithSession records points after resuming on another thread and releases the lock there`() {
        val testThread = Thread.currentThread()
        var resumedOn: Thread? = null
        val suspended = CompletableFuture<Continuation<Unit>>()
        val completed = CompletableFuture<Pair<String, SessionResult>>()
        val suspendingTest: suspend () -> Pair<String, SessionResult> = {
            MutationRegistry.coWithSession {
                check("point-a", 1)
                suspendCoroutine<Unit> { suspended.complete(it) }
                resumedOn = Thread.currentThread()
                check("point-b", 1)
                "done"
            }
        }
        suspendingTest.startCoroutine(Continuation(EmptyCoroutineContext) { outcome ->
            outcome.fold(completed::complete, completed::completeExceptionally)
        })

        // Resumed only once the coroutine has suspended, so it cannot continue on this thread.
        val continuation = suspended.get(5, TimeUnit.SECONDS)
        thread { continuation.resume(Unit) }
        val (result, sessionResult) = completed.get(5, TimeUnit.SECONDS)

        assertNotSame(testThread, resumedOn, "the block must have resumed on another thread")
        assertEquals("done", result)
        assertEquals(listOf("point-a", "point-b"), sessionResult.discoveredPoints.map { it.pointId })
        assertFalse(MutationRegistry.hasActiveSession())
        MutationRegistry.withSession { check("point-c", 1) }
    }

    @Test
    fun `coWithSession reports discovered points when the block throws`() {
        val reported = mutableListOf<SessionResult>()

        assertFailsWith<IllegalStateException> {
            runSuspending {
                MutationRegistry.coWithSession(onSessionEnd = { reported += it }) {
                    check("point-a", 2)
                    throw IllegalStateException("boom")
                }
            }
        }

        assertEquals(listOf("point-a"), reported.single().discoveredPoints.map { it.pointId })
        assertFalse(MutationRegistry.hasActiveSession())
    }

    @Test
    fun `a blocking session waits while a suspended session holds the lock`() {
        val suspended = CompletableFuture<Continuation<Unit>>()
        val coSession = CompletableFuture<Unit>()
        val suspendingTest: suspend () -> Unit = {
            MutationRegistry.coWithSession { suspendCoroutine<Unit> { suspended.complete(it) } }
        }
        suspendingTest.startCoroutine(Continuation(EmptyCoroutineContext) { coSession.complete(Unit) })
        val continuation = suspended.get(5, TimeUnit.SECONDS)

        val entered = CountDownLatch(1)
        val blocking = thread { MutationRegistry.withSession { entered.countDown() } }

        assertFalse(entered.await(200, TimeUnit.MILLISECONDS), "must not enter while the suspended session is open")
        assertTrue(MutationRegistry.hasActiveSession())

        thread { continuation.resume(Unit) }
        coSession.get(5, TimeUnit.SECONDS)
        assertTrue(entered.await(5, TimeUnit.SECONDS), "enters once the suspended session is released on another thread")
        blocking.join(5_000)
    }

    @Test
    fun `an abandoned coroutine that resumes late leaves the next session and the lock alone`() {
        val abandonedReports = mutableListOf<SessionResult>()
        val suspended = CompletableFuture<Continuation<Unit>>()
        val abandoned = CompletableFuture<Unit>()
        val hangingTest: suspend () -> Unit = {
            MutationRegistry.coWithSession(onSessionEnd = { abandonedReports += it }) {
                suspendCoroutine<Unit> { suspended.complete(it) }
            }
        }
        hangingTest.startCoroutine(Continuation(EmptyCoroutineContext) { abandoned.complete(Unit) })
        val continuation = suspended.get(5, TimeUnit.SECONDS)

        assertTrue(MutationRegistry.closeAbandonedSession())
        assertFalse(MutationRegistry.hasActiveSession())
        assertFalse(MutationRegistry.closeAbandonedSession(), "nothing left to close")

        val entered = CountDownLatch(1)
        var waiting: Thread? = null
        MutationRegistry.withSession {
            thread { continuation.resume(Unit) }
            abandoned.get(5, TimeUnit.SECONDS)
            assertTrue(MutationRegistry.hasActiveSession(), "the late close must not clear the next session")

            waiting = thread { MutationRegistry.withSession { entered.countDown() } }
            assertFalse(entered.await(200, TimeUnit.MILLISECONDS), "the late close must not release a second permit")
        }

        assertTrue(entered.await(5, TimeUnit.SECONDS))
        waiting!!.join(5_000)
        assertTrue(abandonedReports.isEmpty(), "an abandoned session reports nothing")
        assertFalse(MutationRegistry.hasActiveSession())
    }

    /** Starts [block] on the calling thread and waits for it, wherever it resumes. */
    private fun <T> runSuspending(block: suspend () -> T): T {
        val result = CompletableFuture<T>()
        block.startCoroutine(Continuation(EmptyCoroutineContext) { outcome ->
            outcome.fold(result::complete, result::completeExceptionally)
        })
        return try {
            result.get(5, TimeUnit.SECONDS)
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause ?: e
        }
    }
}
