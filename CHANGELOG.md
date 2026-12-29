# Changelog

## [1.10.0]
### Added
- `mutflow { ignore = listOf(...); falsePositive = listOf(...) }` excludes mutations from the build configuration instead of a comment in production code. An entry is a mutation name as mutflow reports it, `(File.kt:line) original → variant`; it excludes only that mutation, and the other mutations on the line keep their names. Whole lines are excluded with a `// mutflow:ignore` comment, which moves with the code; a bare `File.kt:line` entry is reported as malformed. The compiler warns about an entry that no longer matches any mutation, naming it, so entries do not go stale silently after code moves. The entries reach the compiler plugin like `targets` and apply to every target, JVM and Native; the compiler plugin options are `ignore` and `falsePositive`. (#44)
- `MutFlow.coUnderTest {}`, the suspending counterpart of `underTest {}`. In a coroutine test the action is usually a suspend call inside kotlinx-coroutines-test `runTest { }`, which `underTest {}` cannot take, so tests wrapped the whole `runTest` and had their Arrange step mutated too. `coUnderTest` wraps only the action, may suspend and resume on other threads, and shares one lock with `underTest`. On the JVM the registry lock is now a one-permit semaphore instead of a monitor, so a suspended block can release it from the thread it resumed on; a nested session on the same thread still fails with "Session already active". A block that a mutant leaves suspended forever is closed when its run ends, with a warning, so the mutants after it are not falsely reported as killed. No new module and no kotlinx-coroutines dependency. (#48)
- In `ACCUMULATE` mode, an abandoned test leaves `<TestClass>.abort.json` in the results directory (`MUTFLOW_RESULTS_DIR`, else `build/mutflow/results`). The test JVM exits before the class writes its results file, so a tool reading the directory had nothing that said which test and mutation stopped the run. The file uses the `MutflowFiles` JSON format (`buildAbortJson` / `parseAbortJson`) with `testClass`, `testId`, `mutation` (null if none was active), `limitMs`, `graceMs` and the `message`; it is written best effort before the exit. The abort itself fails the test task, so `mutflowAccumulateReport` does not run after it; run separately on that directory, the report leaves the file out of the merge and fails listing every abort, regardless of `failOnSurvivors`. (#42)

### Fixed
- Malformed mutation result files are rejected instead of being read with a wrong value. The reader accepted `01` as variant index 1, non-ASCII digits, a raw newline inside a test class name, and `\u+041` as `A`. It now fails with a `MutflowFileFormatException`, so the Gradle report can name the broken file. (#54)

### Contributors
A warm welcome to @ShiroKSH, whose first contribution to mutflow makes the result file reader strict: two precise fixes, each with a regression test that failed before it (#54).

Thanks to @trancee for all three features in this release, and above all for the great findings behind them. Each one started as a precise report from using mutflow on real projects: a setup step that was mutated along with the code under test, so mutants counted as killed without the behaviour being checked (#48, #52), equivalent mutants that could only be excluded by editing production code (#44, #51), and an aborted run that left tools without the test and mutation that caused it (#42, #53).

## [1.9.0]
### Added
- `mutflow { commonDependencies = false }` for Kotlin Multiplatform projects. The plugin adds `mutflow-annotations` to `commonMain` and `mutflow-runtime` to `commonTest`, which reach every target: a project that also builds a target mutflow does not publish (`iosArm64`, `js`, ...) failed to resolve mutflow when compiling it, and a published library carried `mutflow-annotations` in its metadata. With the option off, the plugin adds `mutflow-runtime` only to the test source sets of the `jvm()` target and the published native targets and wires mutation testing only into those; the other targets build as if the plugin were absent, and the classes to mutate are named with `targets`. Verified with a `jvm()` + `iosArm64()` library: `iosArm64` compiles, the published POM and `.module` contain no mutflow, and `mutflowJvmTest` still runs every mutant. The default is unchanged, and a plain `kotlin("jvm")` project is unaffected. The plugin now also warns at configuration time, naming the targets, when the common dependencies are on and a declared target has no published mutflow artifacts. (#43)

### Fixed
- mutflow no longer raises a project's Kotlin version, and the Kotlin version check added in 1.8.0 now works. The Gradle plugin published a dependency on `kotlin-gradle-plugin-api`, which raised the project's Kotlin Gradle plugin to 2.5.0. With 1.8.0, a project declaring Kotlin 2.4.x was therefore silently built with Kotlin 2.5.0, production code and its `kotlin-stdlib` included, and the check saw 2.5.0 and passed. The dependency is gone, and such a project now stops with the version mismatch error: upgrade Kotlin to 2.5.x, or use mutflow 1.7.1 to stay on 2.4.x. If you built with 1.8.0 while declaring an older Kotlin, rebuild after choosing one. Projects on Kotlin 2.5.x need no change.

### Contributors
Thanks to @trancee for the `commonDependencies` option (#50).

## [1.8.0]
### Changed
- Requires Kotlin 2.5. mutflow is built with Kotlin 2.5.0 and its artifacts require `kotlin-stdlib` 2.5.0; any 2.5.x patch release works. mutflow 1.7.1 is the last release for Kotlin 2.4.x.
- The Gradle plugin stops the build when the project's Kotlin minor version differs from the one mutflow is built for. A compiler plugin only runs on the Kotlin minor it was built against, and a mismatch failed deep inside compilation with an error that did not name the cause, or ran unsupported. The error names the Kotlin version mutflow needs and, for the previous minor, the last mutflow release that supports it.
- Dependency updates: Kotlin 2.4.21 → 2.5.0, Gradle 9.8.2 → 9.9.3.

### Fixed
- The `[mutflow] ABORT:` diagnostic of an abandoned test could be missing from the build output. It was printed to `System.out` right before the JVM exits, and a Gradle test worker forwards that output asynchronously, so the exit could drop it. On the JVM it is now also written synchronously to the process's own stderr, which Gradle drains before it reports the worker's exit; it shows up even without `showStandardStreams`. (#42)

### Contributors
Thanks to @trancee for tracking the missing ABORT diagnostic down to Gradle's asynchronous output forwarding, and for the fix with a test that reproduces it in a child JVM (#49).

## [1.7.1]
### Fixed
- mutflow no longer raises a consumer's `kotlin-stdlib`. The published artifacts required the stdlib mutflow was built with (2.4.20), so a project on Kotlin 2.4.0 or 2.4.10 got its stdlib bumped, production runtime classpath included, since `mutflow-annotations` is an `implementation` dependency. They now require 2.4.0, and the project's own Kotlin version decides. Verified with consumers on Kotlin 2.4.0 and 2.4.10.

### Changed
- Minor version updates: Kotlin 2.4.20 → 2.4.21, Gradle 9.8.1 → 9.8.2.

## [1.7.0]
### Changed
- The body removal of a Unit lambda is named after the call it is passed to or the variable or property it initialises: `(Screen.kt:92) onEach {} → removed` instead of `<anonymous>() → removed`, also for a lambda converted to a Java or `fun interface` type. Two lambdas on one line (`flow.onEach { … }.catch { … }`) no longer differ only by `#2`. A lambda that is returned or stored elsewhere keeps `<anonymous>()`. Point ids are unchanged; results compared across runs by display name see the new names. (#39)

### Added
- `VerificationMode.ACCUMULATE` and the `mutflowAccumulateReport` Gradle task: a merged verdict across test classes. A single test class cannot tell whether a survivor is a real gap when other classes exercise the same production code. In `ACCUMULATE` mode no class judges its survivors; each writes every mutation it reached with its verdict to `build/mutflow/results/<TestClass>.json` (same dependency-free JSON writer as the native path, format in `MutflowFiles`), and `mutflowAccumulateReport` (`mutflowJvmAccumulateReport` for a multiplatform `jvm()` target) merges them: killed by any class wins, a timeout counts as killed, a mutant survives only if no class that reached it killed it. It writes `build/reports/mutflow/mutation-report.md` with survivors grouped by production class and the test classes that reached them, and fails the build on survivors unless `mutflow { failOnSurvivors = false }`. A timeout still fails its test class right away, as in every mode, so the line can be marked `// mutflow:ignore`. The tasks exist only in `ACCUMULATE` mode: a plain JVM project gets `mutflowAccumulateTest` to run the mutations, and its ordinary `test` task runs the baseline only. Classes on the JUnit 4 runner take part the same way as `@MutFlowTest` classes. (#24)

### Contributors
Thanks to @rikshot for both changes in this release, above all `ACCUMULATE`, which tells a real gap from a survivor another test class covers. And thanks for the continuous improvements and fixes beyond this release, each one carefully worked out and tested. mutflow has gained a lot from them.

## [1.6.2]
### Fixed
- Code that the kotlinx.serialization plugin generates is no longer mutated. In a build that passes mutflow with `-Xplugin` alone, mutflow runs after that plugin and found its code in the target: the `write$Self` function of a `@Serializable` class, and, when a pattern such as `com.example.Event.**` also matched it, the `$serializer` object nested in the class. A class with two properties got nine mutants nobody wrote (`write$Self() → removed`, `serialize() → removed`, `shouldEncodeElementDefault() → !shouldEncodeElementDefault()`, `decodeSequentially() → !decodeSequentially()` and comparisons), reported on line 0 or on the class declaration. A class another compiler plugin declares is now never a target, and members with the serialization plugin's own origin are skipped like the compiler-generated ones. With mutflow on the compiler plugin classpath it runs first and never saw this code, which is why the sample module pins the order for its new `SerializableTarget`.

## [1.6.1]
### Fixed
- Boolean inversion no longer mutates a call whose result is the discarded value of a scope function, `synchronized` or `use`. In `x?.let { list.add(it) }` as a statement, `add` is the lambda's last expression, so it was taken for a used result and inverted, although its value only becomes the value of `let`, which nobody reads: an equivalent mutant that every test class reaching the line had to run and none could kill. A discarded `let`, `run`, `with`, `synchronized` or `use` now marks what its lambda returns, the last expression and every `return@let`, as discarded too, through nested calls of these. Other functions that take a lambda are unchanged: `items.any { seen.add(it) }` reads the lambda's result, so its inversion stays.

## [1.6.0]
### Added
- Per-test wall-clock budget for mutations that hang outside loops. The loop guard only sees loops in mutated code; a mutation that makes the code under test wait forever (a flow that never emits, a latch never released) parked the test thread and hung the build. Every test now gets a budget during mutation runs, `testBudgetFactor` times its own baseline duration plus `testBudgetSlackMs` (default 3× + 1 s); a test exceeding it is interrupted and reported as timed out, like a loop timeout. A tight loop never looks at the interrupt, so running out of budget also trips the loop guard, and an endless loop fails on its next iteration as a normal timeout. The baseline run is the reference and has no budget. An interrupted test that still has not returned after `testBudgetGraceMs` abandons the run with a diagnostic (the JVM exits), since such a thread cannot be stopped and holds the lock every later run needs. The budget lives in `MutFlowSession.runTest`, so any test framework integration can enforce it; the JUnit 6 extension and the JUnit 4 runner wrap each test method (rules and `@Before`/`@After` stay outside it). New `@MutFlowTest` parameters, `mutflow { }` DSL properties for the `jvm()` target, and `MUTFLOW_TEST_BUDGET_FACTOR`, `MUTFLOW_TEST_BUDGET_SLACK_MS`, `MUTFLOW_TEST_BUDGET_GRACE_MS` overrides. (#23)
- `MutationTimedOutException` gained a `cause`, carrying whatever an interrupted test threw.

## [1.5.1]
### Fixed
- Compiler crash on arithmetic with an operator declared as an extension inside a class or object (`object Ops { operator fun Money.plus(that: Money): Money }`, called through `with(Ops) { a + b }` or an import of `Ops.plus`). Such a call passes the object as dispatch receiver in front of the two operands, and the variant took the receiver for the left operand and dropped the right one, so codegen failed with `No argument for parameter`. All the arguments are now hoisted and passed on, the last two being the operands. The replacement operator was also the first one of that name in the class, whatever its operand types; it is now the one with the same receivers, parameters and return type. Without such a counterpart, a primitive keeps the first operator of that name as before (`Char - Char` becomes `Char.plus(Int)`), and any other operator is not mutated. (#35)
- Arithmetic mutants of primitives with operands of different types compute the swapped operator. They called the first overload of that name, `Int.minus(Byte)` for an `Int`: the `-` mutant of `1 + 5_000_000_000L` gave `-705032703` instead of `-4999999999`, and the one of `1 + 0.5` gave `1.0` instead of `0.5`, so a test could kill them without checking the arithmetic.
- An operator of a user class whose counterpart takes other operand types (`Vec.plus(Vec)` beside `Vec.minus(Int)`) is no longer mutated. Its mutant passed a `Vec` where an `Int` was expected and failed with a `ClassCastException`, so any test killed it by crashing, whatever it asserted.

### Contributors
Thanks to @akuma8 for finding the crash on a real project and for the fix with its regression targets (#35, #36).

## [1.5.0]
### Added
- Top-level functions and properties can be mutation targets. The transformer only ever entered a target through a class, so a file of top-level functions had no mutations at all and its tests scored nothing, whatever they checked. A file is now a target through `@file:MutationTarget`, or through a pattern naming its facade class (`com.example.StringUtilsKt`, or the `@file:JvmName` name). Mutation ids of top-level code carry the facade class name, or, for the parts of a `@file:JvmMultifileClass` facade, the part class name (`com.example.Utils__StringUtilsKt`), since every part numbers its points from zero and ids on the shared facade name would collide. Classes declared in the file stay targets of their own. (#33)

### Changed
- Target patterns also match a file's facade class, so a broad pattern such as `com.example.**` now includes the top-level functions and properties in those packages. In STRICT mode, survivors there can fail a build although the code did not change; narrow the pattern or add the assertions.
- Mutation ids from before this release cannot be compared with ids from it: the nested-target fix below renumbers the points that follow a nested target, and top-level code has ids for the first time.

### Fixed
- Mutation ids restart from zero after a nested mutation target. Entering a target class reset the point counter and did not restore it, so a class with a nested `@MutationTarget` class numbered the points after the nested class from zero again, colliding with the ones before it. The counter and the per-line occurrence table are now restored when the nested target is left. (#33)

## [1.4.0]
### Changed
- The compiler plugin's five internal operator interfaces are replaced by one, `MutationOperator<T>`, parameterized by IR node kind. An operator returns a `Mutation` whose kind (`Replace`, `OverOperands` or `Fused`) decides how the original and its variants are emitted, so that choice is made once per kind instead of by every operator. Boolean variable inversion, previously hand-built in the transformer, is now the `BooleanVariableInversionOperator`.

### Fixed
- Long boolean chains no longer blow up the size of the instrumented code. A mutation point kept the original expression beside a mutated copy of it, and the operands of `a && b` are themselves already instrumented `when` expressions, so every term doubled everything before it: a ten-term chain passed the JVM's 64 KB method limit with `MethodTooLargeException`, and a sixteen-term one exhausted the compiler's heap while copying. `&&` and `||` are now instrumented in a fused form, `when { (left != selectsOr) -> b; else -> selectsOr }`, where a single boolean selects the operator and the mutation flag supplies it. Neither operand is duplicated, so the instrumented size is linear in the length of the chain and no longer depends on whether the source associates to the left (`a && b && c`) or to the right (`a && (b && c)`, or any mix of `&&` and `||`). Short-circuiting, mutation point ids, counts and metadata are unchanged. (#34)
- Long arithmetic chains no longer blow up the size of the instrumented code, the same growth as for boolean chains: an arithmetic variant copied both operands, and the left operand of `a + b + c` is the already instrumented `a + b`, so a twelve-term sum failed with `MethodTooLargeException`. Arithmetic is strictly evaluated, so its operands are now evaluated once into temporaries that the original and the variant both read, and a sixteen-term sum takes 734 bytes of bytecode. Relational, constant boundary, equality, boolean inversion and exception type mutations are emitted the same way and no longer copy their operands either. Mutation point ids, counts and metadata are unchanged. (#34)

### Contributors
Thanks to @rikshot for finding and diagnosing the exponential growth of boolean chains, and for the left-associative regression target (#31).

## [1.3.2]
### Fixed
- Compiler-generated members of data and value classes (`equals`, `hashCode`, `toString`, `copy`, `componentN`) are no longer mutated. They hold no logic of the author's, so their mutants were noise, and instrumenting the generated `equals` of a wide data class failed the build with `MethodTooLargeException`: one mutation switch per property comparison pushes the method past the JVM's 64 KB limit. Traps pinned on such mutations no longer resolve.
- Default property accessors are no longer mutated. The `return field` getter the compiler writes for a plain `val flag: Boolean` collected a boolean-return mutant whose display name pointed at the property's declaration line, so a survivor read as a `return` on a line with no return on it, and no test could kill it. A property with an author-written `get()` body keeps all of its mutations.
- Members generated for `by` delegation are no longer mutated. Their whole body is a forward to the delegate, and the mutant was reported on the class header line.

## [1.3.1]
### Fixed
- Compiler crash on a `do`/`while` loop whose condition reads a value declared in the body (`do { val next = it.next() } while (next != null)`). The loop guard wrapped the body in a new block, which pushed that declaration into an inner scope the condition could not see, and codegen failed with `No mapping for symbol`. The guard is now inserted inside an existing body block for every loop kind, as it already was for lowered `for` loops.

## [1.3.0]
### Added
- **JUnit 4 integration**: the new `mutflow-junit4` artifact provides `@RunWith(MutFlowRunner::class)`, the JUnit 4 counterpart of `@MutFlowTest` (same run loop, same `MUTFLOW_*` environment overrides, same STRICT/LENIENT/DISABLED modes and partial-run detection). An optional `@MutFlowTest(wrapTestMethods = true)` wraps whole test methods so an existing suite needs no `MutFlow.underTest {}` calls, and the run loop (`MutFlowRun`) is reusable from runners with their own threading such as Robolectric. Depends on `mutflow-runtime` and `junit:junit` only; JUnit 6 users do not pick it up. The Gradle plugin does not wire this artifact up yet, so declare `mutflow-junit4` and the vintage engine yourself for now; plugin support is planned. (#22, #26)

### Changed
- Opening a mutflow session while another one is open now fails immediately instead of producing meaningless verdicts. Mutations are activated in the process-global `MutationRegistry`, so two overlapping sessions in one JVM mutate each other's runs. Sequential execution is unaffected, including test tasks that mix JUnit 4 and JUnit 6 mutflow classes; only parallel execution inside a single JVM is.

### Contributors
Thanks to @rikshot for the JUnit 4 integration, a fine piece of engineering. JUnit 4 still carries an enormous number of suites, especially Android and Robolectric.

## [1.2.2] - 2026-09-10
### Fixed
- Boolean inversion no longer mutates calls whose result is discarded (`list.add(x)` as a statement). Inverting an unused value is an equivalent mutant that no test can kill; in a run over 652 mutants these accounted for every "ignored" verdict. The inner expressions of such a call are still mutated (`rows.add(x > 0)` keeps its `>` mutations). (#21)

## [1.2.1] - 2026-09-08
### Fixed
- Compiler crash on range `for` loops inside mutation targets. Kotlin lowers `for (i in 0 until n)` into a while loop whose body block has to start with the loop-variable declarations; `ForLoopsLowering` pattern-matches that shape and rejected the injected timeout check in front of them, failing the build with `Backend Internal error: ... No 'next' statement in for-loop`. For loops with `FOR_LOOP_INNER_WHILE` origin the check is now inserted after those declarations instead of wrapping the body. `while` and `do-while` loops are unchanged. (#19)
- `ClassCastException` on non-local returns from inline lambdas. A `return` inside `x?.let { return it }` sits in a lambda whose return type is `Nothing`, and the `when` generated around the nullable-return mutation was typed by that lambda, so the backend cast the returned value to `Void` and threw `class java.lang.Integer cannot be cast to class java.lang.Void` at runtime, even with no mutation active. The `when` is now typed by the return's target function. (#20)

### Contributors
Thanks to @rikshot for both fixes, each shipped with a regression target in the sample module.


## [1.2.0] - 2026-09-06
### Added
- **Kotlin Multiplatform support** -- mutation testing for native targets, to our knowledge the first mutation testing tool for Kotlin/Native. Apply the same Gradle plugin, write plain kotlin-test tests in `commonTest` with the multiplatform `MutFlow.underTest {}` API, and run `mutflow<Target>Test` (or the `mutflowNativeTest` umbrella). One process per mutation, orchestrated by Gradle with exit-code inversion; production klibs and binaries stay instrumentation-free via a dedicated second test compilation. Initial targets: `linuxX64`, `mingwX64`. Configuration lives in the Gradle DSL (`maxMutationRuns`, `timeoutMs`, `verificationMode`). Timeout detection (both the in-process deadline and the orchestrator's hard process kill) and comment-based suppression are verified end-to-end on native; timed-out mutations fail the build with the affected line, same fail-loudly rule as the JVM. See the "Kotlin Multiplatform Support" README section and DESIGN-MULTIPLATFORM.md.
- `mutflow-annotations`, `mutflow-core` and `mutflow-runtime` are now Kotlin Multiplatform modules (JVM behavior unchanged and regression-verified; JVM actuals are the previous implementations verbatim).
- **The `jvm()` target of a Multiplatform project** now gets mutation testing too, via `mutflowJvmTest`. It uses the ordinary in-process JUnit path, so every mutation run appears in the IDE test tree exactly as in a plain `kotlin("jvm")` project. `commonTest` sources cannot name the JVM-only `@MutFlowTest` (they also compile for Native), so the compiler plugin synthesizes it onto the instrumented test compilation; nothing changes for hand-annotated `kotlin("jvm")` projects. The stock `jvmTest` task keeps running uninstrumented code.

### Known limitations (multiplatform path)
- No traps and no random selection strategies; mutations run in the deterministic most-likely-to-survive order.
- With `maxMutationRuns` set, each target selects its own subset, so the JVM and native targets may test different mutations. Unlimited runs (the default) are unaffected.
- The Gradle wiring is generic over native targets, so it is designed to work on any target where Kotlin/Native tests can run at all, but it is verified only on `linuxX64`. mingwX64 cross-compiles and has not yet been exercised on a Windows host. Apple targets are not published: their klibs cross-compile from Linux without a Mac, but running their tests does need one, and a mutation testing tool for a target whose tests have never been executed is not a promise worth making yet. Simulator targets additionally need `SIMCTL_CHILD_`-prefixed environment variables, which is not implemented.
- Because Kotlin Multiplatform resolves dependencies per target variant, the published target set *is* the supported set: a project declaring a target mutflow does not publish gets a resolution failure rather than a degraded experience. To try an unpublished target, build mutflow yourself with `./gradlew publishToMavenLocal -Pmutflow.extraNativeTargets=macosArm64` and consume it from `mavenLocal()` - no build-file edits needed. See "Trying an unpublished target" in the README.


## [1.1.1] - 2026-08-27
### Fixed
- Baseline discovery no longer loses mutation points when the block under test throws. `MutationRegistry.withSession()` assembled its result only on the normal return path, so an exception escaping `MutFlow.underTest {}` - the natural shape of a test asserting an expected exception - discarded every point that block had discovered; those mutations were never selected, tested or reported. This hit the exception type swap operator added in 1.1.0 hardest, since its mutation point sits on the `throw` and is reachable only on a throwing path, but the defect goes back to the initial release: projects with error-case tests should expect this version to discover mutations that earlier ones silently skipped.
- Exception type swap display names no longer repeat the source type. `IllegalStateException -> IllegalStateException -> IllegalArgumentException` now reads `IllegalStateException -> IllegalArgumentException`. Traps pinned against the old spelling must be updated.

## [1.1.0] - 2026-08-27
### Added
- Exception type swap mutation operator. A `throw` of one exception type is mutated into a sibling type (for example `IllegalArgumentException` -> `IllegalStateException`), catching tests that assert *something* was thrown without asserting *what*. Nine exception types are covered. Pairs are chosen so that neither type is a subtype of the other, otherwise a `catch` of the shared supertype would still match and the mutant would be equivalent. (#16)
- `ThrowMutationOperator`, a fifth operator interface for `IrThrow` nodes, alongside `MutationOperator`, `ReturnMutationOperator`, `FunctionBodyMutationOperator` and `WhenMutationOperator`.

### Changed
- The mutation summary now lists every test that killed a mutation instead of only the first one. `MutationResult.Killed` carries `testNames: Set<String>` in place of `testName: String`, which is a source-incompatible change if you read mutation results programmatically. (#17)

### Contributors
Thanks to @trancee for the exception type swap operator and the multi-killer tracking.

## [1.0.5] - 2026-08-11
### Changed
- Gradle wrapper and JUnit patch version updates. (#15)

## [1.0.4] - 2026-07-05
### Fixed
- Arithmetic mutations on `Double` and `Float` no longer lose precision. The `when` wrapper generated around a mutated expression was hardcoded to `Boolean`, so a `Boolean`-typed `when` around a `Double` expression silently truncated fractional values. The wrapper now carries the original expression's type. (#12)

## [1.0.3] - 2026-07-04
### Fixed
- Equality swap operator no longer mutates null comparisons. Kotlin's null-safety operators (`?:`, `?.`) desugar to a synthesized `x == null` check, which previously produced confusing `== -> !=` mutations on code with no visible equality operator (and, for safe-calls, an always-crashing mutant). Explicit `x == null` / `x != null` are skipped too, since inverting a null check is typically an equivalent mutant with little signal.

## [1.0.0] - 2026-04-01

mutflow's first stable release. The public API (`@MutFlowTest`, `MutFlow.underTest {}`, `@MutationTarget`, Gradle DSL) is now considered stable.

### Added
- Gradle-based mutation targets -- define which classes to mutate via `mutflow { targets = listOf(...) }` in your build script, without annotating production code. Supports exact class names, package wildcards (`*`), recursive wildcards (`**`), and glob patterns. Can be combined freely with `@MutationTarget`. (#2)
- Verification modes -- control how surviving mutations are handled with `@MutFlowTest(verificationMode = ...)`: `STRICT` (default, survivors fail the build), `LENIENT` (survivors reported but don't fail), `DISABLED` (mutation runs skipped entirely). Can be overridden globally via `MUTFLOW_VERIFICATION_MODE` environment variable for phased CI pipelines. (#3)
- Typed `SessionId` for improved internal session identification (#6)
- Troubleshooting section in README (JaCoCo/Kover compatibility)

### Contributors
Thanks to @rusio for the feedback that led to Gradle-based mutation targets and verification modes, and for the typed SessionId contribution.

## [0.9.0] - 2026-03-17
### Fixed
- Mutation runs are now skipped when baseline tests fail - previously, failing tests were incorrectly counted as "mutation killed", making all mutations appear green

## [0.8.0] - 2026-03-03
### Changed
- Boolean inversion operator simplified - always adds `!` instead of two cases (remove/add). The "remove negation" case is implicit: `!(!expr)` = `expr`
- Boolean inversion now matches property accesses in addition to plain function calls
### Added
- Boolean variable/parameter inversion - boolean variables and parameters are now mutated (`varName → !varName`)

## [0.7.0] - 2026-03-02
### Added
- Boolean inversion mutation operator (`!expr` → `expr`, `expr` → `!expr`)
  - Removes `!` from any negated boolean expression
  - Adds `!` to plain boolean function calls (not comparisons or logic operators, which are already covered by other mutations)

## [0.6.0] - 2026-02-27
### Changed
- All mutation points are now tested by default (`maxRuns` defaults to all instead of 5)
- Removed `selection` and `shuffle` parameters from `@MutFlowTest` - simpler API, less configuration needed

## [0.5.0] - 2026-02-13
### Added
- Mutation timeout support to prevent infinite loops caused by condition mutations
  - Configurable per-mutation timeout via `@MutFlowTest(timeout = ...)` and `MutFlow.configure(timeout = ...)`
  - Timed-out mutations fail the test with a hint to deactivate the mutation on that line, preventing silent accumulation of long-running mutations

## [0.4.0] - 2026-02-13
### Added
- Thread-safe mutation session to support concurrent test execution
- Gradle setting to disable mutation injection while keeping test structure intact

## [0.3.0] - 2026-02-12
### Added
- Boolean logic swap mutation operator (`&&` <-> `||`)
- Fine-grained locking for safe parallel execution of mutation tests

## [0.2.0] - 2026-02-10
### Added
- Equality/inequality swap mutation operator (`==` <-> `!=`)

## [0.1.0] - 2026-02-09
### Added
- Initial release
- Relational comparison mutations (`<`, `<=`, `>`, `>=`)
- Constant boundary mutations
- Arithmetic operator mutations (`+` <-> `-`, `*` <-> `/`, `%` <-> `/`)
- Boolean return mutations
- Nullable return mutations (always return `null`)
- Void function body mutations (replace body with empty body)
- JUnit 6 extension with `@MutFlowTest`
- Include/exclude filters for `@MutFlowTest`
- `@MutFlowIgnore` annotation for suppressing mutations on specific lines
- Gradle plugin for easy integration
