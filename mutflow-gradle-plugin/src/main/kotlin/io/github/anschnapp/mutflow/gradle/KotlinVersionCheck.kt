package io.github.anschnapp.mutflow.gradle

import org.gradle.api.GradleException
import org.gradle.api.Project
import org.jetbrains.kotlin.gradle.plugin.getKotlinPluginVersion

/**
 * mutflow always moves to the newest Kotlin release, and its compiler plugin
 * only runs on the Kotlin line (major.minor) it was built against. A project on
 * another line fails deep inside compilation with an error that does not point
 * at the cause, so the mismatch stops the build up front: a bold banner in
 * the log, then a failure whose message says the same.
 */
internal object KotlinVersionCheck {

    private const val BOLD_RED = "\u001B[1;31m"
    private const val RESET = "\u001B[0m"

    /** Call once a Kotlin plugin is applied to [project]; fails the build on a mismatch. */
    fun check(project: Project) {
        val used = project.getKotlinPluginVersion()
        val message = mismatchMessage(
            used = used,
            mutflowVersion = MUTFLOW_VERSION,
            required = REQUIRED_KOTLIN_LINE,
            previousLine = PREVIOUS_KOTLIN_LINE,
            previousLineLastMutflow = PREVIOUS_KOTLIN_LINE_LAST_MUTFLOW,
        ) ?: return
        val headline = "mutflow $MUTFLOW_VERSION: Kotlin version mismatch in ${project.path}"
        val banner = "!".repeat(72)
        project.logger.error(
            "\n$BOLD_RED$banner\n" +
                "  $headline\n" +
                message.lines().joinToString("\n") { "  $it" } + "\n" +
                "$banner$RESET\n"
        )
        throw GradleException("$headline\n$message")
    }

    /**
     * Null when [used] is on the [required] line, otherwise what to tell the user.
     * A project on [previousLine] is pointed at [previousLineLastMutflow], the
     * last mutflow release built for it.
     */
    fun mismatchMessage(
        used: String,
        mutflowVersion: String,
        required: String,
        previousLine: String,
        previousLineLastMutflow: String,
    ): String? {
        val usedLine = used.split(".").take(2).joinToString(".")
        if (usedLine == required) return null
        val newer = compareLines(usedLine, required) > 0
        return if (newer) {
            "This project uses Kotlin $used, but mutflow $mutflowVersion is built for Kotlin $required.x.\n" +
                "This combination is not supported.\n" +
                "Use a mutflow release built for Kotlin $usedLine, or Kotlin $required.x."
        } else {
            val olderRelease = if (usedLine == previousLine) {
                "or stay on mutflow $previousLineLastMutflow, the last release for Kotlin $previousLine.x."
            } else {
                "or use an older mutflow release for Kotlin $usedLine.x (see the README's version table)."
            }
            "This project uses Kotlin $used, but mutflow $mutflowVersion requires Kotlin $required.x.\n" +
                "This combination is not supported.\n" +
                "Upgrade Kotlin to $required.x, $olderRelease"
        }
    }

    private fun compareLines(a: String, b: String): Int {
        val x = a.split(".").map { it.toIntOrNull() ?: 0 }
        val y = b.split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val c = (x.getOrElse(i) { 0 }).compareTo(y.getOrElse(i) { 0 })
            if (c != 0) return c
        }
        return 0
    }
}
