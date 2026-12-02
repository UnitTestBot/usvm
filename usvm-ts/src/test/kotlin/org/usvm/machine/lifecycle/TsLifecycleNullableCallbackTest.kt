package org.usvm.machine.lifecycle

import org.jacodb.ets.model.EtsScene
import org.junit.jupiter.api.Test
import org.usvm.api.TsTestValue
import org.usvm.machine.buildTsLifecycleScenarios
import org.usvm.util.TsMethodTestRunner
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TsLifecycleNullableCallbackTest : TsMethodTestRunner() {
    private val sourceScene = loadScene(resourcePath = "/samples/types/LifecycleInputPlanning.ts")
    private val factory = sourceScene.projectClasses.single { it.name == "NullablePredicateFactory" }
    private val scenarios = buildTsLifecycleScenarios(sourceScene, factory)
    override val scene: EtsScene = scenarios.scene

    @Test
    fun `returned validators call predicates with union and aliased union results`() {
        val generated = scenarios.methods.associateBy { it.name }

        for (name in listOf("witness.return.filter", "witness.return.filterAlias")) {
            val method = generated.getValue(name)
            discoverProperties<TsTestValue.TsBoolean>(
                method = method,
                { result -> result.value },
                invariants = arrayOf({ result -> result.value }),
            )
        }

        val truePredicate = generated.getValue("witness.return.filter.true")
        discoverProperties<TsTestValue.TsBoolean>(
            method = truePredicate,
            { result -> !result.value },
            invariants = arrayOf({ result -> !result.value }),
        )

        assertTrue("return.opaque" in generated)
        assertNull(generated["witness.return.opaque"])
    }
}
