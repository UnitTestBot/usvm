package org.usvm.samples.invokes

import org.junit.jupiter.api.Test
import org.usvm.PathSelectionStrategy
import org.usvm.samples.JavaMethodTestRunner
import org.usvm.samples.ast.AstExample
import org.usvm.samples.ast.Constant
import org.usvm.test.util.checkers.ge

class AstExampleTest : JavaMethodTestRunner() {
    @Test
    fun testSubstituteAndEvaluate() {
        // Recursive visitors keep spawning deeper trees. Give shallow expressions a turn to finish.
        val searchOptions = options.copy(
            pathSelectionStrategies = options.pathSelectionStrategies + PathSelectionStrategy.FORK_DEPTH,
        )

        withOptions(searchOptions) {
            checkDiscoveredPropertiesWithExceptions(
                AstExample::replaceLeafAndCheck,
                ge(4),
                { _, ast, r -> ast == null && r.exceptionOrNull() is NullPointerException },
                { _, ast, r -> r.getOrNull() == -1 && ast is Constant && AstExample().replaceLeafAndCheck(ast) == -1 },
                { _, ast, r -> r.getOrNull() == 0 && ast !is Constant && AstExample().replaceLeafAndCheck(ast) == 0 },
                { _, ast, r -> r.getOrNull() == 1 && AstExample().replaceLeafAndCheck(ast) == 1 },
            )
        }
    }
}
