package io.github.anschnapp.mutflow

import java.io.File
import java.io.OutputStream
import java.io.PrintStream
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AbortDiagnosticTest {

    @Test
    fun `abort diagnostic reaches the process stderr when System streams drop it`() {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val process = ProcessBuilder(
            java, "-cp", System.getProperty("java.class.path"), AbortingChild::class.java.name
        ).start()
        process.outputStream.close()
        val stderr = process.errorStream.bufferedReader().readText()

        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "child JVM did not exit")
        assertEquals(1, process.exitValue(), stderr)
        assertTrue(stderr.contains(AbortingChild.MESSAGE), "stderr was: $stderr")
    }
}

/**
 * Runs the session's default abandon handler with System.out and System.err
 * discarding everything, which is how a Gradle test worker that exits before
 * forwarding its captured output looks from the build's side.
 */
object AbortingChild {
    const val MESSAGE = "[mutflow] ABORT: diagnostic-under-test"

    @JvmStatic
    fun main(args: Array<String>) {
        val discard = PrintStream(OutputStream.nullOutputStream())
        System.setOut(discard)
        System.setErr(discard)
        val id = MutFlow.createSession(
            selection = Selection.MostLikelyStable,
            shuffle = Shuffle.PerChange,
            maxRuns = 1
        )
        checkNotNull(MutFlow.getSession(id)).onTestAbandoned(MESSAGE)
    }
}
