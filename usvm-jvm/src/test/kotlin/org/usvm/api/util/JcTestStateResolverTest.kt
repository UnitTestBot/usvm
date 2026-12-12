package org.usvm.api.util

import org.jacodb.api.jvm.JcClassType
import org.jacodb.api.jvm.JcType
import org.jacodb.api.jvm.ext.findClass
import org.jacodb.api.jvm.ext.toType
import org.junit.jupiter.api.Test
import org.usvm.INITIAL_INPUT_ADDRESS
import org.usvm.SolverType
import org.usvm.machine.JcComponents
import org.usvm.machine.JcContext
import org.usvm.machine.JcTypeSystem
import org.usvm.samples.JavaMethodTestRunner
import org.usvm.samples.casts.CastClass
import org.usvm.samples.casts.CastClassFirstSucc
import org.usvm.samples.casts.CastClassSecondSucc
import org.usvm.samples.casts.InstanceOfExample
import org.usvm.test.api.JcTestExecutorDecoderApi
import org.usvm.test.api.UTestAllocateMemoryCall
import org.usvm.test.api.UTestExpression
import org.usvm.test.api.UTestNullExpression
import org.usvm.util.getJcMethodByName
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

internal class JcTestStateResolverTest : JavaMethodTestRunner() {
    @Test
    fun `Yices witnesses for nested arrays replay on the JVM`() {
        val method = InstanceOfExample::instanceOfAsPartOfInternalExpressionsXor
        val yices = options.copy(solverType = SolverType.YICES)

        val witnesses = runner(method, yices)
        val results = witnesses.map { test ->
            val receiver = test.before.thisInstance as InstanceOfExample
            val input = test.before.parameters.single() as Array<*>?
            val actual = receiver.instanceOfAsPartOfInternalExpressionsXor(input)

            assertEquals(test.result.getOrThrow(), actual)
            actual
        }

        assertEquals((0..4).toSet(), results.toSet())
    }

    @Test
    fun `an incompatible element type does not replace a cached alias`() {
        val method = cp.getJcMethodByName(InstanceOfExample::instanceOfAsPartOfInternalExpressionsXor)
        val first = cp.findClass(CastClassFirstSucc::class.java.name).toType()
        val second = cp.findClass(CastClassSecondSucc::class.java.name).toType()
        val parent = cp.findClass(CastClass::class.java.name).toType()
        val components = JcComponents(JcTypeSystem(cp, options.typeOperationsTimeout), options)

        try {
            val ctx = JcContext(cp, components)
            val model = ctx.solver<JcType>().emptyModel()
            val ref = ctx.mkConcreteHeapRef(INITIAL_INPUT_ADDRESS)
            val resolver = object : JcTestStateResolver<UTestExpression>(ctx, model, model, method) {
                override val decoderApi = JcTestExecutorDecoderApi(cp)

                override fun allocateClassInstance(type: JcClassType) = UTestAllocateMemoryCall(type.jcClass)
            }

            resolver.withMode(JcTestStateResolver.ResolveMode.MODEL) {
                val original = resolveReference(ref, second)
                val incompatible = resolveReference(ref, first)
                val compatible = resolveReference(ref, parent)

                assertIs<UTestAllocateMemoryCall>(original)
                assertIs<UTestNullExpression>(incompatible)
                assertEquals(first, incompatible.type)
                assertSame(original, compatible)
            }
        } finally {
            components.close()
        }
    }
}
