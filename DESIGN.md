# mutflow - Design Document

## Overview

mutflow is a Kotlin compiler plugin for lightweight, low-overhead mutation testing. It targets developers and teams who currently do no mutation testing due to the high cost and complexity of traditional tools.

## The Problem

Traditional mutation testing (e.g., Pitest) works by:
1. Generating mutants (modified versions of code)
2. Compiling each mutant separately
3. Running tests against each mutant
4. Reporting which mutants survived

This is thorough but **expensive**: many compilation cycles, long execution times, complex tooling setup. Most teams skip mutation testing entirely.

## The Approach: Mutant Schemata

mutflow uses the "mutant schemata" (or "meta-mutant") technique:

1. **Compile once**: The compiler plugin injects ALL mutation variants into the code at compile time, guarded by conditional switches
2. **Runtime selection**: At test runtime, a control mechanism activates exactly one mutation per run
3. **Multiple runs**: Tests execute multiple times - once as baseline, then with different single mutations
4. **Fail on survivors**: If a mutant survives (tests pass when they shouldn't), the test fails with actionable feedback

### Example Transformation

**Test code:**
```kotlin
@MutFlowTest
class CalculatorTest {
    @Test
    fun testIsPositive() {
        val result = MutFlow.underTest {  // parameterless with JUnit extension
            isPositive(5)
        }
        assertTrue(result)
    }
}
```

**Production code - before:**
```kotlin
@MutationTarget
class Calculator {
    fun isPositive(x: Int): Boolean {
        return x > 0
    }
}
```

**Production code - after compiler plugin:**
```kotlin
@MutationTarget
class Calculator {
    fun isPositive(x: Int): Boolean {
        return run {
            // one check() per mutation point, before anything else runs
            val mutflowVariant0 = MutationRegistry.check(
                pointId = "sample.Calculator_0",
                variantCount = 2,
                sourceLocation = "Calculator.kt:4",
                originalOperator = ">",
                variantOperators = ">=,<",
                occurrenceOnLine = 1
            )
            val mutflowVariant1 = MutationRegistry.check(
                pointId = "sample.Calculator_1",
                variantCount = 2,
                sourceLocation = "Calculator.kt:4",
                originalOperator = "0",
                variantOperators = "1,-1",
                occurrenceOnLine = 1
            )
            when {
                mutflowVariant0 == 0 -> x >= 0  // operator mutation: include equality
                mutflowVariant0 == 1 -> x < 0   // operator mutation: direction flip
                mutflowVariant1 == 0 -> x > 1   // constant mutation: increment
                mutflowVariant1 == 1 -> x > -1  // constant mutation: decrement
                else -> x > 0                   // original
            }
        }
    }
}
```

The plugin works bottom-up, so by the time a node is instrumented its operands already are. Two operators match `x > 0` here, the relational one and the constant boundary one, and both share one `when`. `x` and `0` are cheap to read, so they are simply restated in every branch. An operand like `f()` would be evaluated once into a temporary instead (see the next section). Since only one mutation is active at runtime, there's no complexity - the active mutation's branch executes, all others fall through to the original.

### How a Mutation Is Emitted: Three Shapes

The idea of mutant schemata leaves one choice open: how the original and its variants sit next to each other in the emitted code. At runtime it makes no difference, only one path runs. It does decide how large the compiled method gets.

The obvious way is a `when` with the original in `else` and a standalone copy of the node in every variant branch. That breaks down on chains. In `f1() + f2() + f3()` the left operand of the second `+` is the first `+`, already instrumented. A variant that copies its operand copies the whole switch inside it, so each term doubles the code: a 16-term sum ends up with 98 302 leaf operands instead of 16 and fails with `MethodTooLargeException`, and a 16-term `&&` chain runs the compiler out of heap.

So every mutation has to answer one question: **where do the node's operands live, if the original and the variants all need them?**

```
                Does a variant reuse the node's operands?
                  │                                   │
                  no                                  yes
                  │                                   │
                  ▼                                   ▼
               Replace                 Is every operand always evaluated?
     true, false, null, {}, !flag            │                     │
                                             yes                   no
                                             │                     │
                                             ▼                     ▼
                                       OverOperands              Fused
                                 + - * / %  > >=  == !=         &&  ||
                                   !isValid()  throw
```

- **Replace**: the variant has nothing to do with the operands (a constant, an empty body, a negated variable). Nothing to share means nothing to copy, so the plain switch is fine:
  ```kotlin
  // return isAdult(age)
  return when {
      check(p) == 0 -> true
      check(p) == 1 -> false
      else -> isAdult(age)
  }
  ```
- **OverOperands**: every operand always runs, whichever variant is active. So each one is evaluated once, into a temporary, and the original and every variant are built over reads of it:
  ```kotlin
  // f1() + f2()
  run {
      val v = check(p)
      val o1 = f1()
      val o2 = f2()
      when { v == 0 -> o1 - o2; else -> o1 + o2 }
  }
  ```
- **Fused**: the right operand of `&&` and `||` may never run (`user != null && user.isAdmin`), so it can't be hoisted. Instead one expression is both the original and the mutant, steered by a flag:
  ```kotlin
  // a && b         (for a || b the flag is negated)
  run {
      val active = check(p) == 0
      when { (a != active) -> b; else -> active }   // active = false: a && b, true: a || b
  }
  ```

Each operator answers the question itself by returning one of the three subtypes of the sealed `Mutation` from `MutationOperator<T>.mutation()`. The transformer only knows how to emit the three shapes. Because no shape copies its operands, every mutated node adds one block around children that each appear exactly once, and the emitted code grows linearly with the source. Every operand is still evaluated exactly once and in source order, and `b` in `a && b` is skipped exactly when the active operator would skip it.

### Runtime Discovery Model

Mutation points are discovered **dynamically at runtime**, not statically at class load:

1. **Discovery run**: Code executes normally (no `activeMutation`). Each `MutationRegistry.check()` call registers "I exist with these variants" along with display metadata (source location, operator descriptions), and returns `null` (use original). After execution, the registry returns: *"discovered 5 mutation points with their variant counts"*.

**Note:** Point IDs use the format `ClassName_N` (e.g., `sample.Calculator_0`), but display names show source location and operator (e.g., `(Calculator.kt:7) > → >=`). When the same operator appears multiple times on the same line (e.g., `if (a > b && c > d)`), an occurrence suffix disambiguates: the first stays `> → >=`, the second becomes `> → >= #2`. A future improvement is switching to IR-hash based IDs for stability across refactoring.

2. **Mutation runs**: The caller specifies which mutation to activate via `ActiveMutation(pointId, variantIndex)`. When that point calls `check()`, it returns the active variant index instead of `null`.

**Blocks that throw still count.** A test asserting an expected exception lets it escape `MutFlow.underTest {}`. The session hands its discovered points to the runtime on both the normal and the exceptional path (`withSession(onSessionEnd = ...)`), so points reached before the throw are recorded. Without this, any mutation only reachable on a throwing path stays invisible - exception type swaps in particular, since their mutation point sits on the throw itself.

This dynamic discovery matters because:
- Different `underTest` blocks exercise different code paths
- Only mutations actually reached by the test are counted
- Same class called from different tests may hit different mutation points

## Key Features

### 1. Explicit Test Scoping with `MutFlow.underTest`

Tests explicitly mark the action under test using BDD-style structure:

```kotlin
@MutFlowTest
class CalculatorTest {
    @Test
    fun testIsPositive() {
        // given
        val x = 5

        // when
        val result = MutFlow.underTest {  // parameterless when using @MutFlowTest
            isPositive(x)
        }

        // then
        assertTrue(result)
    }
}
```

The `MutFlow.underTest` block:
- Wraps only the action under test (the "when" in given/when/then)
- Returns the result for assertions outside the block
- Assertions stay outside - they should fail when mutations change behavior
- When using `@MutFlowTest`, the JUnit extension manages session lifecycle internally

#### Why Scope by the Action Under Test

The block is not just a convenience for finding the right session. It defines what a mutation result means, on two levels:

- **Discovery scope**: only code reached inside a block becomes a mutation point.
- **Activation scope**: during a mutation run the mutant is live only while a block runs. Outside a block there is no open registry session, `check()` returns `null`, and the original code runs, even on the mutated line. Setup (`@BeforeEach`, the "given" part of the test method) and assertions never see the mutant.

Activation scope is the stronger of the two. It makes every kill attributable: a test can only kill a mutant because its action under test behaved differently and an assertion noticed. Tools that mutate everything a test executes (Pitest and Stryker with per-test coverage) don't separate setup from action. A mutant in code a test only uses to arrange its preconditions breaks that setup, the test fails, and the mutant counts as killed by a test that was never about it. That is incidental coverage: it inflates the mutation score and makes "killed by" hard to interpret. A related idea is *checked coverage* (Schuler and Zeller, 2011), which only counts code whose effect reaches an assertion. It draws the line differently: checked coverage is a dynamic slice backwards from the assertions, so setup that produces state an assertion depends on still counts, while mutflow cuts by the test's declared structure. Survivors gain the same direction: a surviving mutant always sits in code that some test deliberately exercised, so it points at an assertion gap in that test.

The price is deliberate and has four parts:

- **Tests change.** Each test wraps its action. This is the main adoption cost.
- **Gaps are silent.** Code reached only as setup, or by a test that forgot to wrap its action, produces no points and no warning. Pitest would at least report it, as uncovered, survived or incidentally killed. mutflow does not, because a survivor there would not point at any test's claim.
- **Precondition-only behavior stays unverified.** If no test ever makes it the action, it is never mutated.
- **Deferred work runs unmutated.** Activation follows the block's dynamic extent, not the action's logical extent. Work the action only schedules and that runs after the block returns sees the original code: a coroutine launched in the block and driven by `advanceUntilIdle()` after it (suspend on it inside `coUnderTest {}` instead), a lazy `Sequence` or cold `Flow` returned from the block and collected in the assertion, a callback or executor task. No mutant is active when that work runs, so the test can neither kill one there nor reveal a gap. The action has to be driven to completion inside the block.

No extra machinery is involved: activation scope falls out of the same rule that keeps instrumented code inert without a session (see [Test Build Only](#test-build-only)). The one way to give it up is the JUnit 4 runner's `wrapTestMethods = true`, which wraps whole test methods, rules and `@Before`/`@After` included. That is an adoption escape hatch for suites that cannot be changed, and it trades attributable kills for zero test changes.

### 2. Global Baseline and Run Model

Mutation testing operates at the **test class level** with a global registry:

1. **Run 0 (baseline)**: ALL test cases in the class execute first, discovering mutation points
2. **Run 1+**: ALL test cases execute with the **same mutation** active

```kotlin
// With @MutFlowTest, the JUnit extension orchestrates all runs automatically:
// - Run 0 (baseline): All tests execute, mutation points discovered
// - Run 1+: All tests execute with same mutation active

@MutFlowTest
class CalculatorTest {
    @Test fun testIsPositive() {
        val result = MutFlow.underTest { calculator.isPositive(5) }
        assertTrue(result)
    }

    @Test fun testIsNegative() {
        val result = MutFlow.underTest { calculator.isPositive(-5) }
        assertFalse(result)
    }
}

// If ANY test fails during a mutation run, the mutation is killed
```

**Key principles:**
- **Same mutation for all tests**: A run activates one mutation across the entire test suite
- **Global discovery**: Mutation points from all tests are merged into a single registry
- **Touch counting**: During baseline, we count how many tests touch each mutation point
- **Run limit**: Tests run up to N times (configured), or until all mutations are exhausted

This means:
- We can determine if a mutation **survives the entire test suite**
- Mutations touched by fewer tests are identified as higher risk
- Precise feedback: when a mutant survives, you know exactly which one

### 3. Selection and Shuffle Modes (Internal)

These are internal implementation details used by the mutation selection engine. The `@MutFlowTest` annotation uses `MostLikelyStable` + `PerChange` by default and runs all mutations. These parameters are only exposed through the manual `MutFlow.underTest(run, selection, shuffle)` API.

Mutation selection is controlled by two orthogonal parameters:

```kotlin
enum class Selection {
    PureRandom,       // Uniform random selection
    MostLikelyRandom, // Weighted random favoring least-touched points
    MostLikelyStable  // Deterministic: always pick least-touched point
}

enum class Shuffle {
    PerRun,    // Different seed each CI build/JVM run
    PerChange  // Same seed until discovered points change
}
```

**Selection strategies** (which mutation to pick):

| Selection | Behavior |
|-----------|----------|
| `PureRandom` | Uniform random selection among untested mutations |
| `MostLikelyRandom` | Random but weighted toward mutations touched by fewer tests |
| `MostLikelyStable` | Deterministically pick the mutation touched by fewest tests |

The "touch count" is calculated during baseline (run 0): each time a test executes a mutation point, that point's touch count increments. Mutations touched by fewer tests are considered higher risk and prioritized by `MostLikely*` strategies.

**Shuffle modes** (when to change the seed):

| Shuffle | Behavior |
|---------|----------|
| `PerRun` | New random seed each JVM/CI run - exploratory |
| `PerChange` | Seed based on `hash(discoveredPoints)` - stable until code changes |

**Typical workflow:**
1. During development: use `MostLikelyRandom` + `PerRun` to explore high-risk mutations
2. For merge requests: use `MostLikelyStable` + `PerChange` for reproducible results
3. Over time: cover all mutations across many builds

### 4. Global Mutation Registry

The mutation registry is a **global in-memory state** shared across all tests:

```kotlin
GlobalRegistry {
    // From baseline (run 0): which points exist and their variant counts
    discoveredPoints: Map<PointId, VariantCount>

    // From baseline (run 0): how many tests touched each point
    touchCounts: Map<PointId, Int>

    // Updated each mutation run: which mutations have been tested
    testedMutations: Set<Mutation>  // Mutation = (pointId, variantIndex)
}
```

**Lifecycle:**
1. **Run 0 (all tests)**: Baseline discovery - mutation points merged globally, touch counts accumulated
2. **Run 1+**: For each run:
   - Select a mutation point (using Selection strategy + touch counts)
   - Pick a variant for that point (excluding already-tested variants)
   - Add to `testedMutations`, activate, execute lambda
3. **Exhaustion**: If no untested mutations remain → throw `MutationsExhaustedException`

This ensures:
- No mutation is tested twice within an execution
- Touch counts guide selection toward under-tested mutation points
- Natural termination when all mutations are covered
- Run count (configured in JUnit) is the normal limit; exception is early-exit for small codebases

### 5. Trapping Surviving Mutants

When a mutant survives, the build fails with a display name like:
```
MUTANT SURVIVED: (Calculator.kt:8) > → >=
```

This display name can be copied into the `@MutFlowTest` annotation to **trap** the mutant - ensuring it runs first every time while you fix the test gap:

```kotlin
@MutFlowTest(
    traps = ["(Calculator.kt:8) > → >="]
)
class CalculatorTest {
    @Test
    fun testIsPositive() {
        val result = MutFlow.underTest { calculator.isPositive(5) }
        assertTrue(result)
    }
}
```

Traps are a **temporary debugging aid**:
1. Mutation survives → you get its display name
2. Copy display name into `traps` array to pin it
3. Fix your test until it catches the mutation
4. Remove the trap once fixed

**Trap behavior:**
- Trapped mutations run **first**, before normal selection (regardless of selection strategy)
- Multiple traps run in the order provided
- After all traps are exhausted, normal selection continues
- Invalid traps (e.g., code moved) print a warning with available mutations

**Why display names instead of internal IDs?** The display name format `(FileName.kt:line) original → variant` (or `… variant #N` when disambiguating) is:
- Human-readable and self-documenting in test code
- Directly copy-pasteable from survivor output
- Stable enough for temporary debugging (users typically change tests, not impl)
- Easy to update if code moves (the warning shows available mutations)
- Unambiguous even when the same operator appears multiple times on one line

### 6. Scoped Mutations via Annotations and Gradle Config

The compiler plugin injects mutations into classes that are either annotated with `@MutationTarget` or matched by target patterns configured in the Gradle plugin:

```kotlin
// Option 1: Annotation on production code
@MutationTarget
class Calculator {
    // mutations injected here
}

// Option 2: Gradle config (no annotation needed on production code)
// build.gradle.kts
mutflow {
    targets = listOf(
        "com.example.Calculator",       // exact class
        "com.example.service.*",        // all classes in a package
        "com.example.service.**",       // package + all subpackages
        "com.example.*Service"          // glob pattern
    )
}
```

Both mechanisms can be combined freely - a class is mutated if it matches either `@MutationTarget` or a Gradle target pattern. If both match the same class, it is simply mutated once (no duplication).

**Why two mechanisms?**
- `@MutationTarget` is convenient for small projects and makes mutation scope visible in the code
- Gradle config addresses a common concern: annotating production code with test-related annotations from an external library feels invasive (see [GitHub issue #2](https://github.com/anschnapp/mutflow/issues/2)). The Gradle config keeps all mutation testing configuration in the test/build layer

**Pattern matching:** Target patterns support glob-style matching:
- `.` matches literal dots in package/class names
- `*` matches a single name segment (does not cross dots)
- `**` matches any number of segments (crosses dots)

Patterns are compiled to regexes once at plugin initialization and matched against each class's fully qualified name during IR transformation.

This limits bytecode bloat and keeps mutations relevant.

Additionally, you can suppress mutations on specific functions using `@SuppressMutations`:

```kotlin
@MutationTarget
class Calculator {
    fun isPositive(x: Int) = x > 0  // mutations injected

    @SuppressMutations
    fun debugLog(x: Int): Boolean {
        // no mutations here - logging code doesn't need mutation testing
        return x > 100
    }
}
```

The `@SuppressMutations` annotation can be applied to:
- **Classes**: Skip all mutations in the entire class
- **Functions**: Skip mutations in specific functions only

#### Line-Level Suppression via Comments

For finer granularity, individual lines can be suppressed using comments - similar to SonarQube's `// NOSONAR`. Two keywords are supported with the same technical effect but different semantic intent:

- `mutflow:ignore` - the code is not worth testing (logging, debug utilities, heuristics)
- `mutflow:falsePositive` - the mutation is an equivalent mutant or not meaningful to test

Free-form text after the keyword serves as documentation for reviewers.

**Inline comment** - suppresses mutations on the same line:
```kotlin
val threshold = x > 100 // mutflow:ignore this is just a heuristic threshold
```

**Standalone comment** - suppresses mutations on the next line:
```kotlin
// mutflow:falsePositive equivalent mutant, >= and > both valid here
if (retryCount > MAX_RETRIES) { ... }
```

**How it works:**
1. The IR transformer reads the source file when entering a `@MutationTarget` class
2. Lines containing `mutflow:ignore` or `mutflow:falsePositive` after `//` are parsed
3. A set of suppressed line numbers is built (inline = same line, standalone = next line)
4. Mutation operators skip IR nodes whose source line falls in the suppressed set
5. Source file reads are cached per file path (no re-reading for multiple classes in the same file)

**Zero production overhead:** Comments are stripped by the Kotlin compiler - nothing appears in production bytecode. The suppression logic runs entirely during compilation.

**Defensive behavior:** If the source file cannot be read (e.g., generated sources, unusual build setups), a warning is printed and compilation continues without comment-based suppression:
```
[mutflow] WARNING: Could not read source file Calculator.kt - comment-based suppression (mutflow:ignore / mutflow:falsePositive) unavailable for this file
```

**Why not a function call or annotation?** A function call like `ignoreMutationsForNextLine()` would leave a no-op call in production bytecode (the compiler plugin only runs during test compilation in the dual-build setup). Annotations cannot target individual expressions/lines in Kotlin. Comments are zero-cost and familiar from tools like SonarQube and PMD.

#### Build-Configuration Suppression

Comments require editing the source. For code that cannot or should not carry markers (shared `commonMain` code, generated sources, triage decisions kept with the build), the Gradle DSL accepts `ignore` and `falsePositive` entries:

```kotlin
mutflow {
    ignore.add("(Logger.kt:42) > → >=")              // one variant, as reported by mutflow
    falsePositive.add("(Calculator.kt:94) 0 → 1 #2") // the second `0` on that line
}
```

**How it works:**
1. The Gradle plugin passes the entries to the compiler plugin of mutating compilations only
2. `SuppressionEntries` keeps the entries as a set of display names (with an optional ` #n` occurrence suffix)
3. In `collectPoints`, the occurrence on the line is counted first, then `withoutExcludedVariants` removes every variant whose display name is an entry and drops the point once no variant remains. Counting first keeps the names of the remaining mutations stable
4. Display names are built with the same format as the runtime's `getDisplayName`; a sample test fails when the two drift apart
5. After the transform, entries that are not display names, and entries that matched nothing in a file of the current compilation, are reported as `w: [mutflow]` compiler warnings; entries for files outside the compilation are skipped so a shared list works across KMP targets

**Why no line entries:** an entry naming a whole line (`File.kt:42`) was considered and rejected. Both forms go stale when code above them moves, but differently: a stale mutation name almost always stops matching and is warned about, while a stale line entry can silently hide the unrelated mutations that now sit on that line. Whole-line exclusion stays available through the `// mutflow:ignore` comment, which moves with the code.

Matching uses the file name only, like the reported source locations.

### 7. Target Filtering for Integration Tests

In integration tests, `MutFlow.underTest {}` blocks often exercise multiple `@MutationTarget` classes, but you may only care about mutations in the class you're actually testing. Target filtering lets you scope which classes produce active mutations:

```kotlin
// Only test mutations from Calculator (ignore Logger, AuditService, etc.)
@MutFlowTest(includeTargets = [Calculator::class])
class CalculatorIntegrationTest { ... }

// Test mutations from everything except infrastructure classes
@MutFlowTest(excludeTargets = [AuditLogger::class, MetricsService::class])
class PaymentServiceTest { ... }
```

**How it works:**
- `includeTargets`: Only mutations from these `@MutationTarget` classes are selected. Empty (default) = all classes included.
- `excludeTargets`: Mutations from these classes are skipped. Empty (default) = no classes excluded.
- Both can be combined: include narrows the set first, then exclude removes from it.

**Key design decisions:**
- **Discovery is unfiltered**: All mutation points are still discovered during baseline (touch counts remain accurate for selection weighting)
- **Filtering applies at selection time**: Only when picking which mutation to activate next
- **Summary reflects the filter**: Total/untested counts only show filtered mutations, so "all mutations tested" means "all mutations you care about"
- **Exhaustion respects the filter**: The session exhausts when all *filtered* mutations are tested, not all discovered mutations

**Why class-level filtering?** Point IDs encode the fully qualified class name (e.g., `com.example.Calculator_0`), so class-based matching is natural. The annotation uses `KClass<*>` references, which are type-safe and refactoring-friendly.

### 8. Partial Run Detection

When running a single test method from an IDE (e.g., IntelliJ's "Run Test" on one method), mutation testing is automatically skipped. This prevents false positives - mutations that would be killed by *other* tests in the class would incorrectly appear as survivors.

**How it works:**
1. At session creation, the extension counts `@Test` methods in the class
2. During baseline, each executed test is tracked
3. After baseline, if `executedTests < expectedTests`, mutation runs are skipped

**Example output when running a single test:**
```
[mutflow] Starting baseline run (discovery)
[mutflow] Discovered mutation point: (Calculator.kt:7) > with 2 variants
[mutflow] Partial test run detected (1/3 tests) - skipping mutation testing
```

The baseline still runs normally (tests execute, mutations are discovered), but no mutation runs occur. This ensures you get your test results quickly without misleading mutation feedback.

**Rationale:** Mutation testing evaluates the *entire test suite's* ability to catch mutations. Running it with a subset produces meaningless results - better to skip and provide a clear message.

### 9. Timeout Detection for Infinite Loops

Certain mutations can cause infinite loops - most commonly when flipping a relational operator in a loop condition (e.g., `<` → `>` in `while (i < n)`). Without protection, these mutations would hang the test run indefinitely.

mutflow detects this at the compiler level by injecting `MutationRegistry.checkTimeout()` at the top of every loop body in `@MutationTarget` classes:

```kotlin
// Before compiler plugin
while (i < n) {
    process(i)
    i++
}

// After compiler plugin (in addition to mutation point injection)
while (i < n) {
    MutationRegistry.checkTimeout()  // injected
    process(i)
    i++
}
```

**How it works:**
1. When a mutation run starts, `MutationRegistry.withSession()` computes a deadline: `System.nanoTime() + timeoutMs * 1_000_000`
2. Each loop iteration calls `checkTimeout()`, which compares current time against the deadline
3. If exceeded, throws `MutationTimedOutException` - the test **fails** with a message suggesting `// mutflow:ignore`
4. The timed-out mutation is recorded as `MutationResult.TimedOut` and shown in the summary

**Performance characteristics of `checkTimeout()`:**
- **No active session** (production code): immediate `null` check return - effectively zero cost
- **Baseline run** (no active mutation): `deadlineNanos == 0` check - fast return
- **Mutation run**: one `System.nanoTime()` call per loop iteration (~20-30ns on modern JVMs)

**Why compiler-injected checks instead of thread-based timeout?**
A `Future.get(timeout)` approach can detect timeouts but cannot stop tight CPU-bound infinite loops - `Thread.interrupt()` only works if the loop checks interruption (most don't). The compiler-injected approach cleanly breaks even tight loops like `while(true) { counter++ }` from within.

**Loop coverage:**
All loop types in Kotlin compile to `IrWhileLoop` or `IrDoWhileLoop` in IR:

| Kotlin source | IR node | Covered? |
|---|---|---|
| `while (...)` | `IrWhileLoop` | Yes |
| `do { ... } while (...)` | `IrDoWhileLoop` | Yes |
| `for (i in ...)` | `IrWhileLoop` (desugared) | Yes |
| `forEach { }`, `map { }`, etc. | `IrCall` (stdlib function) | No - but loop control is in stdlib, not user code |

Higher-order function "loops" like `forEach` can't cause infinite loops from mutations because the loop control (`hasNext()`, counter) lives in the stdlib, not in the mutated code.

**Where the check goes:** when the loop body is already a block, the check is inserted into that block rather than wrapping the body in a new one. Wrapping would add a scope, and a `do-while` condition may read a value declared in the body (`do { val next = it.next() } while (next != null)`); inside a new block that declaration is out of the condition's reach and JVM codegen fails with "No mapping for symbol". For `while` and `do-while` the check becomes the first statement of the body. A `for` loop reaches the transformer as an `IrWhileLoop` with origin `FOR_LOOP_INNER_WHILE`, and its body has to start with the loop-variable declarations (`val i = iterator.next()`): `ForLoopsLowering` pattern-matches that shape later and fails with "No 'next' statement in for-loop" if anything precedes them, so there the check goes after the leading `IrVariable` statements. Only a body that is a single expression, not a block, is wrapped in a new block.

**Configuration:**
```kotlin
@MutFlowTest(timeoutMs = 60_000)  // default: 60 seconds, 0 to disable
class CalculatorTest { ... }
```

**Design rationale - fail loudly, not silently:**
When a timeout occurs, the test **fails** rather than silently marking the mutation as killed. This ensures the developer notices and takes action (adds `// mutflow:ignore` on the affected line). Silent handling would mask slow mutation runs that accumulate over time.

#### Per-Test Wall-Clock Budget (Hangs Outside Loops)

The loop guard only sees loops inside mutated code. A mutation can also make the code under test wait forever without looping: a flow that never emits, a latch that is never released, a future that never completes. The test thread parks somewhere no `checkTimeout()` runs, and the build hangs. To cover that, every test gets a wall-clock budget during mutation runs, derived from its own baseline duration:

```
budget = baseline duration × factor + slackMs      (defaults: 3 × baseline + 1 s)
```

The budget lives in the runtime, in `MutFlowSession.runTest(testId) { ... }`, so every framework integration shares it. The JUnit 6 extension calls it from an `InvocationInterceptor` around each test method, and the JUnit 4 runner from `methodInvoker`. In both, `@BeforeEach`/`@AfterEach` (JUnit 4: rules and `@Before`/`@After`) stay outside the budget.

**How it works:**
1. **Baseline run**: `runTest` only measures. The duration is stored under the test's ID (JUnit 6: method name plus display name, since the unique ID changes per class-template invocation; JUnit 4: the description's display name). The baseline itself has no budget: it is the reference, and a slow test there is not caused by a mutation.
2. **Mutation run**: a watchdog (one daemon thread per JVM) is scheduled for the test's limit. A test the baseline never ran has no budget, as there is nothing to scale.
3. **On expiry** the watchdog first trips the loop guard (`MutationRegistry.tripLoopGuard()`) and then interrupts the test thread. The interrupt is repeated every 100 ms, because interrupted code may swallow it and keep waiting.
4. **When the test returns**, `runTest` cancels the watchdog, resets the loop guard, clears any interrupt status it caused (so nothing leaks into the next test) and throws `MutationTimedOutException`, with whatever the test threw as `cause`. From there it is handled exactly like a loop timeout.
5. **Grace period, then abandon**: if the test still has not returned `graceMs` after the first interrupt, the test JVM exits with a diagnostic naming the test and the mutation. The diagnostic also goes straight to the process's stderr, not only through `System.out`, because a Gradle test worker forwards `System.out` asynchronously and the exit can drop the last line. In `ACCUMULATE` mode the session first writes, best effort, `<testClassName>.abort.json` to the results directory (`MUTFLOW_RESULTS_DIR`, else `build/mutflow/results`; format `MutflowFiles.buildAbortJson`: `testClass`, `testId`, `mutation` or null, `limitMs`, `graceMs`, `message`). The class exits before writing its results file, so this is the only trace of it there. Tools read the fields instead of parsing the diagnostic's wording; the exit fails the test task, so Gradle skips `mutflowAccumulateReport`, also with `--continue` or `ignoreFailures`. Run separately on that directory, the report leaves the file out of the merge and fails listing every abort, regardless of `failOnSurvivors`. A thread that ignores interruption cannot be stopped, and it holds the `MutationRegistry` lock that every later run needs, so the only alternative is a build that hangs until CI kills it.

**Why the budget also trips the loop guard:** a tight loop never looks at the interrupt. Without the trip, a mutation that loops forever would run past its budget, ignore every interrupt and end in the abandon path, so the JVM would exit instead of the mutation being reported as timed out. The trip is a flag that `checkTimeout()` reads in addition to the deadline, not a deadline moved to "now": with the JUnit 4 runner's `wrapTestMethods`, the `underTest` session opens around the rules and `@Before`, before the budget starts, so a deadline fixed at that point would not see it. The flag is process-global like the session slot. That is safe because only one session can be open at a time (see [Thread Safety](#thread-safety-and-parallel-test-execution)). Test methods of one class running concurrently would still share it, as well as the time spent waiting for the registry lock.

**Two layers, two jobs:** `timeoutMs` and the budget overlap but are not redundant:

| | Loop guard deadline (`timeoutMs`) | Test budget |
|---|---|---|
| Catches | Infinite loops in mutated code | Waits outside mutated loops, plus loops (via the trip) |
| Measured over | One `underTest` block | One test method |
| Limit | Fixed (default 60 s) | Relative to the test's baseline duration |
| Stops by | Throwing from the loop | Interrupt, then loop-guard trip, then abandoning the JVM |
| Applies when | Always in mutation runs | Only where an integration calls `runTest` and the baseline measured the test |

The deadline remains the safety net wherever the budget does not apply: the budget is disabled (`factor = 0`), a test has no baseline measurement, a `@TestFactory` dynamic test is not wrapped by the interceptor, or the code runs on Kotlin/Native (see below).

**Fail loudly applies here too:** a test over its budget fails the build in every verification mode, like a loop timeout. Counting it as killed instead was considered and rejected. A mutant close to its limit would then be killed in one build and evaluated normally in the next, depending only on timing: a verdict that silently flips. Failing loudly surfaces the case with the mutation's name, and the developer decides (`// mutflow:ignore`, or a roomier budget). The price is that the budget must not be tight enough for ordinary timing noise (GC pauses, a loaded CI machine) to cross it, which is what `slackMs` is for.

**Kotlin/Native:** the interrupt is an inert `expect`/`actual`. The test process is single-threaded and hosts one mutation run, so a hung run is a hung process, which the Gradle orchestrator's hard process timeout already kills (see [DESIGN-MULTIPLATFORM.md](DESIGN-MULTIPLATFORM.md#timeout-path-verification-post-phase-3)).

**Configuration:**
```kotlin
@MutFlowTest(
    testBudgetFactor = 3,       // default; 0 disables the budget
    testBudgetSlackMs = 1_000,  // default; fixed allowance on top of the scaled baseline
    testBudgetGraceMs = 10_000  // default; 0 never abandons
)
class CalculatorTest { ... }
```

`MUTFLOW_TEST_BUDGET_FACTOR`, `MUTFLOW_TEST_BUDGET_SLACK_MS` and `MUTFLOW_TEST_BUDGET_GRACE_MS` override the annotation values. They are resolved in the runtime (`TestBudget.fromEnvironment`), which is how the `mutflow { }` DSL reaches the `jvm()` target of a KMP project, whose `@MutFlowTest` is synthesized with default values.

### 10. Verification Mode

Controls how surviving mutations are handled. Four modes are available:

```kotlin
enum class VerificationMode {
    STRICT,     // survivors cause test failure (default)
    LENIENT,    // survivors are reported but don't fail
    DISABLED,   // mutation runs are skipped entirely
    ACCUMULATE  // per-class results are written; the verdict is merged across classes in Gradle
}
```

**Per-annotation configuration:**
```kotlin
@MutFlowTest(verificationMode = VerificationMode.LENIENT)
class CalculatorTest { ... }
```

**Environment variable override:**

The `MUTFLOW_VERIFICATION_MODE` environment variable takes precedence over the annotation value. This enables phased CI pipelines without changing code:

```bash
MUTFLOW_VERIFICATION_MODE=DISABLED ./gradlew test   # fast: regular tests only
MUTFLOW_VERIFICATION_MODE=LENIENT ./gradlew test     # report mutations, don't fail
./gradlew test                                        # full strict mutation testing
```

**Resolution order:**
1. Check `MUTFLOW_VERIFICATION_MODE` environment variable
2. If set and valid (`STRICT`, `LENIENT`, `DISABLED`, `ACCUMULATE`, case-insensitive): use it
3. If set but invalid: print warning, fall back to annotation value
4. If not set: use annotation value (default: `STRICT`)

**How each mode affects the test lifecycle:**

| Phase | STRICT | LENIENT | DISABLED | ACCUMULATE |
|-------|--------|---------|----------|------------|
| Baseline (Run 0) | Runs normally | Runs normally | Runs normally | Runs normally |
| Mutation runs | All mutations tested | All mutations tested | Skipped entirely | All mutations tested |
| Surviving mutation | `MutantSurvivedException` thrown — test fails | Printed as warning, test passes | N/A | Fails nothing in the class; written to `build/mutflow/results/<TestClass>.json` and judged by `mutflowAccumulateReport` |
| Summary | Full report | Full report | No mutation data | Full report per class, merged report from Gradle |

`ACCUMULATE` exists because a per-class verdict is wrong when several test classes exercise the same production code: a mutant surviving one class may be killed by another. The merged verdict counts a mutant as killed if any class that reached it killed it. Timeouts still fail the class immediately, as in every mode. See the README section "Accumulate Mode" for the Gradle wiring.

**Design rationale:**

The default is `STRICT` because mutflow's value proposition is catching test gaps — silently ignoring survivors would undermine that. However, real-world adoption is incremental: teams adding mutflow to an existing codebase need a way to see mutation results without blocking their build. `LENIENT` serves this purpose. `DISABLED` provides a zero-overhead escape hatch for performance-sensitive workflows (equivalent to `mutflow.enabled=false` at the Gradle level but controllable per-run without rebuilding).

The environment variable override is intentional: it allows the same test code to behave differently in different pipeline stages. A team can run `DISABLED` in their fast-feedback loop, `LENIENT` in nightly builds, and `STRICT` in release pipelines — all without touching the test annotations.

## Architecture

### Module Responsibilities

```
┌─────────────────────────────────────────────────────────────────┐
│                         Test Execution                          │
├─────────────────────────────────────────────────────────────────┤
│  mutflow-junit6           │  @MutFlowTest meta-annotation       │
│                           │  @ClassTemplate + @ExtendWith       │
│                           │  MutFlowExtension: thin adapter     │
│                           │    that calls MutFlow session mgmt  │
│                           │  Depends on: mutflow-runtime        │
├─────────────────────────────────────────────────────────────────┤
│  mutflow-runtime          │  MutFlowSession: per-class state    │
│                           │  MutFlow: session management +      │
│                           │    underTest() API (parameterless   │
│                           │    and explicit versions)           │
│                           │  Selection: PureRandom, MostLikely* │
│                           │  Shuffle: PerRun, PerChange         │
│                           │  Depends on: mutflow-core           │
├─────────────────────────────────────────────────────────────────┤
│  mutflow-compiler-plugin  │  Transforms @MutationTarget classes │
│                           │  and Gradle-configured target classes│
│                           │  Injects MutationRegistry.check()   │
│                           │  MutationOperator<T> per node kind: │
│                           │    IrCall, IrReturn, IrWhen,        │
│                           │    IrThrow, IrGetValue, functions   │
│                           │  Mutation kinds (how it's emitted): │
│                           │    Replace, OverOperands, Fused     │
│                           │  RelationalComparisonOperator:      │
│                           │    handles >, <, >=, <= operators   │
│                           │  ConstantBoundaryOperator:          │
│                           │    mutates constants by +1/-1       │
│                           │  ArithmeticOperator:                │
│                           │    handles +, -, *, /, % operators  │
│                           │  EqualitySwapOperator:              │
│                           │    handles == ↔ != swaps            │
│                           │  BooleanInversionOperator:          │
│                           │    adds ! to boolean calls/props    │
│                           │  BooleanLogicOperator:              │
│                           │    handles && ↔ || swaps            │
│                           │  BooleanReturnOperator:             │
│                           │    replaces bool returns with T/F   │
│                           │  NullableReturnOperator:            │
│                           │    replaces nullable returns w/ null│
│                           │  VoidFunctionBodyOperator:          │
│                           │    removes Unit function bodies     │
│                           │  ExceptionTypeSwapOperator:         │
│                           │    swaps sibling exception types    │
│                           │  Depends on: mutflow-core           │
├─────────────────────────────────────────────────────────────────┤
│  mutflow-core             │  @MutationTarget annotation         │
│                           │  @SuppressMutations annotation      │
│                           │  MutationRegistry (per-underTest    │
│                           │    session for discovery/activation)│
│                           │  Shared types between all modules   │
│                           │  Depends on: nothing                │
└─────────────────────────────────────────────────────────────────┘
```

The `mutflow-core` module contains the bridge between compiler-generated code and test
runtime. Both sides depend on it, but not on each other, keeping coupling minimal.

### Session-Based Architecture

State is scoped to sessions rather than being globally mutable:

```kotlin
// JUnit extension creates session at class start
val sessionId = MutFlow.createSession(selection, shuffle, maxRuns)

// Each class template invocation:
val mutation = MutFlow.selectMutationForRun(sessionId, run)  // null for baseline
MutFlow.startRun(sessionId, run, mutation)
// ... all tests execute ...
MutFlow.endRun(sessionId)

// JUnit extension closes session when class finishes
MutFlow.closeSession(sessionId)
```

Benefits:
- **Clean lifecycle**: create → runs → close
- **State isolation**: Each test class has its own session
- **No leaked state**: Explicit cleanup
- **Thread-safe routing**: `startRun` registers the calling thread to the session; parameterless `underTest {}` resolves the session by thread ID
- **Synchronized mutation execution**: `MutationRegistry.withSession()` ensures only one `underTest {}` block executes at a time

### Test Framework Adapters

The JUnit extension (`mutflow-junit6`) is intentionally a thin adapter:
- Uses JUnit 6's `@ClassTemplate` mechanism to run the class multiple times
- `MutFlowExtension` implements `ClassTemplateInvocationContextProvider`
- All orchestration logic lives in `mutflow-runtime` (session management, mutation selection)
- Extension only handles: session creation/cleanup, run start/end calls, display names

This keeps framework-specific code minimal (~100 lines) and enables easy porting to other frameworks.

### Data Flow

```
1. Compile time:
   ┌──────────────────┐      ┌───────────────────────────────────────────────────┐
   │ x > 0            │ ───► │ when(registry.check(pointId, 2, "Calc.kt:7", ">", │
   └──────────────────┘      │                     ">=,<", occurrenceOnLine=1))  │
                             └───────────────────────────────────────────────────┘

2. Baseline (run=0) - ALL tests run first:

   Test A: underTest(run=0, selection, shuffle) { calculator.isPositive(5) }
        │
        ▼
   registry.check("sample.Calculator_0", 2) → registers point, touchCount++, returns null
   registry.check("sample.Calculator_1", 2) → registers point, touchCount++, returns null
        │
        ▼
   Returns: block result (T)

   Test B: underTest(run=0, selection, shuffle) { calculator.validate(-1) }
        │
        ▼
   registry.check("sample.Calculator_0", 2) → already known, touchCount++, returns null
   registry.check("sample.Validator_0", 2) → registers point, touchCount++, returns null
        │
        ▼
   Returns: block result (T)

   After all run=0 complete:
   GlobalRegistry {
       discoveredPoints: {sample.Calculator_0: 2, sample.Calculator_1: 2, sample.Validator_0: 2}
       touchCounts: {sample.Calculator_0: 2, sample.Calculator_1: 1, sample.Validator_0: 1}
       testedMutations: {}
   }

3. Mutation runs (run=1, 2, ...) - ALL tests run with SAME mutation:

   First underTest(run=1, selection=MostLikelyRandom, shuffle=PerChange):
        │
        ▼
   Select point: sample.Calculator_1 (lowest touch count, weighted random)
   Select variant: 0 (from range 0..1)
   Add (sample.Calculator_1, 0) to testedMutations
   Activate mutation (sample.Calculator_1, 0)
        │
        ▼
   All tests execute with (sample.Calculator_1, 0) active:
   registry.check("sample.Calculator_0", ...) → not active, returns null
   registry.check("sample.Calculator_1", ...) → active! returns 0
   registry.check("sample.Validator_0", ...) → not active, returns null
        │
        ▼
   If ANY test fails → mutation killed
   If ALL tests pass → mutation survived, report it

4. Exhaustion:
   underTest(run=N, ...) where all mutations tested
        │
        ▼
   No untested mutations remain
        │
        ▼
   Throws MutationsExhaustedException → JUnit stops iteration
```

## Technical Decisions

### Disabling Mutation Testing

The Gradle plugin exposes a `mutflow` extension with an `enabled` property (default: `true`). When set to `false`:

1. **No `mutatedMain` source set** is created - no extra compilation step
2. **No compiler plugin** is registered (`isApplicable` returns `false`)
3. **Only `mutflow-annotations` and `mutflow-junit6`** are added as dependencies, so `@MutationTarget` and `@MutFlowTest` still compile
4. **Tests run normally** but discover 0 mutations (no `MutationRegistry.check()` calls exist in the code)

The property supports three configuration methods with the following precedence:
- **DSL** (`mutflow { enabled = false }`) - highest, set explicitly in build script
- **Gradle property** (`-Pmutflow.enabled=false` or `gradle.properties`) - used as convention (default) if DSL value is not set

This is useful for:
- CI pipelines where mutation testing only runs on specific builds (e.g., nightly, not on every push)
- Local development when fast iteration is needed
- Temporarily disabling without removing the plugin from the build

### Kotlin K2 Only
- K1 is deprecated; K2 is the future
- Maintaining both is too much overhead for an experimental project
- By the time mutflow matures, K2 will be standard

### Test Build Only
The compiler plugin is applied ONLY to the separate mutated compilation the tests run against, never to production:
- Gradle plugin applies it to the `mutatedMain` compilation only (plus annotate mode on the KMP `jvm()` target's `mutatedTest`); the regular `main` compilation and everything built from it stay untouched
- There is no runtime guard: `MutationRegistry` cannot tell a test from production, and with no open session `check()` simply returns `null`. Keeping instrumented classes out of production artifacts is entirely the build's job
- For a hard guarantee, the shipped CLI check `scripts/mutflow-verify-jar.sh` can run as a step in the CI/release pipeline, for example right before `docker build` or publishing: `scripts/mutflow-verify-jar.sh build/libs/*.jar || exit 1`. It fails when a jar (nested Spring Boot / fat-jar archives included) contains classes referencing `MutationRegistry` or bundles the mutflow core/runtime. See the README section "Verifying Production Artifacts"

### Thread Safety and Parallel Test Execution

`MutationRegistry` is a singleton with a single `currentSession` slot - only one mutation session can be active at a time. This is a fundamental constraint of the mutant schemata approach: compiler-injected `MutationRegistry.check()` calls have no session context, so they read from a global.

**Why not ThreadLocal?** Using `ThreadLocal` for the session would break coroutines (suspend functions can resume on different dispatcher threads) and reactive frameworks (operators run on scheduler threads). We intentionally avoid `ThreadLocal` to keep these doors open for future support.

**Current approach: one registry lock around `withSession` and `coWithSession`**

`MutationRegistry.withSession()` wraps the entire session lifecycle in the registry lock:

```kotlin
acquireRegistryLock()
currentSession = Session(activeMutation)
try {
    val result = block()  // production code executes, check() calls read currentSession
    return result to buildSessionResult()
} finally {
    currentSession = null
    releaseRegistryLock()
}
```

`MutationRegistry.coWithSession()` is the same with a `suspend` block, behind `MutFlow.coUnderTest {}`. It takes the same lock, so blocking and suspending sessions exclude each other. On the JVM the lock is a one-permit `Semaphore` rather than a monitor: a suspending block keeps the lock across suspension points and may resume, and release it, on another thread, which `synchronized` and `ReentrantLock` forbid. A nested session on the thread that holds the lock still fails with "Session already active" instead of waiting for itself, as it did under `synchronized`. Waiting for the lock blocks the calling thread in both variants; no kotlinx-coroutines dependency is needed. On native the lock is a no-op (one process, one session).

**Abandoned suspending sessions.** A `coWithSession` block can suspend and never resume: a mutant that keeps a reply from ever arriving leaves the coroutine waiting on it, with no parked thread to interrupt. The test budget ends the test and `runTest` returns, but the block's `finally` never runs, so its session would stay open and keep the lock, and every later `underTest {}` of the class would fail with "Session already active" and be counted as a kill. `MutFlow.endRun()` therefore calls `MutationRegistry.closeAbandonedSession()`: once every test of a run has returned, a registry session that is still open can only be such a leak (a second mutflow class cannot be open in the same JVM, see below), so it is closed, its lock released and a warning printed. It is not done when a test returns, because with the JUnit 4 runner's `wrapTestMethods` a valid session is still open around the test. The `currentSession` slot is an atomic reference, and a session closes only by compare-and-set from itself to empty: if the abandoned coroutine resumes later, its own close finds the slot empty or holding a later session and does nothing, so it neither ends that session nor releases a second permit. A coroutine that is still running rather than suspended, for example on `Dispatchers.Default`, keeps executing after its session is closed, and its `check()` calls read whichever session is open by then; per-coroutine activation would need a session context that the injected `check()` calls do not have.

The lock keeps two `underTest {}` blocks from overlapping, but it cannot keep two test classes under mutation apart: the session slot is process-global, so a second class's runs would be steered by the first class's active mutation and its verdicts would be meaningless. `MutFlow.createSession()` therefore refuses to open a session while another one is open, and fails with a message pointing at parallel test execution. A test task that runs mutflow classes must run them one class at a time in each JVM (Gradle's `maxParallelForks` is fine, since every fork is its own JVM).

**Session routing via thread-to-session map**

Each test class has its own `MutFlowSession`, but the parameterless `MutFlow.underTest {}` API needs to find the right session without a session ID parameter. Since JUnit runs `startRun`, test methods, and `endRun` on the same thread:

- `MutFlow.startRun(sessionId)` registers `Thread.currentThread().id → sessionId`
- `MutFlow.underTest {}` looks up the session by current thread ID
- `MutFlow.endRun(sessionId)` deregisters the thread

This is not a `ThreadLocal` - it's an explicit `ConcurrentHashMap<Long, String>` used only for test-thread routing. The coroutine concern doesn't apply here because `underTest()` and `coUnderTest()` look the session up on entry, on the test thread, before the session opens and production code (potentially switching threads) executes.

**Summary of parallel behavior:**
- Mutation test classes: one at a time per JVM; opening a second session while one is open fails fast instead of producing wrong verdicts
- Separate JVMs (`maxParallelForks`): fully independent, each has its own registry
- Other test classes running alongside in the same JVM: fine as long as they do not call mutated code. A `check()` call reads the global session from any thread, so mutated code reached by a parallel test while an `underTest {}` block is open sees the active mutation
- Coroutines/reactive inside `underTest {}` or `coUnderTest {}`: works correctly (lock is held for the entire block, across suspension and thread switches); a `coUnderTest {}` block a mutant leaves suspended forever is closed at the end of its run

## Tradeoffs and Limitations

### Scope: Coverage vs Assertion Quality

mutflow closes the gap between code coverage and assertion quality - it doesn't replace coverage tools.

- **Coverage tools** answer: "Was this code executed?"
- **mutflow** answers: "Do your assertions catch behavioral changes?"

Code only reached outside `MutFlow.underTest { }` blocks produces no mutations. This is a deliberate choice, not a side effect (see [Why Scope by the Action Under Test](#why-scope-by-the-action-under-test)): setup code is excluded so that kills are attributable. The cost is that the excluded code is invisible, whether it was setup or an action someone forgot to wrap. Use coverage tools to ensure code is exercised; use mutflow to ensure your assertions are meaningful.

### Advantages
- **Low overhead**: Compile once, not once per mutant
- **Low friction**: No separate tool, runs in normal tests
- **Reproducible**: Seed-based determinism, trapped mutations for debugging
- **Pragmatic**: "Some mutation testing > none" philosophy

### Limitations
- **Tests must change**: each test wraps its action under test in `MutFlow.underTest { }`. Existing suites cannot be mutation-tested as they are (except JUnit 4 suites via `wrapTestMethods`, which gives up attributable kills)
- **Cost grows with mutation count**: By default every discovered mutation is tested, which costs one run of the test class per mutation. With `maxRuns` set, each session tests only a subset and coverage grows over many builds.
- **Bytecode bloat**: Injected branches increase class size. Growth is linear in the source (see [the three shapes](#how-a-mutation-is-emitted-three-shapes)), so only a method that is already close to the JVM's 64KB limit can be pushed over it
- **Coverage interference**: Extra branches affect coverage reports (may need separate non-mutated build)
- **Debugging complexity**: Stack traces through mutated code can be confusing
- **Equivalent mutants**: Some mutations produce identical behavior (noise)
- **Shared state**: Sequential mutation runs may need state invalidation (future: user-provided hooks)

## Prior Art

- **[Metamutator (SpoonLabs)](https://github.com/SpoonLabs/metamutator)** - Java implementation of mutant schemata. Same core technique. Project appears inactive. Requires separate CLI tool.
- **[Pitest](https://pitest.org/)** - Industry standard JVM mutation testing. Traditional approach (compile per mutant). Thorough but slow.
- **[Arcmutate](https://www.arcmutate.com/)** - Pitest plugin for Kotlin bytecode understanding.
- **[Mutant-Kraken](https://conf.researchr.org/details/icst-2024/mutation-2024-papers/2/Mutant-Kraken-A-Mutation-Testing-Tool-for-Kotlin)** - Kotlin mutation testing via AST manipulation. Traditional approach.
- **[Untch et al. (1993)](https://dl.acm.org/doi/10.1145/154183.154265)** - Original academic paper on mutant schemata technique.

### What mutflow adds
- Kotlin-native K2 compiler plugin (not Java tooling adapted for Kotlin)
- BDD-style `MutFlow.underTest` API for explicit test scoping: mutants are active only during the action under test, so kills are attributable and setup code cannot produce incidental kills
- One mutation per run for precise feedback
- Trap mechanism to pin surviving mutants while fixing test gaps

## Implementation Status

### What's Built

**mutflow-core:**
- `MutationRegistry` with `check()`, `checkTimeout()`, `startSession()`, `endSession()`, `withSession()` API
- `withSession()`: locked wrapper that ensures only one mutation session is active at a time; its `onSessionEnd` hook delivers discovered points whether the block returns or throws
- `coWithSession()`: the same for a suspending block, sharing the lock with `withSession()`
- `checkTimeout()`: compiler-injected loop guard that throws `MutationTimedOutException` when deadline exceeded
- `tripLoopGuard()` / `resetLoopGuard()`: makes `checkTimeout()` throw regardless of the deadline while a test is over its wall-clock budget
- Supporting types (`ActiveMutation`, `DiscoveredPoint`, `SessionResult`)
- `@MutationTarget` annotation for scoping mutations
- Occurrence-on-line tracking for disambiguating duplicate operators on the same source line

**mutflow-compiler-plugin:**
- K2 compiler plugin with extensible mutation operator mechanism
- `MutflowCommandLineProcessor` receives target patterns from Gradle plugin via `SubpluginOption`
- Target pattern matching: glob-style patterns (`*`, `**`) compiled to regex for FQN matching
- One operator interface, `MutationOperator<T>`, parameterized by the IR node kind it mutates: `IrCall` (comparisons, arithmetic, etc.), `IrReturn` (return values), `IrWhen` (boolean logic), `IrThrow` (exception types), `IrGetValue` (boolean variables) and `IrSimpleFunction` (function bodies)
- An operator returns a `Mutation`, whose kind decides how the transformer emits the original next to the variants (see [How a Mutation Is Emitted: Three Shapes](#how-a-mutation-is-emitted-three-shapes) for why):
  - `Replace` - variants that stand on their own: `when { check(...) == 0 -> <variant>; else -> <original> }`, with check() inline in each branch and no temporaries. For variants that are constants, an empty body or a negated leaf (return values, function bodies, boolean variables), where there is nothing to share with the original.
  - `OverOperands` - check() and then the node's operands are evaluated once into temporaries, and the original and every variant are rebuilt over reads of them. For strictly evaluated nodes (arithmetic, comparisons, constant boundaries, `==`/`!=`, boolean calls, exception constructors). Equality and boolean inversion take the whole boolean call as their one operand and negate it. Constants and reads of parameters and `val`s are restated instead of hoisted. Several such mutations of one node (`x > 0` has a relational and a constant boundary one) share the same temporaries.
  - `Fused` - one expression that is the original while the mutation is inactive and the mutant while it is active, steered by `val mutflowActive = check(...) == 0`. For `&&` and `||`, whose right operand is evaluated lazily and so cannot be hoisted.
  - Every kind keeps the instrumented code linear in the size of the source and evaluates each operand exactly once, in source order, whichever variant is active.
- `RelationalComparisonOperator` handles all comparison operators (`>`, `<`, `>=`, `<=`)
  - Each operator produces 2 variants: boundary mutation + direction flip
- `ConstantBoundaryOperator` mutates numeric constants in comparisons
  - Produces 2 variants: +1 and -1 of the original constant
  - Detects poorly tested boundaries that operator mutations miss
- `BooleanReturnOperator` mutates boolean return values
  - Produces 2 variants: `true` and `false`
  - Only matches explicit return statements (block-bodied functions)
  - Skips synthetic returns from expression-bodied functions (detected by zero-width source span)
- `NullableReturnOperator` mutates nullable return values to null
  - Produces 1 variant: `null`
  - Only matches explicit return statements in functions with nullable return types
  - Skips returns that are already null (mutating null to null is pointless)
  - Catches tests that only verify non-null without checking the actual value
- `ArithmeticOperator` mutates arithmetic operations
  - `+` → `-` (1 variant)
  - `-` → `+` (1 variant)
  - `*` → `/` (1 variant, with safe division to avoid div-by-zero)
  - `/` → `*` (1 variant)
  - `%` → `/` (1 variant)
  - Safe division for `*` → `/`: when b=0, computes b/a; when both are 0, returns 1
- `EqualitySwapOperator` swaps equality operators
  - `==` → `!=` (1 variant: wraps the evaluated EQEQ intrinsic with `Boolean.not()`)
  - `!=` → `==` (1 variant: drops the `not()` wrapper around the evaluated EQEQ call)
  - In K2 IR, `==` is a single EQEQ intrinsic; `!=` is `not(EQEQ(a, b))` - two calls both with EXCLEQ origin
  - Matches EQEQ calls with EQEQ origin for `==`, and `not()` calls with EXCLEQ origin for `!=`
  - Avoids double-matching the inner EQEQ of `!=` expressions (which would create spurious mutation points)
  - Skips null comparisons (either operand is the `null` literal). Kotlin's null-safety operators (`?:`, `?.`) desugar to a synthesized `x == null` check in IR; mutating it would be a misleading `== → !=` on code with no visible equality operator, and for safe-calls an always-crash mutant. Explicit `x == null` / `x != null` are also skipped since inverting a null check is usually an equivalent mutant or a downstream NPE (`a!!` never matched - it lowers via a `checkNotNull` intrinsic, not EQEQ)
- `BooleanInversionOperator` adds negation to boolean expressions
  - `expr` → `!expr` (1 variant: wraps in `Boolean.not()`)
  - Matches boolean-returning `IrCall` nodes with null or `GET_PROPERTY` origin (function calls and property accesses)
  - Excludes `not()` calls (would create redundant double-negation points) and EXCLEQ origin (handled by EqualitySwapOperator)
  - The "remove negation" case (`!expr` → `expr`) is implicitly covered: adding `!` to the inner expression of `!expr` produces `!(!expr)` = `expr`
- `BooleanVariableInversionOperator` negates boolean variable and parameter reads
  - `varName` → `!varName` (1 variant: wraps boolean `IrGetValue` in `Boolean.not()`)
- `BooleanLogicOperator` swaps boolean logic operators
  - `&&` → `||` (1 variant)
  - `||` → `&&` (1 variant)
  - In K2 IR (2.3.0+), `&&` and `||` are lowered to `IrWhen` expressions with ANDAND/OROR origins
  - `&&`: `when(ANDAND) { a -> b; else -> false }` - if first is true, evaluate second
  - `||`: `when(OROR) { a -> true; else -> b }` - if first is true, short-circuit true
  - Fused mutation: `when { (a != selectsOr) -> b; else -> selectsOr }`, where `selectsOr` is the mutation flag for `&&` and its negation for `||`. Each operand appears once and `b` is only reached where the active operator would evaluate it, so short-circuiting holds for the mutant too
  - `a` is emitted as `a!!`: `!=` accepts a null, so a platform-typed Java `Boolean` that is null would pass as a value where the unmutated `a && b` throws a NullPointerException. The `!!` restores that exception; for a Kotlin `Boolean` it is a no-op
- `VoidFunctionBodyOperator` removes entire function bodies of Unit/void functions
  - Produces 1 variant: empty body (all side effects removed)
  - Only matches functions that return Unit, have non-empty bodies, and are not property accessors
  - Catches tests that don't verify side effects - "what if this function did nothing?"
  - Operates at the function declaration level, not at call sites
  - A lambda's IR name is `<anonymous>`, so a lambda passed to a call or initialising a variable or property is described by that call or declaration instead (`onEach {} → removed`, `onClick {} → removed`, also through a SAM conversion); any other lambda stays `<anonymous>() → removed`
- `ExceptionTypeSwapOperator` swaps a thrown exception for a sibling type
  - Produces 1 variant: the paired sibling exception (e.g. `IllegalArgumentException` → `IllegalStateException`)
  - Only matches `throw` of a direct constructor call; `val e = ...; throw e` is not matched
  - Pairs are chosen so neither type is a subtype of the other, otherwise a `catch` of the supertype would still match and the mutant would be equivalent
  - Constructor arguments are evaluated once and passed by position to a matching constructor of the target type
  - Catches tests that assert something threw without asserting what
  - Synthetic throws are not a concern at this phase: `!!`, `TODO()`, `require`/`check` and exhaustive `when` are still `IrCall` nodes when IR plugin extensions run
- Recursive operator application: multiple operators can match the same expression
- Type-agnostic: works with `Int`, `Long`, `Double`, `Float`, etc.
- Respects `@SuppressMutations` annotation on classes and functions
- Comment-based line suppression: `// mutflow:ignore` and `// mutflow:falsePositive`
  - Reads source files for `@MutationTarget` classes during IR transformation
  - Inline comments suppress mutations on the same line, standalone comments suppress the next line
  - Cached per file, defensive fallback with warning if source file is unreadable
- Timeout detection: injects `MutationRegistry.checkTimeout()` at the top of every loop body
  - Covers `IrWhileLoop` and `IrDoWhileLoop` (all Kotlin loop constructs including `for`)
  - Prevents mutations that cause infinite loops from hanging the test run

**mutflow-runtime:**
- `MutFlowSession`: Per-class state (discovered points, touch counts, tested mutations)
- `MutFlow`: Session management + `underTest()` API (parameterless and explicit versions)
- Thread-to-session routing: `startRun`/`endRun` register/deregister the calling thread for parameterless `underTest()` resolution
- Selection strategies: `PureRandom`, `MostLikelyRandom`, `MostLikelyStable`
- Shuffle modes: `PerRun`, `PerChange`
- Touch count tracking during baseline
- Killer tracking: every test that kills a mutation is recorded in `MutationResult.Killed(testNames)` and listed in the summary
- Target filtering: `includeTargets`/`excludeTargets` for scoping mutations by class
- `MutationsExhaustedException` when all mutations tested
- `VerificationMode` enum: `STRICT`, `LENIENT`, `DISABLED`
- Per-test wall-clock budget: `MutFlowSession.runTest()` measures each test in the baseline run and interrupts it in mutation runs once it exceeds `TestBudget` (factor × baseline + slack), with a grace period before the JVM is abandoned

**mutflow-junit6:**
- `@MutFlowTest` meta-annotation combining `@ClassTemplate` + `@ExtendWith`
- `MutFlowExtension` implementing `ClassTemplateInvocationContextProvider`
- Session lifecycle management (create, startRun, endRun, close)
- Mutation selection at context creation for accurate display names
- Verification mode resolution: annotation parameter with `MUTFLOW_VERIFICATION_MODE` env var override
- `InvocationInterceptor` that runs each test method through `MutFlowSession.runTest()` for the wall-clock budget

**mutflow-test-sample:**
- Integration tests demonstrating both APIs

### Target API

```kotlin
// Simple: use @MutFlowTest annotation
@MutFlowTest  // runs all mutations by default
class CalculatorTest {
    @Test
    fun testIsPositive() {
        val result = MutFlow.underTest {  // parameterless!
            calculator.isPositive(5)
        }
        assertTrue(result)
    }
}
```

**Example output:**
```
CalculatorTest > Run without mutations > isPositive returns true for positive numbers() PASSED
CalculatorTest > Run without mutations > isPositive returns true at boundary() PASSED
CalculatorTest > Run without mutations > isPositive returns false for negative numbers() PASSED
CalculatorTest > Run without mutations > isPositive returns false for zero() PASSED

CalculatorTest > Mutation: (Calculator.kt:7) > → >= > ... PASSED
CalculatorTest > Mutation: (Calculator.kt:7) > → < > ... PASSED
CalculatorTest > Mutation: (Calculator.kt:7) 0 → 1 > ... PASSED
CalculatorTest > Mutation: (Calculator.kt:7) 0 → -1 > ... PASSED

╔════════════════════════════════════════════════════════════════╗
║                    MUTATION TESTING SUMMARY                    ║
╠════════════════════════════════════════════════════════════════╣
║  Total mutations discovered:   4                              ║
║  Tested this run:              4                              ║
║  ├─ Killed:                    4  ✓                           ║
║  └─ Survived:                  0  ✓                           ║
║  Remaining untested:           0                              ║
╠════════════════════════════════════════════════════════════════╣
║  DETAILS:                                                      ║
║  ✓ (Calculator.kt:7) > → >=                                     ║
║      killed by: isPositive returns false for zero()            ║
║  ✓ (Calculator.kt:7) > → <                                      ║
║      killed by: isPositive returns false for negative numbers()║
║      killed by: isPositive returns true at boundary()          ║
║      killed by: isPositive returns true for positive numbers() ║
║  ✓ (Calculator.kt:7) 0 → 1                                      ║
║      killed by: isPositive returns true at boundary()          ║
║  ✓ (Calculator.kt:7) 0 → -1                                     ║
║      killed by: isPositive returns false for zero()            ║
╚════════════════════════════════════════════════════════════════╝
```

**Key behavior:**
- **Killed mutations**: When a test assertion fails during a mutation run, the exception is **swallowed** and the test appears as PASSED. This is intentional - a failing assertion means the test caught the mutation (good!). The mutation is recorded as "killed" internally.
- **Surviving mutations**: After all tests in a mutation run complete, if NO test caught the mutation (all tests passed naturally), `MutantSurvivedException` is thrown. This fails the build and indicates a gap in test coverage.
- **Summary**: At the end of each test class, a summary shows which mutations were tested and their results.

**Why this design?**
The goal is that **all tests appear green when mutations are properly killed**. Failed assertions during mutation runs are expected and desirable - they prove your tests can detect code changes. Only when tests fail to catch a mutation does the build fail, alerting you to the coverage gap.

**Transformation:**
```kotlin
// Before (in @MutationTarget class)
fun isPositive(x: Int) = x > 0

// After compiler plugin (operator AND constant mutations share one when)
fun isPositive(x: Int) = run {
    val mutflowVariant0 = MutationRegistry.check("..._0", 2, "Calculator.kt:7", ">", ">=,<", 1)
    val mutflowVariant1 = MutationRegistry.check("..._1", 2, "Calculator.kt:7", "0", "1,-1", 1)
    when {
        mutflowVariant0 == 0 -> x >= 0  // operator: boundary (include equality)
        mutflowVariant0 == 1 -> x < 0   // operator: direction flip
        mutflowVariant1 == 0 -> x > 1   // constant: increment
        mutflowVariant1 == 1 -> x > -1  // constant: decrement
        else -> x > 0                   // original
    }
}
```

### Planned

- Gradle plugin for easy setup
- Smarter likelihood calculations (see below)
- State invalidation hooks
- Kotlin/Native and Multiplatform support - see [DESIGN-MULTIPLATFORM.md](DESIGN-MULTIPLATFORM.md) (implemented, verified on `linuxX64`)

#### Smarter Likelihood Calculations

The current touch count metric is a simple proxy for "how well tested is this mutation point". A future improvement is enhancing the likelihood calculation by analyzing observed runtime values during baseline.

**Simple cases** (e.g., `x > 5` where one side is a literal):
- Track observed values of `x` during baseline
- If tests only use values far from the boundary (e.g., `[10, 20, 100]` but never `[4, 5, 6]`), specific variants become higher likelihood:
  - `x >= 5` → HIGH likelihood (boundary at 5 never tested)
  - `x == 5` → HIGH likelihood (5 never observed)
  - `x < 5` → LOWER likelihood (tests with x=10 would fail)

**Complex cases** (nested expressions, non-literal boundaries):
- `(x + y) > threshold` - harder to analyze, would need to track computed values
- These cases may remain suboptimal, falling back to basic touch count

The key insight: instead of a separate "boundary analysis" feature with its own warnings/control flow, we integrate this into the existing likelihood score. Boundary-untested variants naturally bubble to the top of selection priority, get tested first, and produce standard "mutation survived" feedback if they survive.

This keeps the system focused on mutation testing rather than becoming a general boundary testing tool.

## Open Questions

- Best approach for counting mutations inside loops/recursion? (per-invocation vs per-source-location)
- How to present surviving mutants clearly in test output? (IDE integration?)
- Should mutation points reached only outside `underTest {}` blocks be reported? That would make the silent gap of act-phase scoping visible ("reached only as setup") without mutating them. Today `check()` returns immediately without a session, so this needs a cheap recording path that does not disturb that fast path or the production-inert guarantee.
