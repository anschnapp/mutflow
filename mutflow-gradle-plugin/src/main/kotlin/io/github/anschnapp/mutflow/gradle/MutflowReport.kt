package io.github.anschnapp.mutflow.gradle

import io.github.anschnapp.mutflow.MutflowFileFormatException
import io.github.anschnapp.mutflow.MutflowFiles
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/**
 * Merges the per-test-class results files of ACCUMULATE mode into one report
 * and gives the verdict a single test class cannot: a mutant survives only if
 * no test class that reached it killed it. See [ResultsMerge].
 */
@DisableCachingByDefault(because = "a verdict must be recomputed from the current test results on every run")
abstract class MutflowReport : DefaultTask() {

    /**
     * Where the test task wrote one `<TestClass>.json` per mutation-tested class, and a
     * `<TestClass>.abort.json` for each class whose JVM exited on an abandoned test.
     */
    @get:Internal
    abstract val resultsDirectory: DirectoryProperty

    /** The markdown report. */
    @get:OutputFile
    abstract val reportFile: RegularFileProperty

    /** Whether surviving mutations fail the build. */
    @get:Input
    abstract val failOnSurvivors: Property<Boolean>

    init {
        outputs.upToDateWhen { false }
    }

    @TaskAction
    fun report() {
        val dir = resultsDirectory.get().asFile
        val jsonFiles = dir.listFiles { file -> file.isFile && file.name.endsWith(".json") }.orEmpty().sortedBy { it.name }
        val (abortFiles, files) = jsonFiles.partition { it.name.endsWith(MutflowFiles.ABORT_FILE_SUFFIX) }
        val aborts = abortFiles.map { file ->
            try {
                MutflowFiles.parseAbortJson(file.readText())
            } catch (e: MutflowFileFormatException) {
                throw GradleException("mutflow: cannot read abort file ${file.name}: ${e.message}", e)
            }
        }
        val abortMessage = aborts.takeIf { it.isNotEmpty() }?.let(ResultsMerge::buildAbortMessage)
        if (files.isEmpty()) {
            if (abortMessage != null) throw GradleException(abortMessage)
            throw GradleException(
                "mutflow: no results in $dir. Results are written by test classes running in ACCUMULATE " +
                    "verification mode (mutflow { verificationMode = \"ACCUMULATE\" }, or MUTFLOW_VERIFICATION_MODE=ACCUMULATE)."
            )
        }
        val sessions = files.map { file ->
            try {
                MutflowFiles.parseSessionResultsJson(file.readText())
            } catch (e: MutflowFileFormatException) {
                throw GradleException("mutflow: cannot read results file ${file.name}: ${e.message}", e)
            }
        }

        val results = ResultsMerge.merge(sessions)
        val report = reportFile.get().asFile
        report.parentFile.mkdirs()
        report.writeText(ResultsMerge.renderReport(results))

        ResultsMerge.renderConsoleSummary(results, report.absolutePath).lines()
            .filter { it.isNotEmpty() }
            .forEach { logger.lifecycle(it) }

        // Aborts fail the build regardless of failOnSurvivors: a class with no results is not a verdict.
        val failures = listOfNotNull(abortMessage, ResultsMerge.buildFailureMessage(results, failOnSurvivors.get()))
        if (failures.isNotEmpty()) throw GradleException(failures.joinToString("\n\n"))
    }
}
