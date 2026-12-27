package sample

import io.github.anschnapp.mutflow.MutationTarget
import kotlin.coroutines.suspendCoroutine

/**
 * Suspending code that a mutant can leave suspended forever: unlike [WaitingTarget], no
 * thread is parked, so the test budget ends the test but the coroutine never resumes.
 */
@MutationTarget
class HangingSuspendTarget {

    /** Connects at once above 5 attempts; otherwise waits for a reply that never comes. */
    suspend fun connect(attempts: Int): Boolean {
        if (attempts > 5) return true
        suspendCoroutine<Unit> { }
        return false
    }

    fun isPositive(value: Int): Boolean = value > 0
}
