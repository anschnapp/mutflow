package sample

import io.github.anschnapp.mutflow.MutationTarget

/**
 * Mutations excluded through ignore / falsePositive compiler options (see build.gradle.kts),
 * as the mutflow { ignore; falsePositive } DSL passes them. The entries are mutation names
 * with line numbers, so moving code here means updating them.
 */
@MutationTarget
class DslSuppressionTarget {

    fun isPositiveOneExcluded(x: Int): Boolean = x > 0

    fun isLargeRelationalExcluded(x: Int): Boolean = x > 100

    fun bothPositive(a: Int, b: Int): Boolean = a > 0 && b > 0

    fun isPositive(x: Int): Boolean = x > 0
}
