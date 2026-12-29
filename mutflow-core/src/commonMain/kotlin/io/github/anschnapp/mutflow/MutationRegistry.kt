package io.github.anschnapp.mutflow

// kotlin.concurrent.Volatile is the multiplatform replacement for kotlin.jvm.Volatile.
// On the JVM target it compiles to the exact same JVM `volatile` field modifier.
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Central registry for mutation point tracking and activation.
 *
 * This is the bridge between compiler-generated code and the test runtime.
 * The compiler plugin injects calls to [check] at each mutation point.
 * The runtime controls sessions via [startSession] and [endSession].
 *
 * Thread safety: Use [withSession] (or [coWithSession] for suspending code) to
 * ensure mutual exclusion when multiple test classes may run in parallel. The
 * lock is held for the duration of the block execution, so only one mutation
 * session is active at a time.
 */
@OptIn(ExperimentalAtomicApi::class)
object MutationRegistry {

    // Atomic rather than @Volatile so that a session can only be closed while it
    // still occupies the slot: a coroutine abandoned by a hanging mutant may resume
    // long after closeAbandonedSession() freed the slot for a later session, and
    // must then neither clear that session nor release the lock a second time.
    private val currentSession = AtomicReference<Session?>(null)

    @Volatile
    private var loopGuardTripped = false

    /**
     * Called by compiler-injected code at the top of each loop body.
     *
     * Checks if the current mutation run has exceeded its timeout deadline.
     * This prevents mutations that cause infinite loops (e.g., flipping < in a
     * loop condition) from hanging the test run indefinitely.
     *
     * Fast path: returns immediately when no session is active or no deadline is set.
     *
     * @throws MutationTimedOutException if the deadline has been exceeded
     */
    fun checkTimeout() {
        val session = currentSession.load() ?: return
        val deadline = session.deadlineNanos
        if (loopGuardTripped || deadline > 0 && nanoTime() > deadline) {
            throw MutationTimedOutException(
                "Mutation timed out. This mutation likely causes an infinite loop.\n" +
                "Add a // mutflow:ignore comment on the affected line to skip it."
            )
        }
    }

    /**
     * Makes [checkTimeout] throw whatever the deadline, until [resetLoopGuard]: a test's
     * wall-clock budget ran out, and a tight loop never looks at the interrupt that reports it.
     */
    fun tripLoopGuard() {
        loopGuardTripped = true
    }

    /** Undoes [tripLoopGuard] once the test that ran out of its budget has returned. */
    fun resetLoopGuard() {
        loopGuardTripped = false
    }

    /**
     * Called by compiler-injected code at each mutation point.
     *
     * @param pointId Stable identifier for this mutation point (ClassName_N format)
     * @param variantCount Number of mutation variants available at this point
     * @param sourceLocation Source file and line number (e.g., "Calculator.kt:5")
     * @param originalOperator The original operator (e.g., ">")
     * @param variantOperators Comma-separated variant operators (e.g., ">=,<,==")
     * @param occurrenceOnLine 1-based occurrence index when the same operator appears multiple times on the same line
     * @return Variant index to use (0-based), or null to use original code
     */
    fun check(
        pointId: String,
        variantCount: Int,
        sourceLocation: String,
        originalOperator: String,
        variantOperators: String,
        occurrenceOnLine: Int = 1
    ): Int? {
        val session = currentSession.load() ?: return null

        // Register point if not seen in this session (atomic add for thread safety)
        if (session.seenPointIds.add(pointId)) {
            session.discoveredPoints.add(
                DiscoveredPoint(
                    pointId = pointId,
                    variantCount = variantCount,
                    sourceLocation = sourceLocation,
                    originalOperator = originalOperator,
                    variantOperators = variantOperators.split(","),
                    occurrenceOnLine = occurrenceOnLine
                )
            )
        }

        // Check if this point is active
        val active = session.activeMutation ?: return null
        if (active.pointId == pointId) {
            return active.variantIndex
        }

        return null
    }

    /**
     * Starts a new mutation testing session.
     *
     * @param activeMutation If set, which mutation to activate during this session
     */
    fun startSession(activeMutation: ActiveMutation? = null) {
        check(currentSession.compareAndSet(null, Session(activeMutation, holdsRegistryLock = false))) {
            "Session already active"
        }
    }

    /**
     * Ends the current session and returns results.
     *
     * @return Session results including discovered mutation points
     * @throws IllegalStateException if no session is active
     */
    fun endSession(): SessionResult {
        val session = currentSession.exchange(null) ?: error("No active session")

        return SessionResult(
            mutationPointCount = session.discoveredPoints.size,
            discoveredPoints = session.discoveredPoints.toList()
        )
    }

    /**
     * Executes [block] within a synchronized mutation session.
     *
     * Acquires a lock, starts a session, executes the block, ends the session,
     * and releases the lock. This ensures only one mutation session is active at
     * a time, even when multiple test classes run in parallel.
     *
     * [onSessionEnd] is invoked with the session result whether the block returns
     * normally or throws. Blocks that throw are normal: a test asserting that the
     * code under test raises an exception lets it escape `underTest {}`. The
     * mutation points reached before the throw must still be recorded, otherwise
     * every mutation on a throwing path (exception type swaps in particular) stays
     * invisible to discovery.
     *
     * @param activeMutation If set, which mutation to activate during this session
     * @param onSessionEnd Called with the session result on both the normal and the exceptional path
     * @param block The code to execute within the session
     * @return A pair of the block's result and the session result
     */
    fun <T> withSession(
        activeMutation: ActiveMutation? = null,
        timeoutMs: Long = 0,
        onSessionEnd: (SessionResult) -> Unit = {},
        block: () -> T
    ): Pair<T, SessionResult> {
        val session = openSession(activeMutation, timeoutMs)
        try {
            val result = block()
            return result to buildSessionResult(session)
        } finally {
            closeSession(session, onSessionEnd)
        }
    }

