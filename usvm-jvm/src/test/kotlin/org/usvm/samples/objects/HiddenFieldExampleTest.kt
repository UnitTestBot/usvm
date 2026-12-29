package org.usvm.samples.objects

import org.junit.jupiter.api.Test
import org.usvm.samples.JavaMethodTestRunner
import org.usvm.test.util.checkers.eq
import org.usvm.util.isException


internal class HiddenFieldExampleTest : JavaMethodTestRunner() {
    @Test
    fun testCheckHiddenField() = withAllTerminatedStates {
        checkDiscoveredPropertiesWithExceptions(
            HiddenFieldExample::checkHiddenField,
            eq(5),
            { _, o, r -> o == null && r.isException<NullPointerException>() },
            { _, o, r -> o is HiddenFieldSuccClass && r.getOrNull() == 0 },
            { _, o, r -> o != null && o.a != 1 && r.getOrNull() == 2 },
            { _, o, r -> o != null && o.a == 1 && o.b != 2 && r.getOrNull() == 2 },
            { _, o, r -> o != null && o.a == 1 && o.b == 2 && r.getOrNull() == 1 },
            invariants = arrayOf({ _, o, r ->
                if (o == null) {
                    r.isException<NullPointerException>()
                } else {
                    r.getOrNull() == HiddenFieldExample().checkHiddenField(o)
                }
            }),
        )
    }

    @Test
    fun testCheckSuccField() {
        checkDiscoveredProperties(
            HiddenFieldExample::checkSuccField,
            eq(5),
            { _, o, _ -> o == null },
            { _, o, r -> o.a == 1 && r == 1 },
            { _, o, r -> o.a != 1 && o.b == 2.0 && r == 2 },
            { _, o, r -> o.a != 1 && o.b != 2.0 && (o as HiddenFieldSuperClass).b == 3 && r == 3 },
            { _, o, r -> o.a != 1 && o.b != 2.0 && (o as HiddenFieldSuperClass).b != 3 && r == 4 },
        )
    }
}