package io.github.anschnapp.mutflow

import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore

// JVM actuals for Platform.kt. These are verbatim the primitives the
// pre-KMP MutationRegistry used, so the JVM path behaves identically.

internal actual fun nanoTime(): Long = System.nanoTime()

// A one-permit semaphore rather than a monitor: `coWithSession` holds the lock
// across suspension points, and the coroutine may resume and release it on
// another thread, which a `synchronized` block or a ReentrantLock forbids.
// acquireUninterruptibly keeps the waiting behavior of `synchronized`.
private val registryLock = Semaphore(1)

// The thread that took the lock, so that a nested session on that thread fails
// fast as it did under `synchronized`, instead of waiting for itself forever.
@Volatile
private var registryLockHolder: Thread? = null

internal actual fun acquireRegistryLock() {
    check(registryLockHolder !== Thread.currentThread()) { "Session already active" }
    registryLock.acquireUninterruptibly()
    registryLockHolder = Thread.currentThread()
}

internal actual fun releaseRegistryLock() {
    registryLockHolder = null
    registryLock.release()
}

internal actual fun <E> threadSafeMutableListOf(): MutableList<E> =
    Collections.synchronizedList(mutableListOf())

internal actual fun <E> threadSafeMutableSetOf(): MutableSet<E> =
    ConcurrentHashMap.newKeySet()

// The two actuals below exist to satisfy the expect declarations for the JVM
// target; the JVM orchestration path (JUnit extension) does not use them.
// Only the Native path reads env vars and writes discovery/result files.

internal actual fun getEnvVar(name: String): String? = System.getenv(name)

internal actual fun writeTextFile(path: String, content: String) {
    java.io.File(path).writeText(content)
}