    /**
     * Suspending counterpart of [withSession] for a block that suspends.
     *
     * Holds the same lock as [withSession], so blocking and suspending sessions
     * exclude each other. The lock stays held across suspension points and is
     * released even when the coroutine resumes on another thread. Mutation points
     * are recorded from whichever thread reaches them while the session is active.
     *
     * Waiting for the lock blocks the calling thread, as [withSession] does.
     */
    suspend fun <T> coWithSession(
        activeMutation: ActiveMutation? = null,
        timeoutMs: Long = 0,
        onSessionEnd: (SessionResult) -> Unit = {},
        block: suspend () -> T
    ): Pair<T, SessionResult> {
        val session = openSession(activeMutation, timeoutMs)
        try {
            val result = block()
            return result to buildSessionResult(session)
        } finally {
            closeSession(session, onSessionEnd)
        }
    }

    private fun openSession(activeMutation: ActiveMutation?, timeoutMs: Long): Session {
        acquireRegistryLock()
        try {
            val deadlineNanos = if (activeMutation != null && timeoutMs > 0) {
                nanoTime() + timeoutMs * 1_000_000
            } else 0L
            val session = Session(activeMutation, deadlineNanos = deadlineNanos, holdsRegistryLock = true)
            check(currentSession.compareAndSet(null, session)) { "Session already active" }
            return session
        } catch (e: Throwable) {
            releaseRegistryLock()
            throw e
        }
    }

    private fun closeSession(session: Session, onSessionEnd: (SessionResult) -> Unit) {
        // Lost the slot: closeAbandonedSession() already closed this session and
        // released its lock, and the slot may now hold a later session.
        if (!currentSession.compareAndSet(session, null)) return
        try {
            onSessionEnd(buildSessionResult(session))
        } finally {
            releaseRegistryLock()
        }
    }

    /**
     * Closes a [coWithSession] session whose block never returned, and releases its lock.
     *
     * A suspending block that waits on something a mutant never completes stays
     * suspended after the test's budget ends the test, so its `finally` never runs.
     * The test runtime calls this once every test of a run has returned: a session
     * still open at that point is such a leak. The session's result is dropped (the
     * run already reported the timeout), and if the abandoned coroutine resumes
     * later, its own close does nothing.
     *
     * @return true if a session was open and has been closed
     */
    fun closeAbandonedSession(): Boolean {
        val session = currentSession.exchange(null) ?: return false
        // A session opened by the unlocked startSession() owns no permit to give back.
        if (session.holdsRegistryLock) releaseRegistryLock()
        return true
    }

    private fun buildSessionResult(session: Session): SessionResult = SessionResult(
        mutationPointCount = session.discoveredPoints.size,
        discoveredPoints = session.discoveredPoints.toList()
    )

    /**
     * Returns true if a session is currently active.
     */
    fun hasActiveSession(): Boolean = currentSession.load() != null

    /**
     * Resets the registry state. Intended for testing only.
     */
    fun reset() {
        currentSession.store(null)
        loopGuardTripped = false
    }

    private class Session(
        val activeMutation: ActiveMutation?,
        val deadlineNanos: Long = 0,
        val holdsRegistryLock: Boolean,
        val discoveredPoints: MutableList<DiscoveredPoint> = threadSafeMutableListOf(),
        val seenPointIds: MutableSet<String> = threadSafeMutableSetOf()
    )
}

/**
 * Identifies which mutation to activate during a test run.
 *
 * @property pointId Stable identifier for the mutation point
 * @property variantIndex Index of the variant at that point (0-based)
 */
data class ActiveMutation(
    val pointId: String,
    val variantIndex: Int
)

/**
 * Information about a discovered mutation point.
 *
 * @property pointId Stable identifier (ClassName_N format)
 * @property variantCount Number of available variants
 * @property sourceLocation Source file and line number (e.g., "Calculator.kt:5")
 * @property originalOperator The original operator (e.g., ">")
 * @property variantOperators List of variant operators (e.g., [">=", "<", "=="])
 * @property occurrenceOnLine 1-based occurrence index when the same operator appears multiple times on the same line
 */
data class DiscoveredPoint(
    val pointId: String,
    val variantCount: Int,
    val sourceLocation: String,
    val originalOperator: String,
    val variantOperators: List<String>,
    val occurrenceOnLine: Int = 1
)

/**
 * Results from a completed mutation testing session.
 *
 * @property mutationPointCount Total number of mutation points discovered
 * @property discoveredPoints Details of each discovered point in order
 */
data class SessionResult(
    val mutationPointCount: Int,
    val discoveredPoints: List<DiscoveredPoint>
)

/**
 * Thrown when a mutation run exceeds a time limit: the loop-guard deadline
 * ([MutationRegistry.checkTimeout], an infinite loop) or a test's wall-clock
 * budget (`MutFlowSession.runTest`, code waiting forever). [cause] carries
 * whatever the interrupted test threw, if anything.
 */
class MutationTimedOutException(message: String, cause: Throwable?) : RuntimeException(message, cause) {
    constructor(message: String) : this(message, null)
}
