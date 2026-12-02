package org.usvm.machine.expr

import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.utils.EtsIrProvider
import org.jacodb.ets.utils.loadEtsProjectAutoConvert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.usvm.StateCollectionStrategy
import org.usvm.UMachineOptions
import org.usvm.api.TsTest
import org.usvm.api.TsTestValue
import org.usvm.machine.TsAnalysisStopReason
import org.usvm.machine.TsMachine
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.TsTestResolver
import org.usvm.util.assertNodeReplay
import org.usvm.util.getResourcePath
import org.usvm.util.jsString
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class SetConstructorBindingIdentityTest : TsMethodTestRunner() {
    @TempDir
    lateinit var directory: Path

    private val project = getResourcePath("/models/set-constructor-binding")

    override val scene = loadEtsProjectAutoConvert(
        projectPath = project,
        provider = EtsIrProvider.TS_FRONTEND,
    )

    init {
        options = options.copy(
            timeout = 33.seconds,
            stateCollectionStrategy = StateCollectionStrategy.ALL,
            stopOnCoverage = 0,
        )
    }

    override val runner: (EtsMethod, UMachineOptions) -> List<TsTest> = { method, machineOptions ->
        TsMachine(scene = scene, options = machineOptions, tsOptions = tsOptions).use { machine ->
            val analysis = machine.analyzeWithMetadata(methods = listOf(method))
            assertEquals(TsAnalysisStopReason.EXHAUSTED, analysis.stopReason, method.name)
            assertFalse(analysis.engineFailed, method.name)
            assertFalse(analysis.unsupportedCall, method.name)
            assertTrue(analysis.unsupportedPaths.isEmpty(), analysis.unsupportedPaths.toString())

            analysis.states.map { TsTestResolver().resolve(method, it) }
        }
    }

    @Test
    fun `native Set keeps native behavior with one project namesake in the scene`() {
        val projectSet = scene.projectClasses.single { it.name == "Set" }
        assertEquals("LocalSetBinding.ts", projectSet.signature.file.fileName)

        assertResult("NativeSetBinding", methodName = "sizeAndMembership", expected = 219.0)
    }

    @Test
    fun `local and imported Set bind to the project declaration`() {
        assertResult("LocalSetBinding", methodName = "localSize", expected = 31.0)
        assertResult("ImportedSetBinding", methodName = "importedSize", expected = 47.0)
    }

    @Test
    fun `replacing the global Set stops before native modeling`() {
        val replacements = mapOf(
            "replacedGlobal" to "Set = function replacement",
            "replacedViaGlobalAlias" to "scope.Set = function replacement",
            "replacedViaReflection" to "Reflect.set(globalThis",
        )

        val analysis = TsMachine(
            scene = scene,
            options = options.copy(throwExceptionOnStepFailure = true),
            tsOptions = tsOptions.copy(eraseTypeAssertions = true),
        ).use { machine ->
            replacements.keys.associateWith { methodName ->
                val method = getMethod(methodName = methodName, className = "NativeSetBinding")
                machine.analyzeWithMetadata(methods = listOf(method))
            }
        }

        analysis.forEach { (methodName, result) ->
            assertFalse(result.engineFailed, methodName)
            assertTrue(result.states.isEmpty(), methodName)
            val mutation = replacements.getValue(methodName)
            val stoppedAtMutation = result.unsupportedPaths.any { it.contains(mutation) }
            assertTrue(stoppedAtMutation, "$methodName: ${result.unsupportedPaths}")
        }
    }

    @Test
    fun `Node agrees with all constructor results in the original fixture modules`() {
        val script = """
            import { NativeSetBinding } from ${moduleUrl("NativeSetBinding.ts")};
            import { LocalSetBinding } from ${moduleUrl("LocalSetBinding.ts")};
            import { ImportedSetBinding } from ${moduleUrl("ImportedSetBinding.ts")};

            if (NativeSetBinding.sizeAndMembership() !== 219) throw Error("native Set");
            if (LocalSetBinding.localSize() !== 31) throw Error("local Set");
            if (ImportedSetBinding.importedSize() !== 47) throw Error("imported Set");

            const nativeSet = globalThis.Set;
            for (const [method, expected] of [
                [NativeSetBinding.replacedGlobal, 23],
                [NativeSetBinding.replacedViaGlobalAlias, 103],
                [NativeSetBinding.replacedViaReflection, 107],
            ]) {
                try {
                    if (method() !== expected) throw Error(method.name);
                } finally {
                    globalThis.Set = nativeSet;
                }
            }
        """.trimIndent()

        assertNodeReplay(
            source = script,
            directory = directory,
            name = "set-constructor-binding",
            timeoutMessage = "Native Set binding regression timed out",
        )
    }

    private fun assertResult(clazz: String, methodName: String, expected: Double) {
        val method = getMethod(methodName = methodName, className = clazz)
        discoverProperties<TsTestValue.TsNumber>(
            method = method,
            { result -> result.number == expected },
            invariants = arrayOf({ result -> result.number == expected }),
        )
    }

    private fun moduleUrl(filename: String): String =
        jsString(project.resolve(filename).toUri().toString())
}
