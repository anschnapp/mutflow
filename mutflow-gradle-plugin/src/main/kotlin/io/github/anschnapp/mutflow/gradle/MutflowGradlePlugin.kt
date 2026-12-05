package io.github.anschnapp.mutflow.gradle

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.provider.Provider
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.file.SourceDirectorySet
import org.gradle.api.tasks.SourceSet
import org.gradle.api.tasks.testing.Test
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilerPluginSupportPlugin
import org.jetbrains.kotlin.gradle.plugin.SubpluginArtifact
import org.jetbrains.kotlin.gradle.plugin.SubpluginOption

abstract class MutflowExtension {
    abstract val enabled: Property<Boolean>
    abstract val targets: ListProperty<String>

    /**
     * Mutations to exclude without a comment in the production source. An
     * entry is either a line, `"Reassembly.kt:94"`, which suppresses every
     * mutation on it like a `// mutflow:ignore` comment, or a mutation name
     * as mutflow reports it, `"(Reassembly.kt:94) 0 → 1"`, which excludes only
     * that mutation. The compiler warns about an entry that no longer matches.
     * Applies to every target, JVM and Native.
     */
    abstract val ignore: ListProperty<String>

    /** Like [ignore], for reviewed equivalent mutants (`// mutflow:falsePositive`). */
    abstract val falsePositive: ListProperty<String>

    // ---- Run-loop settings (Kotlin Multiplatform projects) ----
    // A plain kotlin("jvm") project configures these per test class on
    // @MutFlowTest. A multiplatform project cannot: its commonTest classes
    // get that annotation synthesized by the compiler plugin, with default
    // arguments. So the DSL is the configuration surface there, and it
    // reaches both paths through the environment of the test task - the
    // orchestrator on Native, the mutflowJvmTest task on the JVM.

    /**
     * Maximum number of mutation runs per target. The baseline discovery run
     * always happens. Default: unlimited (test every discovered mutation).
     */
    abstract val maxMutationRuns: Property<Int>

    /** Per-underTest-block mutation deadline in milliseconds (infinite loop protection). */
    abstract val timeoutMs: Property<Long>

    /**
     * STRICT (default): surviving mutations fail the build.
     * LENIENT: survivors are reported but do not fail.
     * DISABLED: only the baseline run happens.
     * ACCUMULATE: no test class judges its survivors; the mutation test task
     * writes each class's results and the report task (`mutflowAccumulateReport`
     * for a plain JVM project, `mutflowJvmAccumulateReport` for a multiplatform
     * jvm() target) merges them across classes and gives the verdict. Those
     * tasks, and `mutflowAccumulateTest` in a plain JVM project, exist only in
     * this mode; the ordinary `test` task then runs the baseline only. A
     * timeout still fails its test class, as in every mode.
     * The MUTFLOW_VERIFICATION_MODE environment variable overrides this.
     */
    abstract val verificationMode: Property<String>

    /**
     * Wall-clock budget per test during mutation runs, as a multiple of the
     * test's own baseline duration (0 disables). Catches mutations that make
     * the code under test wait forever. jvm() target only; a hung native run
     * is caught by the orchestrator's process timeout instead.
     */
    abstract val testBudgetFactor: Property<Int>

    /** Fixed allowance in milliseconds added to the scaled baseline duration. */
    abstract val testBudgetSlackMs: Property<Long>

    /**
     * How long in milliseconds an interrupted test may keep running before the
     * test JVM is abandoned with a diagnostic (0 never abandons).
     */
    abstract val testBudgetGraceMs: Property<Long>

    /** Whether the ACCUMULATE report task fails the build on surviving mutations. */
    abstract val failOnSurvivors: Property<Boolean>

    /**
     * Kotlin Multiplatform only: whether the plugin adds `mutflow-annotations`
     * to `commonMain` and `mutflow-runtime` to `commonTest` (default true).
     * Common dependencies reach every target, including targets mutflow
     * publishes no artifacts for, and `commonMain`'s ends up in a published
     * library's metadata. When false, the plugin adds `mutflow-runtime` only
     * to the test source sets of the `jvm()` target and of the native targets
     * mutflow publishes, and wires mutation testing only into those targets;
     * the others build as if the plugin were absent. Production code then has
     * no mutflow dependency, so name the classes to mutate with [targets]
     * instead of `@MutationTarget`.
     */
    abstract val commonDependencies: Property<Boolean>
}

