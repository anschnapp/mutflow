package io.github.anschnapp.mutflow

// Platform abstractions for MutationRegistry.
//
// These are `expect` declarations: common code compiles against these signatures,
// and each target provides an `actual` implementation (see Platform.jvm.kt).
// We deliberately use top-level `expect fun`s instead of `expect class`es -
// expect/actual *classes* are still in Beta and produce a compiler warning,
// while expect/actual functions are stable.
//
// The JVM actuals are the exact primitives the pre-KMP MutationRegistry used
// (System.nanoTime, synchronized, Collections.synchronizedList,
// ConcurrentHashMap.newKeySet), so JVM behavior is bit-identical.
// The native actuals are much simpler, because the per-process model has
// exactly one session and no parallel test classes.

/**
 * Monotonic nanosecond clock used for mutation timeout deadlines.
 */
internal expect fun nanoTime(): Long

/**
 * Acquires the single global registry lock, waiting while another session holds it.
 * Ensures only one mutation session is active at a time even when
 * multiple test classes run in parallel.
 *
 * The lock is not owned by a thread: a suspending session may release it from
 * another thread than the one that acquired it.
 *
 * @throws IllegalStateException if the calling thread already holds the lock
 *   (a nested session, which would otherwise wait for itself forever)
 */
internal expect fun acquireRegistryLock()

/**
 * Releases the lock taken by [acquireRegistryLock].
 */
internal expect fun releaseRegistryLock()

/**
 * A mutable list that is safe to append to from multiple threads.
 */
internal expect fun <E> threadSafeMutableListOf(): MutableList<E>

/**
 * A mutable set with atomic add semantics ([MutableSet.add] returns false
 * exactly once per element under concurrency).
 */
internal expect fun <E> threadSafeMutableSetOf(): MutableSet<E>

/**
 * Reads an environment variable, or null if unset.
 *
 * Used by the Native orchestration path (MUTFLOW_ACTIVE_MUTATION etc.).
 * JVM: System.getenv. Native: platform.posix.getenv.
 */
internal expect fun getEnvVar(name: String): String?

/**
 * Writes [content] to the file at [path], replacing any existing content.
 *
 * Used by the Native path to persist discovery/result files
 * (see MutflowFiles.kt). The parent directory must already exist -
 * the Gradle orchestrator creates it before launching the test binary.
 */
internal expect fun writeTextFile(path: String, content: String)
