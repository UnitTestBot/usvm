package org.usvm.samples.lang

import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsScene
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.usvm.StateCollectionStrategy
import org.usvm.UMachineOptions
import org.usvm.api.TsTest
import org.usvm.api.TsTestValue
import org.usvm.machine.TS_TYPE_ERROR_TYPE
import org.usvm.machine.TsAnalysisStopReason
import org.usvm.machine.TsMachine
import org.usvm.machine.call.TsCompatibilityUnknownCallDispatcher
import org.usvm.machine.state.TsMethodResult
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.TsTestResolver
import org.usvm.util.assertNodeReplay
import org.usvm.util.eq
import org.usvm.util.getResourcePath
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class ObjectLiteralMethodsTest : TsMethodTestRunner() {
    @TempDir
    lateinit var directory: Path

    override val scene: EtsScene = loadScene(sourcePath)

    init {
        options = options.copy(
            timeout = 33.seconds,
            stateCollectionStrategy = StateCollectionStrategy.ALL,
            stopOnCoverage = 0,
        )
    }

    override val runner: (EtsMethod, UMachineOptions) -> List<TsTest> = { method, machineOptions ->
        TsMachine(scene, machineOptions, tsOptions, unknownCallDispatcher = TsCompatibilityUnknownCallDispatcher)
            .use { machine ->
                val analysis = machine.analyzeWithMetadata(methods = listOf(method))
                assertEquals(TsAnalysisStopReason.EXHAUSTED, analysis.stopReason, method.name)
                assertFalse(analysis.engineFailed, method.name)
                assertFalse(analysis.unsupportedCall, method.name)
                assertTrue(analysis.unsupportedPaths.isEmpty(), analysis.unsupportedPaths.toString())

                analysis.states.map { TsTestResolver().resolve(method, it) }
            }
    }

    @Test
    fun `stored methods are stable on one object and fresh on each evaluation`() {
        assertTrueResult("identity")
    }

    @Test
    fun `member calls use the current receiver and extracted calls get undefined this`() {
        assertNumberResult("receiver", expected = 389)
        assertNumberResult("replacingAnOwnMethod", expected = 58)
    }

    @Test
    fun `method and arrow bodies share the enclosing mutable binding`() {
        assertNumberResult("sharedCapture", expected = 777)
    }

    @Test
    fun `method allocation preserves neighboring property evaluation order`() {
        assertNumberResult("propertyOrder", expected = 12345)
    }

    @Test
    fun `async bodies run only on invocation`() {
        assertTrueResult("asyncDeclaration")
        assertNumberResult("asyncInvocation", expected = 1)
    }

    @Test
    fun `object methods throw TypeError when used as constructors`() {
        val method = getMethod("notConstructable", className = "ObjectLiteralMethods")

        val analysis = TsMachine(scene, options, tsOptions).use { machine ->
            machine.analyzeWithMetadata(methods = listOf(method))
        }

        assertEquals(TsAnalysisStopReason.EXHAUSTED, analysis.stopReason)
        assertFalse(analysis.engineFailed)
        assertFalse(analysis.unsupportedCall)
        assertTrue(analysis.unsupportedPaths.isEmpty(), analysis.unsupportedPaths.toString())
        val result = assertIs<TsMethodResult.TsException>(analysis.states.single().methodResult)
        assertEquals(TS_TYPE_ERROR_TYPE, result.type)
    }

    @Test
    fun `computed keys spread and accessor keep explicit unsupported outcomes`() {
        val expectedDiagnostics = mapOf(
            "computedKeyOrder" to "Data property requires a constant string key",
            "spreadOrder" to "copyDataProperties",
            "accessor" to "defineAccessor",
        )

        for ((name, expected) in expectedDiagnostics) {
            val method = getMethod(name, className = "ObjectLiteralMethods")
            val analysis = TsMachine(scene, options, tsOptions).use { machine ->
                machine.analyzeWithMetadata(methods = listOf(method))
            }

            assertEquals(TsAnalysisStopReason.EXHAUSTED, analysis.stopReason, name)
            assertFalse(analysis.engineFailed, name)
            assertTrue(analysis.states.isEmpty(), name)
            val hasUnsupportedStatement = analysis.unsupportedPaths.any { expected in it }
            assertTrue(hasUnsupportedStatement, "$name: ${analysis.unsupportedPaths}")
        }
    }

    @Test
    fun `native Node confirms method results and object evaluation order`() {
        val assertions = """
            const fixture = new ObjectLiteralMethods();
            const expected = {
                identity: true,
                receiver: 389,
                replacingAnOwnMethod: 58,
                sharedCapture: 777,
                propertyOrder: 12345,
                computedKeyOrder: 123456,
                spreadOrder: 1237,
                accessor: 4,
                asyncDeclaration: true,
                asyncInvocation: 1,
            };
            for (const [name, result] of Object.entries(expected)) {
                if (fixture[name]() !== result) throw Error(name);
            }

            let constructionError;
            try {
                fixture.notConstructable();
            } catch (error) {
                constructionError = error;
            }
            if (!(constructionError instanceof TypeError)) throw Error("notConstructable");
        """.trimIndent()

        assertNodeReplay(
            source = getResourcePath(sourcePath).readText() + "\n" + assertions,
            directory = directory,
            name = "object-literal-methods",
            timeoutMessage = "Native object literal method checks timed out",
        )
    }

    private fun assertTrueResult(name: String) {
        val method = getMethod(name, className = "ObjectLiteralMethods")
        discoverProperties<TsTestValue.TsBoolean>(
            method = method,
            { result -> result.value },
            invariants = arrayOf({ result -> result.value }),
        )
    }

    private fun assertNumberResult(name: String, expected: Int) {
        val method = getMethod(name, className = "ObjectLiteralMethods")
        discoverProperties<TsTestValue.TsNumber>(
            method = method,
            { result -> result eq expected },
            invariants = arrayOf({ result -> result eq expected }),
        )
    }

    private companion object {
        const val sourcePath = "/samples/lang/ObjectLiteralMethods.ts"
    }
}