/**
 * Gradle plugin for mutflow mutation testing.
 *
 * This plugin:
 * 1. Creates a 'mutatedMain' source set that compiles the same sources as 'main'
 *    but with the mutflow compiler plugin applied
 * 2. Configures tests to use mutatedMain classes instead of main
 * 3. Adds required mutflow dependencies
 *
 * Result: Production JAR is clean (no mutations), tests run against mutated code.
 */
class MutflowGradlePlugin : Plugin<Project>, KotlinCompilerPluginSupportPlugin {

    companion object {
        const val MUTATED_MAIN = "mutatedMain"

        /**
         * The annotation TestClassAnnotator synthesizes onto multiplatform
         * test classes. Lives in mutflow-junit6, which is only on the
         * mutatedTest classpath of a jvm() target - hence the string constant
         * rather than a type reference.
         */
        const val MUTFLOW_TEST_ANNOTATION = "io.github.anschnapp.mutflow.junit.MutFlowTest"
        const val GROUP_ID = "io.github.anschnapp.mutflow"
        private const val DEBUG = false

        private fun debug(msg: String) {
            if (DEBUG) {
                println("[MUTFLOW-GRADLE] $msg")
            }
        }
    }

    override fun apply(target: Project) {
        debug("apply() called for project: ${target.name}")

        val extension = target.extensions.create("mutflow", MutflowExtension::class.java)
        extension.enabled.convention(
            target.providers.gradleProperty("mutflow.enabled")
                .map { it.toBoolean() }
                .orElse(true)
        )
        extension.targets.convention(emptyList())
        extension.ignore.convention(emptyList())
        extension.falsePositive.convention(emptyList())
        extension.maxMutationRuns.convention(Int.MAX_VALUE)
        extension.timeoutMs.convention(60_000L)
        extension.verificationMode.convention("STRICT")
        extension.testBudgetFactor.convention(3)
        extension.testBudgetSlackMs.convention(1_000L)
        extension.testBudgetGraceMs.convention(10_000L)
        extension.failOnSurvivors.convention(true)
        extension.commonDependencies.convention(true)

        target.plugins.withId("org.jetbrains.kotlin.multiplatform") {
            KotlinVersionCheck.check(target)
            debug("  kotlin.multiplatform plugin detected, configuring native mutation testing...")
            MutflowKmpSupport.configure(target, extension)
        }

        target.plugins.withId("org.jetbrains.kotlin.jvm") {
            KotlinVersionCheck.check(target)
            debug("  kotlin.jvm plugin detected, configuring...")
            target.afterEvaluate {
                if (extension.enabled.get()) {
                    debug("  mutflow is enabled, configuring source sets and dependencies")
                    configureSourceSets(target)
                    addDependencies(target)
                    configureAccumulateTasks(target, extension)
                } else {
                    debug("  mutflow is disabled, skipping configuration")
                    // Add annotations and test dependencies so code still compiles
                    target.dependencies.add(
                        "implementation",
                        "$GROUP_ID:mutflow-annotations:$MUTFLOW_VERSION"
                    )
                    target.dependencies.add(
                        "testImplementation",
                        "$GROUP_ID:mutflow-junit6:$MUTFLOW_VERSION"
                    )
                }
            }
            debug("  configuration complete")
        }
    }

    /**
     * Gets the Kotlin source directory set from a Java source set.
     * The Kotlin plugin adds a "kotlin" extension to each SourceSet.
     */
    private fun SourceSet.kotlinSourceDirectorySet(): SourceDirectorySet? {
        return extensions.findByName("kotlin") as? SourceDirectorySet
    }

