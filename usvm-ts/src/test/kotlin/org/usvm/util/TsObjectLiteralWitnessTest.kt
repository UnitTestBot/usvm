package org.usvm.util

import org.junit.jupiter.api.Test
import org.usvm.api.TsTestValue
import org.usvm.test.util.checkers.eq as exactly

class TsObjectLiteralWitnessTest : TsMethodTestRunner() {
    override val scene = loadScene(resourcePath = "/samples/lang/ObjectLiteralWitness.ts")

    @Test
    fun `return witness preserves a positive subnormal in a field declared unknown`() {
        val method = getMethod(methodName = "exactSubnormal", className = "ObjectLiteralWitness")
        val expectedBits = 0x0008_0000_0000_0000L

        checkMatches<TsTestValue.TsClass>(method = method, analysisResultNumberMatches = exactly(count = 1), { result ->
            val error = result.properties["error"] as? TsTestValue.TsClass
            val actual = error?.properties?.get("actual") as? TsTestValue.TsNumber
            actual?.number?.toRawBits() == expectedBits
        })
    }
}
