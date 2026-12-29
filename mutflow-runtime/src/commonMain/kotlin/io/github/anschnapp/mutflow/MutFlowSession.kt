package io.github.anschnapp.mutflow

import kotlin.random.Random
import kotlin.time.TimeSource

/**
 * Identifier for [MutFlowSession] instances.
 *
 * Holds a plain string instead of java.util.UUID so the type can live in
 * common code; on the JVM the value is still a random UUID string
 * (see Platform.jvm.kt).
 */
data class SessionId(val value: String)

/**
 * Holds all mutation testing state for a single test class execution.
 *
 * Created by JUnit extension at the start of a @MutFlowTest class,
 * closed when the class finishes.
 */
class MutFlowSession internal constructor(
    val id: SessionId,
    val selection: Selection,
    val shuffle: Shuffle,
    val maxRuns: Int,
    private val expectedTestCount: Int = 0,
    private val traps: List<String> = emptyList(),
    private val includeTargets: List<String> = emptyList(),
    private val excludeTargets: List<String> = emptyList(),
    private val timeoutMs: Long = 60_000,
    private val verificationMode: VerificationMode = VerificationMode.STRICT,
    private val testBudget: TestBudget = TestBudget(),
    private val testClassName: String = "",
    private val resultsDirectory: String? = null
) {
    // Discovered points with their variant counts (built during baseline)
    private val discoveredPoints = mutableMapOf<String, Int>() // pointId -> variantCount

    // Metadata for discovered points (source location, operators)
    private val pointMetadata = mutableMapOf<String, PointMetadata>()

    // Touch counts from baseline run (how many tests touched each point)
    private val touchCounts = mutableMapOf<String, Int>() // pointId -> count

    // Mutations that have been tested in this session
    private val testedMutations = mutableSetOf<Mutation>()

    // Resolved trapped mutations (populated after baseline discovery)
    private val trappedMutations = mutableListOf<Mutation>()
    private var trapsResolved = false

    // Seed for Shuffle.PerRun mode - generated once per session
    private var sessionSeed: Long? = null

    // Track unique test IDs executed during baseline (for partial run detection)
    private val executedTestIds = mutableSetOf<String>()

    // Current run number (set by startRun, cleared by endRun)
    private var currentRun: Int? = null

    // Currently active mutation (for run >= 1)
    private var activeMutation: Mutation? = null

    // Tracks whether any test failed in the current run
    private var testFailedInCurrentRun: Boolean = false

    // Tracks whether any test failed during baseline (run 0)
    // If true, mutation runs are skipped - no point testing mutations when the implementation itself is broken
    private var baselineHadFailures: Boolean = false

    // Results of mutation testing: mutation -> result
    private val mutationResults = mutableMapOf<Mutation, MutationResult>()

    /**
     * Tracks a test execution during baseline.
     * Called by JUnit extension's AfterTestExecutionCallback.
     *
     * @param testId Unique identifier for the test (typically the test's unique ID)
     */
    fun trackTestExecution(testId: String) {
        executedTestIds.add(testId)
    }

    /**
     * Returns true if this is a partial test run (e.g., running a single test method from IDE).
     * Partial runs skip mutation testing because results would be misleading.
     */
    fun isPartialRun(): Boolean {
        if (expectedTestCount <= 0) return false
        return executedTestIds.size < expectedTestCount
    }

    /**
     * Selects the next mutation to test for the given run.
     * Called by JUnit extension when building invocation contexts.
     *
     * This is called AFTER the previous run has completed, so for run 1+
     * the baseline discovery has already happened.
     *
     * @param run Run number (must be >= 1)
     * @return The selected mutation, or null if exhausted or if this is a partial run
     */
    fun selectMutationForRun(run: Int): Mutation? {
        require(run >= 1) { "selectMutationForRun is only for mutation runs (run >= 1)" }

        if (isPartialRun()) {
            println("[mutflow] Partial test run detected (${executedTestIds.size}/$expectedTestCount tests) - skipping mutation testing")
            return null
        }

        if (baselineHadFailures) {
            println("[mutflow] Baseline tests failed - skipping mutation testing (fix your tests first)")
            return null
        }

        if (discoveredPoints.isEmpty()) {
            return null
        }

        // Resolve traps after baseline (when we have metadata)
        if (!trapsResolved) {
            resolveTraps()
            trapsResolved = true
        }

        return selectMutation(run)
    }

    /**
     * Resolves trap display names to actual Mutation objects.
     * Called once after baseline discovery when metadata is available.
     */
    private fun resolveTraps() {
        if (traps.isEmpty()) return

        // Build reverse lookup: displayName -> Mutation
        val displayNameToMutation = mutableMapOf<String, Mutation>()
        for ((pointId, variantCount) in discoveredPoints) {
            for (variantIndex in 0 until variantCount) {
                val mutation = Mutation(pointId, variantIndex)
                val displayName = getDisplayName(mutation)
                displayNameToMutation[displayName] = mutation
            }
        }

        // Resolve each trap
        for (trap in traps) {
            val mutation = displayNameToMutation[trap]
            if (mutation != null) {
                trappedMutations.add(mutation)
                println("[mutflow] Trap resolved: $trap")
            } else {
                println("[mutflow] WARNING: Trap not found: $trap")
                println("[mutflow]   Available mutations:")
                for (name in displayNameToMutation.keys.sorted()) {
                    println("[mutflow]     $name")
                }
            }
        }
    }

    /**
     * Starts a new run within this session.
     * Called by JUnit extension before each class template invocation.
     *
     * @param run Run number: 0 = baseline, 1+ = mutation runs
     * @param mutation The pre-selected mutation for this run (null for baseline)
     */
    fun startRun(run: Int, mutation: Mutation? = null) {
        require(run >= 0) { "run must be non-negative, got: $run" }
        currentRun = run
        activeMutation = mutation
        testFailedInCurrentRun = false
        timedOutInCurrentRun = false

        if (run == 0 && hasTargetFilter()) {
            if (includeTargets.isNotEmpty()) {
                val names = includeTargets.map { it.substringAfterLast('.') }
                println("[mutflow] Target filter active: including $names")
            }
            if (excludeTargets.isNotEmpty()) {
                val names = excludeTargets.map { it.substringAfterLast('.') }
                println("[mutflow] Target filter active: excluding $names")
            }
        }

        if (mutation != null) {
            testedMutations.add(mutation)
            println("[mutflow] Activated mutation: ${getDisplayName(mutation)}")
        }
    }

    private fun hasTargetFilter(): Boolean {
        return includeTargets.isNotEmpty() || excludeTargets.isNotEmpty()
    }

    // All tests that killed the current mutation (tracked for full per-test-per-mutation matrix)
    private val killedByTests = mutableSetOf<String>()

    /**
     * Marks that a test failed during the baseline run.
     * When baseline has failures, mutation runs are skipped entirely.
     */
    fun markBaselineFailure() {
        baselineHadFailures = true
    }

    /**
     * Marks that a test failed in the current run (mutation killed).
     * Called by JUnit extension's exception handler. Tracks ALL tests
     * that killed this mutation for full per-test-per-mutation analysis.
     *
     * @param testName The name of the test that killed the mutation
     */
    fun markTestFailed(testName: String) {
        if (activeMutation != null) {
            killedByTests.add(testName)
        }
        testFailedInCurrentRun = true
    }

    // Whether the current mutation run timed out
    private var timedOutInCurrentRun: Boolean = false

    /**
     * Marks that the current mutation run timed out (likely infinite loop).
     * Called by JUnit extension's exception handler when catching MutationTimedOutException.
     */
    fun markTestTimedOut() {
        timedOutInCurrentRun = true
        testFailedInCurrentRun = true
    }

    /**
     * Records the result of the current mutation run.
     * Called at the end of each mutation run.
     */
    fun recordMutationResult() {
        val mutation = activeMutation ?: return
        if (currentRun == null || currentRun == 0) return

        if (timedOutInCurrentRun) {
            mutationResults[mutation] = MutationResult.TimedOut
        } else if (testFailedInCurrentRun) {
            mutationResults[mutation] = MutationResult.Killed(killedByTests.toSet())
        } else {
            mutationResults[mutation] = MutationResult.Survived
        }
        killedByTests.clear()
    }

    /**
     * Returns true if we're in a mutation run and no test has failed.
     * This means the mutation survived (tests didn't catch it).
     */
    fun didMutationSurvive(): Boolean {
        return currentRun != null && currentRun!! > 0 && activeMutation != null && !testFailedInCurrentRun
    }

    /**
     * Returns the currently active mutation, if any.
     */
    fun getActiveMutation(): Mutation? = activeMutation

    /**
     * Returns the verification mode for this session.
     */
    fun getVerificationMode(): VerificationMode = verificationMode

    /**
     * Ends the current run.
     * Called by JUnit extension after each class template invocation.
     */
    fun endRun() {
        currentRun = null
        activeMutation = null
    }

    /**
     * Executes the block under mutation testing.
     *
     * For run 0: discovers mutation points and updates touch counts.
     * For run 1+: selects and activates a mutation.
     *
     * @param block The code under test
     * @return The result of the block
     * @throws MutationsExhaustedException if all mutations have been tested
     * @throws IllegalStateException if no run is active
     */
    fun <T> underTest(block: () -> T): T {
        val spec = registrySessionSpec()
        val (result, _) = MutationRegistry.withSession(spec.activeMutation, spec.timeoutMs, spec.onSessionEnd, block)
        return result
    }

    /**
     * Suspending counterpart of [underTest]: same run handling, for a block that suspends.
     *
     * @see MutFlow.coUnderTest
     */
    suspend fun <T> coUnderTest(block: suspend () -> T): T {
        val spec = registrySessionSpec()
        val (result, _) = MutationRegistry.coWithSession(spec.activeMutation, spec.timeoutMs, spec.onSessionEnd, block)
        return result
    }

    private class RegistrySessionSpec(
        val activeMutation: ActiveMutation?,
        val timeoutMs: Long,
        val onSessionEnd: (SessionResult) -> Unit
    )

    private fun registrySessionSpec(): RegistrySessionSpec {
        val run = currentRun
            ?: error("No run active. Call startRun() before underTest().")

        if (run == 0) {
            // Points are merged from the onSessionEnd hook rather than from the return
            // value, so that a block which throws (a test asserting an expected
            // exception) still contributes everything it discovered before throwing.
            return RegistrySessionSpec(activeMutation = null, timeoutMs = 0, onSessionEnd = ::mergeDiscoveredPoints)
        }

        val mutation = activeMutation
        val active = if (discoveredPoints.isEmpty() || mutation == null) {
            null
        } else {
            ActiveMutation(pointId = mutation.pointId, variantIndex = mutation.variantIndex)
        }
        return RegistrySessionSpec(activeMutation = active, timeoutMs = timeoutMs, onSessionEnd = {})
    }

    private fun mergeDiscoveredPoints(sessionResult: SessionResult) {
        // Merge discovered points and update touch counts
        for (point in sessionResult.discoveredPoints) {
            val isNew = point.pointId !in discoveredPoints
            discoveredPoints[point.pointId] = point.variantCount
            touchCounts[point.pointId] = (touchCounts[point.pointId] ?: 0) + 1
            if (isNew) {
                // Store metadata for display
                pointMetadata[point.pointId] = PointMetadata(
                    sourceLocation = point.sourceLocation,
                    originalOperator = point.originalOperator,
                    variantOperators = point.variantOperators,
                    occurrenceOnLine = point.occurrenceOnLine
                )
                val displayLoc = "(${point.sourceLocation})"
                println("[mutflow] Discovered mutation point: $displayLoc ${point.originalOperator} with ${point.variantCount} variants")
            }
        }
    }

    // ==================== Per-test wall-clock budget ====================

    // What each test took in the baseline run, summed over its runTest calls.
    private val baselineDurationsMs = threadSafeMutableMapOf<String, Long>()

    // What happens when an interrupted test still has not returned after the
    // grace period. Replaceable for tests; the default ends the JVM, as
    // nothing else can free a thread that ignores interruption.
    internal var onTestAbandoned: (message: String) -> Unit = { message ->
        printAbortDiagnostic(message)
        terminateProcess(1)
    }

    /**
     * Runs one test's body under the session's [TestBudget].
     *
     * Call it from the test framework integration around each test, on the
     * thread that executes the test. During the baseline run it measures the
     * test; during a mutation run it interrupts the test once it exceeds
     * `factor` times that measurement plus `slackMs`, and reports the excess
     * as a [MutationTimedOutException], which the integrations already treat
     * as a timed-out mutation. See [TestBudget] for why the loop guard alone
     * is not enough.
     *
     * @param testId Identifies the test across runs (a method name, a display
     *   name); it must be the same in the baseline and the mutation runs.
     */
    fun <T> runTest(testId: String, block: () -> T): T {
        val run = currentRun
            ?: error("No run active. Call startRun() before runTest().")
        val limitMs = if (run == 0) 0 else testBudget.limitForMutationRun(baselineDurationsMs[testId])
        val mutationName = activeMutation?.let(::getDisplayName)
        val interrupt = if (limitMs > 0) {
            scheduleInterrupt(limitMs, testBudget.graceMs, onExpired = MutationRegistry::tripLoopGuard) {
                val message = abandonedMessage(testId, mutationName, limitMs)
                writeAbortFile(testId, mutationName, limitMs, message)
                onTestAbandoned(message)
            }
        } else {
            null
        }

        val start = TimeSource.Monotonic.markNow()
        val outcome = runCatching(block)
        val expired = interrupt?.cancel() ?: false
        if (expired) MutationRegistry.resetLoopGuard()
        if (run == 0) {
            val elapsedMs = start.elapsedNow().inWholeMilliseconds
            baselineDurationsMs[testId] = (baselineDurationsMs[testId] ?: 0L) + elapsedMs
        }
        if (expired) {
            throw MutationTimedOutException(timedOutMessage(testId, mutationName, limitMs), outcome.exceptionOrNull())
        }
        return outcome.getOrThrow()
    }

    private fun timedOutMessage(testId: String, mutationName: String?, limitMs: Long): String = buildString {
        append("Test '").append(testId).append("' exceeded its wall-clock budget of ").append(limitMs).append(" ms")
        if (mutationName != null) {
            append(" with mutation ").append(mutationName).append(" active.\n")
            append("The mutation likely makes the code under test loop or wait forever. ")
            append("If the mutant is equivalent, add a // mutflow:ignore comment on the affected line.")
        } else {
            append(".")
        }
    }

    private fun abandonedMessage(testId: String, mutationName: String?, limitMs: Long): String =
        "[mutflow] ABORT: test '$testId' has not returned ${testBudget.graceMs} ms after being interrupted " +
            "for exceeding its $limitMs ms budget" +
            (if (mutationName != null) " with mutation $mutationName active" else "") +
            ". The thread cannot be stopped and holds the lock every later mutation run needs, " +
            "so the test JVM exits now. Add // mutflow:ignore on the affected line, or raise " +
            "MUTFLOW_TEST_BUDGET_GRACE_MS if the test only needed longer to notice the interrupt."

    /**
     * In [VerificationMode.ACCUMULATE], leaves an abort file next to the results files:
     * `<resultsDirectory>/<testClassName>.abort.json` (format: [MutflowFiles.buildAbortJson]).
     * The process exits right after, before this class writes its results file, so a tool
     * reading the directory would otherwise find nothing that says which test and mutation
     * stopped the run. Best effort: a failure to write must not keep the process from exiting.
     */
    private fun writeAbortFile(testId: String, mutationName: String?, limitMs: Long, message: String) {
        if (verificationMode != VerificationMode.ACCUMULATE || testClassName.isEmpty()) return
        val directory = resultsDirectory ?: DEFAULT_RESULTS_DIRECTORY
        try {
            val abort = AbortContent(testClassName, testId, mutationName, limitMs, testBudget.graceMs, message)
            writeResultsFile(directory, "$testClassName${MutflowFiles.ABORT_FILE_SUFFIX}", MutflowFiles.buildAbortJson(abort))
        } catch (e: Exception) {
            println("[mutflow] WARNING: could not write the abort file to $directory: ${e.message}")
        }
    }

    private fun selectMutation(run: Int): Mutation? {
        val untestedMutations = buildUntestedMutations()

        if (untestedMutations.isEmpty()) {
            return null
        }

        // Priority 1: Untested trapped mutations (in order provided)
        val untestedTraps = trappedMutations.filter { it in untestedMutations }
        if (untestedTraps.isNotEmpty()) {
            val trap = untestedTraps.first()
            println("[mutflow] Selecting trapped mutation: ${getDisplayName(trap)}")
            return trap
        }

        // Priority 2: Normal selection strategy
        val seed = when (shuffle) {
            Shuffle.PerRun -> getOrCreateSessionSeed() + run
            Shuffle.PerChange -> computePointsHash() + run
        }

        return when (selection) {
            Selection.PureRandom -> selectPureRandom(untestedMutations, seed)
            Selection.MostLikelyRandom -> selectMostLikelyRandom(untestedMutations, seed)
            Selection.MostLikelyStable -> selectMostLikelyStable(untestedMutations)
        }
    }

    private fun buildUntestedMutations(): List<Mutation> {
        val untested = mutableListOf<Mutation>()
        for ((pointId, variantCount) in discoveredPoints) {
            if (!isPointIncluded(pointId)) continue
            for (variantIndex in 0 until variantCount) {
                val mutation = Mutation(pointId, variantIndex)
                if (mutation !in testedMutations) {
                    untested.add(mutation)
                }
            }
        }
        return untested
    }

    /**
     * Extracts the class name from a pointId.
     * PointIds have the format "fully.qualified.ClassName_N" (e.g., "sample.Calculator_0").
     */
    private fun extractClassName(pointId: String): String {
        return pointId.substringBeforeLast('_')
    }

    /**
     * Checks whether a mutation point passes the include/exclude target filters.
     * - If includeTargets is non-empty, only points from those classes pass
     * - If excludeTargets is non-empty, points from those classes are rejected
     * - Both can be combined: include narrows first, exclude removes from that set
     */
    private fun isPointIncluded(pointId: String): Boolean {
        val className = extractClassName(pointId)
        if (includeTargets.isNotEmpty() && className !in includeTargets) return false
        if (excludeTargets.isNotEmpty() && className in excludeTargets) return false
        return true
    }

    private fun selectPureRandom(mutations: List<Mutation>, seed: Long): Mutation {
        val random = Random(seed)
        return mutations[random.nextInt(mutations.size)]
    }

    private fun selectMostLikelyRandom(mutations: List<Mutation>, seed: Long): Mutation {
        val weights = mutations.map { mutation ->
            val touchCount = touchCounts[mutation.pointId] ?: 1
            1.0 / touchCount
        }

        val totalWeight = weights.sum()
        val random = Random(seed)
        var pick = random.nextDouble() * totalWeight

        for ((index, weight) in weights.withIndex()) {
            pick -= weight
            if (pick <= 0) {
                return mutations[index]
            }
        }

        return mutations.last()
    }

    private fun selectMostLikelyStable(mutations: List<Mutation>): Mutation {
        return mutations.minWith(
            compareBy(
                { touchCounts[it.pointId] ?: 0 },
                { it.pointId },
                { it.variantIndex }
            )
        )
    }

    private fun computePointsHash(): Long {
        var hash = 17L
        for ((pointId, variantCount) in discoveredPoints.entries.sortedBy { it.key }) {
            hash = hash * 31 + pointId.hashCode()
            hash = hash * 31 + variantCount
        }
        return hash
    }

    private fun getOrCreateSessionSeed(): Long {
        if (sessionSeed == null) {
            sessionSeed = generateSeed()
            println("[mutflow] Session $id - Generated seed: $sessionSeed")
        }
        return sessionSeed!!
    }

    // ==================== Query methods ====================

    /**
     * Returns the current state of this session.
     */
    fun getState(): SessionState {
        return SessionState(
            discoveredPoints = discoveredPoints.toMap(),
            touchCounts = touchCounts.toMap(),
            testedMutations = testedMutations.toSet(),
            currentRun = currentRun,
            activeMutation = activeMutation
        )
    }

    /**
     * Returns true if there are untested mutations remaining.
     */
    fun hasUntestedMutations(): Boolean {
        return buildUntestedMutations().isNotEmpty()
    }

    /**
     * Returns a human-readable display name for a mutation.
     * Format: "(FileName.kt:line) original → variant"
     * Example: "(Calculator.kt:5) > → >="
     *
     * The compiler plugin builds the same name to match `mutflow { ignore; falsePositive }`
     * entries (SuppressionEntries.displayName); keep the two formats in sync.
     */
    fun getDisplayName(mutation: Mutation): String {
        val meta = pointMetadata[mutation.pointId]
        return if (meta != null) {
            val variantOp = meta.variantOperators.getOrNull(mutation.variantIndex) ?: "?"
            val occurrenceSuffix = if (meta.occurrenceOnLine > 1) " #${meta.occurrenceOnLine}" else ""
            "(${meta.sourceLocation}) ${meta.originalOperator} → $variantOp$occurrenceSuffix"
        } else {
            // Fallback for mutations without metadata
            "${mutation.pointId}:${mutation.variantIndex}"
        }
    }

    /**
     * Returns a summary of the mutation testing results.
     */
    fun getSummary(): MutationTestingSummary {
        val totalMutations = discoveredPoints
            .filter { isPointIncluded(it.key) }
            .values.sum()
        val tested = mutationResults.size
        val killed = mutationResults.count { it.value is MutationResult.Killed }
        val survived = mutationResults.count { it.value is MutationResult.Survived }
        val timedOut = mutationResults.count { it.value is MutationResult.TimedOut }
        val untested = totalMutations - tested

        return MutationTestingSummary(
            totalMutations = totalMutations,
            testedThisRun = tested,
            killed = killed,
            survived = survived,
            timedOut = timedOut,
            untested = untested,
            results = mutationResults.toMap()
        )
    }

    /**
     * Every mutation this session could have selected - the discovered points
     * that pass the target filter - with the verdict this test class gave it.
     * Mutations never activated (run cap, partial run) are [MutationStatus.UNTESTED].
     * This is what the ACCUMULATE results file contains.
     */
    fun collectResults(): List<MutationRecord> {
        val records = mutableListOf<MutationRecord>()
        for ((pointId, variantCount) in discoveredPoints.entries.sortedBy { it.key }) {
            if (!isPointIncluded(pointId)) continue
            for (variantIndex in 0 until variantCount) {
                val mutation = Mutation(pointId, variantIndex)
                val result = mutationResults[mutation]
                records.add(
                    MutationRecord(
                        pointId = pointId,
                        variantIndex = variantIndex,
                        displayName = getDisplayName(mutation),
                        status = when (result) {
                            is MutationResult.Killed -> MutationStatus.KILLED
                            MutationResult.Survived -> MutationStatus.SURVIVED
                            MutationResult.TimedOut -> MutationStatus.TIMED_OUT
                            null -> MutationStatus.UNTESTED
                        },
                        killedBy = (result as? MutationResult.Killed)?.testNames?.sorted().orEmpty()
                    )
                )
            }
        }
        return records
    }

    /**
     * In [VerificationMode.ACCUMULATE], writes [collectResults] as
     * `<resultsDirectory>/<testClassName>.json` for the Gradle report task to
     * merge. A no-op in every other mode.
     */
    fun writeResults() {
        if (verificationMode != VerificationMode.ACCUMULATE) return
        if (testClassName.isEmpty()) {
            println("[mutflow] WARNING: ACCUMULATE mode needs the test class name to write its results file; nothing written")
            return
        }
        val directory = resultsDirectory ?: DEFAULT_RESULTS_DIRECTORY
        val fileName = "$testClassName.json"
        writeResultsFile(directory, fileName, MutflowFiles.buildSessionResultsJson(testClassName, collectResults()))
        println("[mutflow] Results written to $directory/$fileName")
    }

    /**
     * Prints a summary of mutation testing results.
     */
    fun printSummary() {
        val summary = getSummary()

        println()
        println("╔════════════════════════════════════════════════════════════════╗")
        println("║                    MUTATION TESTING SUMMARY                    ║")
        println("╠════════════════════════════════════════════════════════════════╣")
        println("║  Total mutations discovered: ${summary.totalMutations.toString().padStart(3)}                              ║")
        println("║  Tested this run:            ${summary.testedThisRun.toString().padStart(3)}                              ║")
        println("║  ├─ Killed:                  ${summary.killed.toString().padStart(3)}  ✓                           ║")
        println("║  ├─ Survived:                ${summary.survived.toString().padStart(3)}  ${if (summary.survived > 0) "✗" else "✓"}                           ║")
        println("║  └─ Timed out:               ${summary.timedOut.toString().padStart(3)}  ${if (summary.timedOut > 0) "⏱" else "✓"}                           ║")
        println("║  Remaining untested:         ${summary.untested.toString().padStart(3)}                              ║")
        println("╠════════════════════════════════════════════════════════════════╣")

        val survivedMutations = mutableListOf<String>()
        val timedOutMutations = mutableListOf<String>()

        if (summary.results.isNotEmpty()) {
            println("║  DETAILS:                                                      ║")
            for ((mutation, result) in summary.results) {
                val mutationStr = getDisplayName(mutation)
                when (result) {
                    is MutationResult.Killed -> {
                        println("║  ✓ ${mutationStr.padEnd(61)}║")
                        result.testNames.sorted().forEach { testName ->
                            val testLine = "      killed by: $testName"
                            println("║${testLine.take(64).padEnd(64)}║")
                        }
                    }
                    is MutationResult.Survived -> {
                        survivedMutations.add(mutationStr)
                        println("║  ✗ ${mutationStr.padEnd(61)}║")
                        println("║      SURVIVED - no test caught this mutation!${" ".repeat(19)}║")
                    }
                    is MutationResult.TimedOut -> {
                        timedOutMutations.add(mutationStr)
                        println("║  ⏱ ${mutationStr.padEnd(61)}║")
                        println("║      TIMED OUT - likely causes an infinite loop${" ".repeat(15)}║")
                    }
                }
            }
        }

        println("╚════════════════════════════════════════════════════════════════╝")

        if (survivedMutations.isNotEmpty()) {
            println()
            println("To trap all survived mutations, add to your test annotation:")
            val trapsArg = survivedMutations.joinToString(", ") { "\"$it\"" }
            println("traps = [$trapsArg]")
        }

        if (timedOutMutations.isNotEmpty()) {
            println()
            println("To skip timed-out mutations, add // mutflow:ignore on the affected lines.")
        }
        println()
    }

    // ==================== Testing support ====================

    /**
     * Sets the session seed explicitly. Intended for testing only.
     */
    internal fun setSeed(seed: Long) {
        sessionSeed = seed
    }

    companion object {
        /**
         * Where ACCUMULATE results go when nothing says otherwise: relative to
         * the working directory, which under Gradle is the project directory.
         * The Gradle plugin sets MUTFLOW_RESULTS_DIR explicitly instead.
         */
        const val DEFAULT_RESULTS_DIRECTORY = "build/mutflow/results"
    }
}

/**
 * Snapshot of a session's state.
 */
data class SessionState(
    val discoveredPoints: Map<String, Int>,
    val touchCounts: Map<String, Int>,
    val testedMutations: Set<Mutation>,
    val currentRun: Int?,
    val activeMutation: Mutation?
)

/**
 * Result of testing a single mutation.
 */
sealed class MutationResult {
    data class Killed(val testNames: Set<String>) : MutationResult()
    data object Survived : MutationResult()
    data object TimedOut : MutationResult()
}

/**
 * Summary of mutation testing results for a session.
 */
data class MutationTestingSummary(
    val totalMutations: Int,
    val testedThisRun: Int,
    val killed: Int,
    val survived: Int,
    val timedOut: Int,
    val untested: Int,
    val results: Map<Mutation, MutationResult>
)

/**
 * Metadata for a mutation point, used for display formatting.
 */
internal data class PointMetadata(
    val sourceLocation: String,
    val originalOperator: String,
    val variantOperators: List<String>,
    val occurrenceOnLine: Int = 1
)
