package sample

import io.github.anschnapp.mutflow.MutationTarget
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/** Suspending code that continues on another thread, as `withContext(Dispatchers.Default)` would. */
@MutationTarget
class SuspendingTarget {

    /** Only ever called from a test's Arrange step, outside `coUnderTest`. */
    fun limitAtLeast(limit: Int): Int = if (limit > 10) limit else 10

    /** The comparison normally runs on a worker thread, after the coroutine resumed there. */
    suspend fun isAbove(value: Int, limit: Int): Boolean {
        switchToWorkerThread() // mutflow:ignore the switch does not change the result
        return value > limit
    }
}

/**
 * Suspends and resumes on a new thread, without a kotlinx-coroutines dependency. Not a mutation target.
 * If the thread resumes before the coroutine has suspended, it simply continues on the caller's thread;
 * MutationRegistryTest covers the thread switch deterministically.
 */
suspend fun switchToWorkerThread(): Unit = suspendCoroutine { continuation ->
    thread(name = "suspending-target-worker") { continuation.resume(Unit) }
}
