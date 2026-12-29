package io.github.anschnapp.mutflow.gradle

import io.github.anschnapp.mutflow.AbortContent
import io.github.anschnapp.mutflow.MutationRecord
import io.github.anschnapp.mutflow.MutationStatus
import io.github.anschnapp.mutflow.MutflowFiles
import org.gradle.api.GradleException
import org.gradle.testfixtures.ProjectBuilder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MutflowReportTest {

    private val project = ProjectBuilder.builder().build()
    private val resultsDir = File(project.projectDir, "results").apply { mkdirs() }
    private val reportFile = File(project.projectDir, "report.md")

    private fun report(failOnSurvivors: Boolean = true): MutflowReport =
        project.tasks.register("mutflowReport", MutflowReport::class.java) { task ->
            task.resultsDirectory.set(resultsDir)
            task.reportFile.set(reportFile)
            task.failOnSurvivors.set(failOnSurvivors)
        }.get()

    private fun writeResults(testClass: String, vararg records: MutationRecord) {
        File(resultsDir, "$testClass.json").writeText(MutflowFiles.buildSessionResultsJson(testClass, records.toList()))
    }

    private fun writeAbort(testClass: String, mutation: String?) {
        val abort = AbortContent(testClass, "waits", mutation, 110, 300, "[mutflow] ABORT: test 'waits' ...")
        File(resultsDir, "$testClass${MutflowFiles.ABORT_FILE_SUFFIX}").writeText(MutflowFiles.buildAbortJson(abort))
    }

    @Test
    fun `an abort file is left out of the merge and fails the report with the aborted test and mutation`() {
        writeResults("t.ModelTest", MutationRecord("p.Model_1", 0, "(Model.kt:1) > → >=", MutationStatus.KILLED, listOf("a")))
        writeAbort("t.LoopTest", "(Loop.kt:9) < → <=")

        val error = assertFailsWith<GradleException> { report(failOnSurvivors = false).report() }

        val message = error.message!!
        assertTrue("1 test class(es) exited" in message, message)
        assertTrue("t.LoopTest: test 'waits' with mutation (Loop.kt:9) < → <= active (budget 110 ms, grace 300 ms)" in message, message)
        assertFalse("survived" in message, message)
        val report = reportFile.readText()
        assertTrue("| Test classes | 1 |" in report && "| Killed | 1 |" in report, report)
        assertFalse("LoopTest" in report, report)
    }

    @Test
    fun `aborts and survivors are reported together`() {
        writeResults("t.ModelTest", MutationRecord("p.Model_1", 0, "(Model.kt:1) > → >=", MutationStatus.SURVIVED))
        writeAbort("t.LoopTest", null)

        val message = assertFailsWith<GradleException> { report().report() }.message!!

        assertTrue("t.LoopTest: test 'waits' (budget 110 ms, grace 300 ms)" in message, message)
        assertTrue("1 mutation(s) survived" in message, message)
    }

    @Test
    fun `only abort files fail with the aborts instead of no results`() {
        writeAbort("t.LoopTest", null)

        val message = assertFailsWith<GradleException> { report().report() }.message!!

        assertTrue("t.LoopTest" in message, message)
        assertFalse("no results" in message, message)
    }

    @Test
    fun `without aborts the report passes when nothing survives`() {
        writeResults("t.ModelTest", MutationRecord("p.Model_1", 0, "(Model.kt:1) > → >=", MutationStatus.KILLED, listOf("a")))

        report().report()

        assertEquals(true, reportFile.isFile)
    }
}
