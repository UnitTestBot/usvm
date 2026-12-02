package org.usvm.samples.lang

import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.utils.EtsIrProvider
import org.jacodb.ets.utils.loadEtsFileAutoConvert
import org.junit.jupiter.api.Test
import org.usvm.api.TsTestValue
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.eq
import org.usvm.util.getResourcePath

class SharedCaptureBindingsTest : TsMethodTestRunner() {
    override val scene = EtsScene(
        listOf(
            loadEtsFileAutoConvert(
                path = getResourcePath(res = "/samples/lang/SharedCaptureBindings.ts"),
                provider = EtsIrProvider.TS_FRONTEND,
            ),
        ),
    )

    @Test
    fun `writes in the declaring method and in nested closures reach sibling closures`() {
        val method = getMethod(methodName = "siblingsAndEnclosing", className = "SharedCaptureBindings")

        discoverProperties<TsTestValue.TsNumber>(
            method = method,
            { value -> value eq 466 },
            invariants = arrayOf({ value -> value eq 466 }),
        )
    }

    @Test
    fun `separate invocations initialize independent bindings`() {
        val method = getMethod(methodName = "separateInvocations", className = "SharedCaptureBindings")

        discoverProperties<TsTestValue.TsNumber>(
            method = method,
            { value -> value eq 313 },
            invariants = arrayOf({ value -> value eq 313 }),
        )
    }

    @Test
    fun `each execution of a block creates a fresh binding for escaping closures`() {
        val method = getMethod(methodName = "reenterBlock", className = "SharedCaptureBindings")

        discoverProperties<TsTestValue.TsNumber>(
            method = method,
            { value -> value eq 1011 },
            invariants = arrayOf({ value -> value eq 1011 }),
        )
    }
}
