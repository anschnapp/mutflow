package io.github.anschnapp.mutflow.compiler

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI

/**
 * IR generation extension that transforms mutation points.
 *
 * This extension runs during IR lowering and:
 * 1. Finds classes annotated with @MutationTarget
 * 2. Transforms comparison operators into mutation-aware branches
 */
class MutflowIrGenerationExtension(
    private val targetPatterns: List<String> = emptyList(),
    /**
     * When set, test classes in files that use MutFlow.underTest get this
     * annotation synthesized onto them, so a commonTest class can carry a
     * JVM-only annotation it cannot name in source. See TestClassAnnotator.
     */
    private val annotateTestClasses: String? = null,
    private val messageCollector: MessageCollector = MessageCollector.NONE,
    /** `mutflow { ignore }` entries; see [SuppressionEntries]. */
    private val ignore: List<String> = emptyList(),
    /** `mutflow { falsePositive }` entries; see [SuppressionEntries]. */
    private val falsePositive: List<String> = emptyList()
) : IrGenerationExtension {

    companion object {
        private const val DEBUG = false
        private fun debug(msg: String) {
            if (DEBUG) {
                val logFile = java.io.File("/tmp/mutflow-debug.log")
                logFile.appendText("[MUTFLOW-EXTENSION] $msg\n")
                println("[MUTFLOW-EXTENSION] $msg")
            }
        }
    }

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        debug("generate() called!")
        debug("  module: ${moduleFragment.name}")
        debug("  files: ${moduleFragment.files.map { it.fileEntry.name }}")
        val suppressions = SuppressionEntries(ignore, falsePositive)
        val transformer = MutflowIrTransformer(pluginContext, targetPatterns = targetPatterns, suppressions = suppressions)
        moduleFragment.transform(transformer, null)
        debug("  transformation complete")

        // Warn about entries that excluded nothing, so they do not go stale silently.
        // Only files of this compilation count: in a multiplatform project every target gets the
        // same list, and an entry for a jvmMain file must not warn while linuxX64 compiles.
        val compiledFiles = moduleFragment.files.mapTo(mutableSetOf()) { it.fileEntry.name.substringAfterLast('/') }
        suppressions.unmatched(compiledFiles).forEach { warning ->
            messageCollector.report(CompilerMessageSeverity.WARNING, warning)
        }

        if (annotateTestClasses != null) {
            moduleFragment.transform(
                TestClassAnnotator(pluginContext, annotateTestClasses, messageCollector),
                null
            )
            debug("  test class annotation complete")
        }
    }
}
