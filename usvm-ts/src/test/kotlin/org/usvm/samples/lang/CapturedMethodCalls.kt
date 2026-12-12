package org.usvm.samples.lang

import org.jacodb.ets.model.EtsScene
import org.junit.jupiter.api.Test
import org.usvm.api.TsTestValue
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.eq

class CapturedMethodCalls : TsMethodTestRunner() {
    override val scene: EtsScene = loadScene(resourcePath = "/samples/lang/CapturedMethodCalls.ts")

    @Test
    fun `method selection precedes an argument replacing the method`() {
        discoverProperties<TsTestValue.TsNumber>(
            method = getMethod("methodSelectedBeforeArgument"),
            { result -> result eq 3 },
            invariants = arrayOf({ result -> result eq 3 }),
        )
    }

    @Test
    fun `a local class instance named Math executes its own method`() {
        discoverProperties<TsTestValue.TsNumber>(
            method = getMethod("shadowedBuiltinClassMethod"),
            { result -> result eq 7 },
            invariants = arrayOf({ result -> result eq 7 }),
        )
    }

    @Test
    fun `callback selection precedes an argument replacing the callback`() {
        discoverProperties<TsTestValue.TsNumber>(
            method = getMethod("callbackSelectedBeforeArgument"),
            { result -> result eq 4 },
            invariants = arrayOf({ result -> result eq 4 }),
        )
    }

    @Test
    fun `an interface property implemented by a method retains this and defaults`() {
        discoverProperties<TsTestValue.TsNumber>(
            method = getMethod("directProjection"),
            { result -> result eq 12 },
            invariants = arrayOf({ result -> result eq 12 }),
        )
    }

    @Test
    fun `an inherited method implements a callable property`() {
        discoverProperties<TsTestValue.TsNumber>(
            method = getMethod("inheritedProjection"),
            { result -> result eq 12 },
            invariants = arrayOf({ result -> result eq 12 }),
        )
    }

    @Test
    fun `a callable field keeps its value`() {
        discoverProperties<TsTestValue.TsNumber>(
            method = getMethod("storedProjection"),
            { result -> result eq 24 },
            invariants = arrayOf({ result -> result eq 24 }),
        )
    }

    @Test
    fun `an inherited callback field keeps its value`() {
        discoverProperties<TsTestValue.TsNumber>(
            method = getMethod("inheritedFieldProjection"),
            { result -> result eq 33 },
            invariants = arrayOf({ result -> result eq 33 }),
        )
    }

    @Test
    fun `a callable own property shadows the prototype method`() {
        discoverProperties<TsTestValue.TsNumber>(
            method = getMethod("replacedProjection"),
            { result -> result eq 18 },
            invariants = arrayOf({ result -> result eq 18 }),
        )
    }
}