    private fun configureSourceSets(project: Project) {
        debug("configureSourceSets()")
        val sourceSets = project.extensions.getByType(SourceSetContainer::class.java)
        val mainSourceSet = sourceSets.getByName("main")
        val mainKotlin = mainSourceSet.kotlinSourceDirectorySet()

        debug("  main java.srcDirs: ${mainSourceSet.java.srcDirs}")
        debug("  main kotlin.srcDirs: ${mainKotlin?.srcDirs ?: "N/A"}")

        // Create mutatedMain source set that mirrors main sources
        val mutatedMain = sourceSets.create(MUTATED_MAIN) { sourceSet ->
            sourceSet.java.srcDirs(mainSourceSet.java.srcDirs)
            sourceSet.resources.srcDirs(mainSourceSet.resources.srcDirs)
            // Copy Kotlin sources - must be done after source set creation
            // because the kotlin extension is added by the Kotlin plugin
        }

        // Configure Kotlin sources for mutatedMain (must be done after creation)
        val mutatedMainKotlin = mutatedMain.kotlinSourceDirectorySet()
        if (mainKotlin != null && mutatedMainKotlin != null) {
            mutatedMainKotlin.srcDirs(mainKotlin.srcDirs)
            debug("  configured kotlin.srcDirs for mutatedMain")
        } else {
            debug("  WARNING: Could not configure Kotlin sources (mainKotlin=$mainKotlin, mutatedMainKotlin=$mutatedMainKotlin)")
        }

        debug("  created mutatedMain source set")
        debug("    java.srcDirs: ${mutatedMain.java.srcDirs}")
        debug("    kotlin.srcDirs: ${mutatedMainKotlin?.srcDirs ?: "N/A"}")

        // mutatedMain needs same dependencies as main
        project.configurations.named("${MUTATED_MAIN}Implementation") {
            it.extendsFrom(project.configurations.getByName("implementation"))
        }
        project.configurations.named("${MUTATED_MAIN}CompileOnly") {
            it.extendsFrom(project.configurations.getByName("compileOnly"))
        }
        project.configurations.named("${MUTATED_MAIN}RuntimeOnly") {
            it.extendsFrom(project.configurations.getByName("runtimeOnly"))
        }
        debug("  configured dependency inheritance")

        // Tests use mutatedMain output instead of main
        project.dependencies.add("testImplementation", mutatedMain.output)

        // Configure test tasks to use mutatedMain classes FIRST on classpath
        // This ensures mutated classes are loaded instead of original main classes
        project.tasks.withType(Test::class.java).configureEach { testTask ->
            testTask.dependsOn("compileMutatedMainKotlin")
            // Prepend mutatedMain class directories to the classpath
            // Only classes, not resources - to avoid breaking Spring/Testcontainers resource loading
            testTask.classpath = project.files(mutatedMain.output.classesDirs) + testTask.classpath
            debug("  configured test task '${testTask.name}' to use mutatedMain classes first")
        }
    }

    /**
     * The ACCUMULATE pipeline of a plain JVM project. Exists only in ACCUMULATE mode:
     * mutflowAccumulateTest writes one results file per test class,
     * mutflowAccumulateReport merges them and judges, and the stock `test`
     * task drops to the baseline, since per-class verdicts mean nothing here.
     */
    private fun configureAccumulateTasks(project: Project, extension: MutflowExtension) {
        val mode = (System.getenv("MUTFLOW_VERIFICATION_MODE") ?: extension.verificationMode.get()).uppercase()
        if (mode != "ACCUMULATE") return

        val testSourceSet = project.extensions.getByType(SourceSetContainer::class.java).getByName("test")

        val accumulateTest = project.tasks.register("mutflowAccumulateTest", Test::class.java) { task ->
            task.group = "verification"
            task.description = "Runs mutflow in ACCUMULATE mode and writes one results file per test class"
            task.testClassesDirs = testSourceSet.output.classesDirs
            // Appended, not assigned: the withType(Test) hook in configureSourceSets
            // prepends the mutatedMain classes, and it may run before this action.
            task.classpath += testSourceSet.runtimeClasspath
            task.useJUnitPlatform()
            task.environment("MUTFLOW_VERIFICATION_MODE", "ACCUMULATE")
            task.inputs.property("mutflow.verificationMode", "ACCUMULATE")
        }
        project.tasks.named("test", Test::class.java) { task ->
            task.environment("MUTFLOW_VERIFICATION_MODE", "DISABLED")
            task.inputs.property("mutflow.verificationMode", "DISABLED")
        }
        MutflowAccumulate.wire(
            project = project,
            extension = extension,
            testTask = accumulateTest,
            reportTaskName = "mutflowAccumulateReport",
            resultsDirectory = project.layout.buildDirectory.dir("mutflow/results")
        )
    }

