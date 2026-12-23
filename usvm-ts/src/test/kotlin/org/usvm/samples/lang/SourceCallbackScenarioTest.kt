package org.usvm.samples.lang

import org.jacodb.ets.utils.DEFAULT_ARK_CLASS_NAME
import org.jacodb.ets.utils.EtsIrProvider
import org.jacodb.ets.utils.loadEtsProjectAutoConvert
import org.junit.jupiter.api.Test
import org.usvm.api.TsTestValue
import org.usvm.machine.TsMachine
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.eq
import org.usvm.util.getResourcePath
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SourceCallbackScenarioTest : TsMethodTestRunner() {
    override val scene = loadEtsProjectAutoConvert(
        projectPath = getResourcePath(res = "/samples/lang/source-callback-scenario"),
        provider = EtsIrProvider.TS_FRONTEND,
    )

    @Test
    fun `an imported registry invokes the same supplied closure on each emission`() {
        val entry = scene.projectClasses.single { clazz ->
            clazz.name == DEFAULT_ARK_CLASS_NAME && clazz.signature.file.fileName.endsWith("Scenario.ts")
        }.methods.single { it.name == "withSourceCallback" }

        discoverProperties<TsTestValue.TsBoolean, TsTestValue.TsNumber>(
            method = entry,
            { repeat, total -> !repeat.value && (total eq 2) },
            { repeat, total -> repeat.value && (total eq 5) },
            invariants = arrayOf({ repeat, total -> total eq if (repeat.value) 5 else 2 }),
        )
    }

    @Test
    fun `an unbound callable parameter is still reported as unsupported`() {
        val entry = getMethod(methodName = "addListener", className = "CallbackRegistry")

        val result = TsMachine(scene = scene, options = options, tsOptions = tsOptions).use { machine ->
            machine.analyzeWithMetadata(methods = listOf(entry))
        }

        assertFalse(result.engineFailed)
        assertTrue(result.states.isEmpty())
        assertTrue(result.unsupportedPaths.any { "Callable input parameter 'listener'" in it })
    }
}
