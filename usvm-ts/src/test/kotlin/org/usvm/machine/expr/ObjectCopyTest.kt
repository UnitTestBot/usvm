package org.usvm.machine.expr

import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.utils.loadEtsProjectAutoConvert
import org.junit.jupiter.api.io.TempDir
import org.usvm.UMachineOptions
import org.usvm.api.TsTest
import org.usvm.api.TsTestValue
import org.usvm.machine.TS_TYPE_ERROR_TYPE
import org.usvm.machine.TsMachine
import org.usvm.machine.TsOptions
import org.usvm.machine.state.TsMethodResult
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.TsTestResolver
import org.usvm.util.assertNodeReplay
import org.usvm.util.getResourcePath
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ObjectCopyTest : TsMethodTestRunner() {
    private val source = getResourcePath("/models/object-copy")
    override val scene = loadEtsProjectAutoConvert(source, useArkAnalyzerTypeInference = null)
    override val tsOptions = TsOptions(eraseTypeAssertions = true)

    // Object.keys in the ordering check needs the production model dispatcher.
    override val runner: (EtsMethod, UMachineOptions) -> List<TsTest> = { method, machineOptions ->
        val result = TsMachine(scene, machineOptions, tsOptions).use { machine ->
            machine.analyzeWithMetadata(methods = listOf(method))
        }

        assertFalse(result.engineFailed, method.name)
        assertTrue(result.unsupportedPaths.isEmpty(), "$method: ${result.unsupportedPaths}")
        assertTrue(result.states.isNotEmpty(), method.name)
        result.states.map { state -> TsTestResolver().resolve(method, state) }
    }

    private val cases = listOf(
        "copyAndOverwrite",
        "order",
        "rest",
        "ignorePrimitives",
        "nullRestThrows",
        "sparseArrayAndString",
    )

    @Test
    fun `copies enumerable data in order with exclusions and shallow reference identity`() {
        for (name in cases) {
            val method = getMethod(methodName = name, className = "ObjectCopy")

            discoverProperties<TsTestValue.TsNumber>(
                method = method,
                { result -> result.number == 1.0 },
                invariants = arrayOf({ result -> result.number == 1.0 }),
            )
        }
    }

    @Test
    fun `copy preserves constraints on symbolic payloads`() {
        val method = getMethod(methodName = "symbolic", className = "ObjectCopy")

        discoverProperties<TsTestValue.TsNumber, TsTestValue.TsNumber>(
            method = method,
            { n, result -> n.number > 5.0 && result.number == 11.0 },
            { n, result -> !(n.number > 5.0) && result.number == 22.0 },
            invariants = arrayOf({ n, result -> result.number == if (n.number > 5.0) 11.0 else 22.0 }),
        )
    }

    @Test
    fun `incomplete shape and uncertain insertion order never produce a partial result`() {
        for (name in listOf("unsupportedSource", "unsupportedReinsertion")) {
            val method = getMethod(methodName = name, className = "ObjectCopy")
            val outcome = TsMachine(scene, options, tsOptions).use { machine ->
                machine.analyzeWithMetadata(methods = listOf(method))
            }

            assertFalse(outcome.engineFailed, name)
            assertTrue(outcome.states.isEmpty(), name)
            val stoppedAtCopy = outcome.unsupportedPaths.any { it.contains("OBJECT_COPY_PROPERTIES_UNSUPPORTED") }
            assertTrue(stoppedAtCopy, "$name: ${outcome.unsupportedPaths}")
        }
    }

    @Test
    fun `object rest on null and undefined throws TypeError`() {
        for (name in listOf("restNull", "restUndefined")) {
            val method = getMethod(methodName = name, className = "ObjectCopy")

            val states = TsMachine(scene, options, tsOptions).use { machine ->
                machine.analyze(methods = listOf(method))
            }

            val exception = assertIs<TsMethodResult.TsException>(states.single().methodResult)
            assertEquals(TS_TYPE_ERROR_TYPE, exception.type, name)
        }
    }

    @Test
    fun `Node agrees on copied values and nullish rest exceptions`(@TempDir directory: Path) {
        val checks = cases.joinToString(separator = "\n") { name ->
            "if (ObjectCopy.$name() !== 1) throw Error('$name');"
        }

        val exceptions = """
            for (const run of [ObjectCopy.restNull, ObjectCopy.restUndefined]) {
                try {
                    run()
                    throw Error("Expected TypeError")
                } catch (error) {
                    if (!(error instanceof TypeError)) throw error
                }
            }
        """.trimIndent()

        assertNodeReplay(
            source = source.resolve("ObjectCopy.ts").readText() + "\n" + checks + "\n" + exceptions,
            directory = directory,
            name = "native-object-copy",
            timeoutMessage = "Native object copy regression timed out",
        )
    }
}