    private fun addDependencies(project: Project) {
        // Production only needs annotations (no mutation runtime infrastructure)
        project.dependencies.add(
            "implementation",
            "$GROUP_ID:mutflow-annotations:$MUTFLOW_VERSION"
        )
        // MutatedMain needs MutationRegistry for compiler-generated check() calls
        project.dependencies.add(
            "${MUTATED_MAIN}Implementation",
            "$GROUP_ID:mutflow-core:$MUTFLOW_VERSION"
        )
        project.dependencies.add(
            "testImplementation",
            "$GROUP_ID:mutflow-junit6:$MUTFLOW_VERSION"
        )
    }

    // KotlinCompilerPluginSupportPlugin implementation

    override fun getCompilerPluginId(): String {
        debug("getCompilerPluginId() -> io.github.anschnapp.mutflow")
        return "io.github.anschnapp.mutflow"
    }

    override fun getPluginArtifact(): SubpluginArtifact {
        debug("getPluginArtifact() -> $GROUP_ID:mutflow-compiler-plugin:$MUTFLOW_VERSION")
        return SubpluginArtifact(
            groupId = GROUP_ID,
            artifactId = "mutflow-compiler-plugin",
            version = MUTFLOW_VERSION
        )
    }

    override fun isApplicable(kotlinCompilation: KotlinCompilation<*>): Boolean {
        val project = kotlinCompilation.target.project
        val extension = project.extensions.findByType(MutflowExtension::class.java)
        val enabled = extension?.enabled?.get() ?: true
        // A mutated compilation of a target the plugin leaves unwired has no
        // mutflow-core to call, so it compiles uninstrumented.
        val wired = extension == null || MutflowKmpSupport.isWired(kotlinCompilation.target, extension).get()
        val isApplicable = enabled && wired &&
            (kotlinCompilation.name == MUTATED_MAIN || isAnnotatableTestCompilation(kotlinCompilation))
        debug("isApplicable(compilation='${kotlinCompilation.name}', enabled=$enabled) -> $isApplicable")
        return isApplicable
    }

    /**
     * The mutatedTest compilation of a multiplatform jvm() target, which needs
     * the plugin purely to synthesize @MutFlowTest onto its test classes (no
     * mutation happens in test code).
     *
     * Restricted to the JVM platform on purpose: a native mutatedTest has no
     * JUnit on its classpath, so the annotation FQN would not resolve and the
     * annotator would only produce a warning. A plain kotlin("jvm") project
     * never reaches this branch either - it has no compilation by that name,
     * and its test classes are hand-annotated.
     */
    private fun isAnnotatableTestCompilation(kotlinCompilation: KotlinCompilation<*>): Boolean =
        kotlinCompilation.name == MutflowKmpSupport.MUTATED_TEST &&
            kotlinCompilation.target.platformType == KotlinPlatformType.jvm

    override fun applyToCompilation(
        kotlinCompilation: KotlinCompilation<*>
    ): Provider<List<SubpluginOption>> {
        debug("applyToCompilation(compilation='${kotlinCompilation.name}')")
        val project = kotlinCompilation.target.project
        val extension = project.extensions.findByType(MutflowExtension::class.java)
        return project.provider {
            val options = mutableListOf<SubpluginOption>()
            if (isAnnotatableTestCompilation(kotlinCompilation)) {
                // Annotate mode only. Passing no target patterns leaves the
                // mutation transformer looking for @MutationTarget classes
                // that test sources do not contain, so it is a no-op here.
                options.add(SubpluginOption("annotateTestClasses", MUTFLOW_TEST_ANNOTATION))
            } else {
                extension?.targets?.get()?.forEach { target ->
                    options.add(SubpluginOption("target", target))
                }
                extension?.ignore?.get()?.forEach { entry ->
                    options.add(SubpluginOption("ignore", entry))
                }
                extension?.falsePositive?.get()?.forEach { entry ->
                    options.add(SubpluginOption("falsePositive", entry))
                }
            }
            options
        }
    }
}
