package io.github.anschnapp.mutflow.compiler

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.config.CommonConfigurationKeys
import org.jetbrains.kotlin.config.MessageCollectorAccess

/**
 * Entry point for the mutflow compiler plugin.
 *
 * Registers the IR generation extension that transforms mutation points
 * in @MutationTarget annotated classes.
 */
@OptIn(ExperimentalCompilerApi::class)
class MutflowCompilerPluginRegistrar : CompilerPluginRegistrar() {

    companion object {
        private const val DEBUG = false
        private fun debug(msg: String) {
            if (DEBUG) {
                val logFile = java.io.File("/tmp/mutflow-debug.log")
                logFile.appendText("[MUTFLOW-REGISTRAR] $msg\n")
                println("[MUTFLOW-REGISTRAR] $msg")
            }
        }
    }

    override val supportsK2: Boolean
        get() {
            debug("supportsK2 called -> true")
            return true
        }

    override val pluginId: String = "io.github.anschnapp.mutflow"

    // Kotlin 2.4.20 marks MESSAGE_COLLECTOR_KEY with the MessageCollectorAccess
    // opt-in. The IR transformers report from deep inside the tree walk, where
    // only a MessageCollector is in scope, so we grab it here and pass it down.
    @OptIn(MessageCollectorAccess::class)
    override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) {
        debug("registerExtensions() called!")
        debug("  configuration: $configuration")
        val targetPatterns = configuration.get(MUTFLOW_TARGET_PATTERNS_KEY) ?: emptyList()
        debug("  target patterns: $targetPatterns")
        val annotateTestClasses = configuration.get(MUTFLOW_ANNOTATE_TEST_CLASSES_KEY)
        debug("  annotate test classes: $annotateTestClasses")
        val messageCollector = configuration.get(CommonConfigurationKeys.MESSAGE_COLLECTOR_KEY)
            ?: MessageCollector.NONE
        IrGenerationExtension.registerExtension(
            MutflowIrGenerationExtension(
                targetPatterns,
                annotateTestClasses,
                messageCollector,
                ignore = configuration.get(MUTFLOW_IGNORE_KEY) ?: emptyList(),
                falsePositive = configuration.get(MUTFLOW_FALSE_POSITIVE_KEY) ?: emptyList()
            )
        )
        debug("  IrGenerationExtension registered")
    }
}
