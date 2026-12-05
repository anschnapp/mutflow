package sample

import io.github.anschnapp.mutflow.MutationTarget

/**
 * The comment-suppressed functions of [Calculator] without the comments: the same lines are
 * excluded through ignore / falsePositive compiler options (see build.gradle.kts), as the
 * mutflow { ignore; falsePositive } DSL passes them. Line numbers are referenced from there.
 */
@MutationTarget
class DslSuppressionTarget {

    fun isLargeIgnored(x: Int): Boolean = x > 100

    fun isSmallFalsePositive(x: Int): Boolean {
        return x < 10
    }

    fun mixedSuppression(a: Int, b: Int): Boolean {
        val first = a > 0
        val second = b > 0
        return first && second
    }

    fun isPositiveOneExcluded(x: Int): Boolean = x > 0

    fun isPositive(x: Int): Boolean = x > 0
}
