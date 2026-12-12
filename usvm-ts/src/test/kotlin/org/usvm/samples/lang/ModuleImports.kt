package org.usvm.samples.lang

import org.jacodb.ets.utils.loadEtsProjectAutoConvert
import org.junit.jupiter.api.Test
import org.usvm.SolverType
import org.usvm.UMachineOptions
import org.usvm.api.TsTestValue.TsNumber
import org.usvm.machine.TsMachine
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.eq
import org.usvm.util.getResourcePath
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModuleImports : TsMethodTestRunner() {
    override val scene = loadEtsProjectAutoConvert(
        getResourcePath(res = "/samples/lang/module-imports"),
        useArkAnalyzerTypeInference = null,
    )

    @Test
    fun `module constants combine the current named binding with the default expression snapshot`() {
        val method = getMethod(methodName = "classify")

        discoverProperties<TsNumber, TsNumber>(
            method = method,
            { value, result -> (value eq 18) && (result eq 1) },
            { value, result -> !(value eq 18) && (result eq 0) },
            invariants = arrayOf({ value, result -> if (value eq 18) result eq 1 else result eq 0 }),
        )
    }

    @Test
    fun `module writes through imported aliases update the original storage once`() {
        val method = getMethod(methodName = "aliases")

        discoverProperties<TsNumber>(
            method = method,
            { result -> result eq 1859 },
            invariants = arrayOf({ result -> result eq 1859 }),
        )
    }

    @Test
    fun `first and repeated reads can initialize a dependency without a named import`() {
        val method = getMethod(methodName = "read", className = "LazyDefaults")

        discoverProperties<TsNumber>(
            method = method,
            { result -> result eq 14 },
            invariants = arrayOf({ result -> result eq 14 }),
        )
    }

    @Test
    fun `local of the same name shadows the default import`() {
        val method = getMethod(methodName = "shadow", className = "LazyDefaults")

        discoverProperties<TsNumber>(
            method = method,
            { result -> result eq 16 },
            invariants = arrayOf({ result -> result eq 16 }),
        )
    }

    @Test
    fun `a default export alias retains its live binding`() {
        val method = getMethod(methodName = "read", className = "LiveReader")

        discoverProperties<TsNumber>(
            method = method,
            { result -> result eq 12 },
            invariants = arrayOf({ result -> result eq 12 }),
        )
    }

    @Test
    fun `bare specifier cannot bind to the equally named local file`() {
        assertUnsupportedRead(className = "BareReader")
    }

    @Test
    fun `a re-export cannot be interpreted as local snapshot storage`() {
        assertUnsupportedRead(className = "BarrelReader")
    }

    @Test
    fun `cyclic defaults do not read uninitialized storage`() {
        assertUnsupportedRead(className = "CycleReader")
    }

    private fun assertUnsupportedRead(className: String) {
        val method = getMethod(methodName = "read", className = className)

        val outcome = TsMachine(
            scene = scene,
            options = UMachineOptions(solverType = SolverType.YICES),
            tsOptions = tsOptions,
        ).use { machine -> machine.analyzeWithMetadata(methods = listOf(method)) }

        assertFalse(outcome.engineFailed)
        assertTrue(outcome.runtimeLimited)
        assertTrue(outcome.states.isEmpty())
        assertTrue(outcome.unsupportedPaths.any { "GLOBAL_BINDING_NOT_MODELED" in it && "offset" in it })
    }
}
