package org.usvm.samples.annotations

import org.junit.jupiter.api.Test
import org.usvm.samples.approximations.ApproximationsTestRunner
import org.usvm.test.util.checkers.between
import org.usvm.test.util.checkers.ignoreNumberOfAnalysisResults
import org.usvm.util.isException

// Model Integer.valueOf so the tests exercise the annotated code without exploring JDK cache initialization.
internal class NotNullAnnotationTest : ApproximationsTestRunner() {
    @Test
    fun testDoesNotThrowNPE() {
        checkDiscoveredProperties(
            NotNullAnnotation::doesNotThrowNPE,
            /*eq(1)*/ignoreNumberOfAnalysisResults,
            { _, value, r -> value == r },
            /*invariants = arrayOf(
                { _, value, _ -> value != null }
            )*/
            // TODO support NotNull annotations
        )
    }

    @Test
    fun testThrowsNPE() {
        checkDiscoveredProperties(
            NotNullAnnotation::throwsNPE,
            /*eq(2)*/ignoreNumberOfAnalysisResults, // TODO support NotNull annotations,
            { _, value, _ -> value == null },
            { _, value, r -> value == r },
        )
    }

    @Test
    fun testSeveralParameters() {
        checkDiscoveredProperties(
            NotNullAnnotation::severalParameters,
            /*eq(2)*/ignoreNumberOfAnalysisResults,
            { _, _, second, _, _ -> second == null },
            { _, first, second, third, result -> first + second + third == result },
            /*invariants = arrayOf(
                { _, first, _, third, _ -> first != null && third != null }
            )*/
            // TODO support NotNull annotations
        )
    }

    @Test
    fun testUseNotNullableValue() {
        checkDiscoveredProperties(
            NotNullAnnotation::useNotNullableValue,
            /*eq(1)*/ignoreNumberOfAnalysisResults,
            { _, value, r -> value == r },
            /*invariants = arrayOf(
                { _, value, _ -> value != null }
            )*/
            // TODO support NotNull annotations
        )
    }

    @Test
    fun testNotNullableVariable() {
        checkDiscoveredPropertiesWithExceptions(
            NotNullAnnotation::notNullableVariable,
            between(2..4),
            { _, _, second, _, r -> second == null && r.isException<NullPointerException>() },
            { _, _, _, _, r -> r.isSuccess },
            invariants = arrayOf({ _, first, second, third, r ->
                if (first == null || second == null || third == null) {
                    r.isException<NullPointerException>()
                } else {
                    r.getOrNull() == first + second + third
                }
            }),
        )
    }

    @Test
    fun testNotNullField() {
        checkDiscoveredPropertiesWithExceptions(
            NotNullAnnotation::notNullField,
            between(1..3),
            { _, _, result -> result.isSuccess },
            invariants = arrayOf({ _, value: ClassWithRefField?, result ->
                val boxed: Int? = value?.boxedInt

                if (boxed == null) {
                    result.isException<NullPointerException>()
                } else {
                    result.getOrNull() == boxed
                }
            }),
        )
    }

    // TODO unsupported static checker
//    @Test
//    fun testNotNullStaticField() {
//        checkStatics(
//            NotNullAnnotation::notNullStaticField,
//            eq(1),
//            { statics, result -> result == statics.values.single().value },
//        )
//    }

    @Test
    fun testJavaxValidationNotNull() {
        checkDiscoveredProperties(
            NotNullAnnotation::javaxValidationNotNull,
            /*eq(1)*/ignoreNumberOfAnalysisResults, // TODO support NotNull annotations,
            { _, value, r -> value == r }
        )
    }

//    @Test
//    fun testFindBugsNotNull() {
//        checkExecutionMatches(
//            NotNullAnnotation::findBugsNotNull,
//            eq(1),
//            { _, value, r -> value == r }
//        )
//    }
}
