package org.usvm.machine.call

import io.mockk.mockk
import org.jacodb.ets.model.EtsClassSignature
import org.jacodb.ets.model.EtsFile
import org.jacodb.ets.model.EtsFileSignature
import org.jacodb.ets.model.EtsMethodSignature
import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.model.EtsStmt
import org.jacodb.ets.model.EtsUnknownType
import org.usvm.SolverType
import org.usvm.UMachineOptions
import org.usvm.machine.TsMachine
import org.usvm.machine.TsOptions
import org.usvm.machine.call.intrinsic.TsArrayShiftIntrinsicModel
import org.usvm.machine.call.intrinsic.TsErrorEtsIrModelFamily
import org.usvm.machine.call.intrinsic.TsInt32ArrayFrom
import org.usvm.machine.call.intrinsic.TsModelAssume
import org.usvm.machine.call.intrinsic.TsNumericIntrinsicModelFamily
import org.usvm.machine.state.TsState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TsUnknownCallModelCatalogTest {
    private val callSite = mockk<EtsStmt>()

    @Test
    fun `model IDs and target names must be non blank`() {
        assertFailsWith<IllegalArgumentException> {
            TsUnknownCallModelCatalog(listOf(model(id = " ")))
        }
        assertFailsWith<IllegalArgumentException> {
            TsUnknownCallTarget(methodName = " ")
        }
        assertFailsWith<IllegalArgumentException> {
            TsUnknownCallTarget(methodName = "method", enclosingClassName = " ")
        }
    }

    @Test
    fun `duplicate IDs are rejected`() {
        val error = assertFailsWith<IllegalArgumentException> {
            TsUnknownCallModelCatalog(
                models = listOf(
                    model(id = "duplicate", methodName = "first"),
                    model(id = "duplicate", methodName = "second"),
                )
            )
        }

        assertEquals("Duplicate semantic model ID: duplicate", error.message)
    }

    @Test
    fun `overlapping declarative targets are rejected before execution`() {
        val error = assertFailsWith<IllegalStateException> {
            TsUnknownCallModelCatalog(
                models = listOf(
                    model(id = "z-model", methodName = "target"),
                    model(
                        id = "a-model",
                        methodName = "target",
                        failureReason = TsUnknownCallFailureReason.METHOD_BODY_UNAVAILABLE,
                    ),
                )
            )
        }

        assertEquals("Ambiguous semantic model targets: a-model, z-model", error.message)
    }

    @Test
    fun `native Int32Array lookup can coexist with an unqualified iterable from model`() {
        val iterable = model(id = "ts.array.fromIterable", methodName = "from")
        val catalog = TsUnknownCallModelCatalog(models = listOf(iterable, TsInt32ArrayFrom))
        val request = call(className = "Array", reason = TsUnknownCallFailureReason.PARTIAL_APPROXIMATION)
        val originalSignature = request.callee.copy(name = "from")
        val typedSignature = request.callee.copy(name = TsInt32ArrayFrom.target.methodName)

        val original = catalog.select(request.copy(callee = originalSignature))
        val typed = catalog.select(request.copy(callee = typedSignature))

        assertSame(iterable, original)
        assertSame(TsInt32ArrayFrom, typed)
    }

    @Test
    fun `unknown enabled IDs are rejected`() {
        val error = assertFailsWith<IllegalArgumentException> {
            TsUnknownCallModelCatalog(
                models = listOf(model(id = "known")),
                selection = TsUnknownCallModelSelection.Only(setOf("missing")),
            )
        }

        assertEquals("Unknown semantic model IDs: missing", error.message)
    }

    @Test
    fun `selection includes transitive model dependencies`() {
        val catalog = TsUnknownCallModelCatalog(
            models = listOf(
                model(id = "entry", requiredModelIds = setOf("helper")),
                model(id = "helper", requiredModelIds = setOf("primitive")),
                model(id = "primitive"),
                model(id = "unrelated"),
            ),
            selection = TsUnknownCallModelSelection.Only(setOf("entry")),
        )

        assertEquals(listOf("entry", "helper", "primitive"), catalog.modelIds)
    }

    @Test
    fun `missing model dependency is rejected`() {
        val error = assertFailsWith<IllegalArgumentException> {
            TsUnknownCallModelCatalog(
                models = listOf(model(id = "entry", requiredModelIds = setOf("missing"))),
            )
        }

        assertEquals("Semantic model entry requires unknown model IDs: missing", error.message)
    }

    @Test
    fun `selection does not depend on model order`() {
        val forward = listOf(
            model(id = "a", methodName = "first"),
            model(id = "b", methodName = "second"),
        )

        val first = TsUnknownCallModelCatalog(forward)
        val second = TsUnknownCallModelCatalog(forward.reversed())

        assertEquals(listOf("a", "b"), first.modelIds)
        assertEquals(first.modelIds, second.modelIds)
    }

    @Test
    fun `enabled subset is detached from mutable selection`() {
        val mutableIds = mutableSetOf("a")
        val models = listOf(
            model(id = "a", methodName = "first"),
            model(id = "b", methodName = "second"),
        )
        val onlyA = TsUnknownCallModelCatalog(models, selection = TsUnknownCallModelSelection.Only(mutableIds))
        mutableIds += "b"

        assertEquals(listOf("a"), onlyA.modelIds)
    }

    @Test
    fun `class and reason wildcards reject exactly overlapping targets in either ID order`() {
        val reasons = listOf(null) + TsUnknownCallFailureReason.entries
        val targets = reasons.flatMap { reason ->
            listOf(null, "A", "B").map { klass ->
                TsUnknownCallTarget(methodName = "method", failureReason = reason, enclosingClassName = klass)
            }
        }
        for (left in targets) for (right in targets) {
            val reasonOverlaps = left.failureReason == null || right.failureReason == null ||
                left.failureReason == right.failureReason
            val classOverlaps = left.enclosingClassName == null || right.enclosingClassName == null ||
                left.enclosingClassName == right.enclosingClassName
            val models = listOf(FakeModel(id = "a", target = left), FakeModel(id = "b", target = right))

            if (reasonOverlaps && classOverlaps) {
                assertFailsWith<IllegalStateException> { TsUnknownCallModelCatalog(models) }
                assertFailsWith<IllegalStateException> {
                    TsUnknownCallModelCatalog(
                        listOf(FakeModel(id = "b", target = left), FakeModel(id = "a", target = right))
                    )
                }
            } else {
                assertSelections(models)
            }
        }
    }

    private fun assertSelections(models: List<TsUnknownCallModel>) {
        val catalog = TsUnknownCallModelCatalog(models)
        for (reason in TsUnknownCallFailureReason.entries) for (klass in listOf("A", "B", "C")) {
            val expected = models.singleOrNull {
                (it.target.failureReason == null || it.target.failureReason == reason) &&
                    (it.target.enclosingClassName == null || it.target.enclosingClassName == klass)
            }
            assertSame(expected, catalog.select(call(klass, reason)))
        }
    }

    @Test
    fun `built in models are discovered once and an explicit empty selection disables all`() {
        val catalog = TsBuiltInUnknownCallModels.catalog()

        val expectedModelIds = listOf(
            "ts.array.concat",
            "ts.array.fill",
            "ts.array.fromLength",
            "ts.array.includes",
            "ts.array.indexOf",
            "ts.array.isArray",
            "ts.array.join",
            "ts.array.lastIndexOf",
            "ts.array.pop",
            "ts.array.primitive.allocate",
            "ts.array.primitive.allocateLike",
            "ts.array.primitive.allocateStrings",
            "ts.array.primitive.elementString",
            "ts.array.primitive.grow",
            "ts.array.primitive.hasOwnSlot",
            "ts.array.primitive.prepareOwnSlots",
            "ts.array.primitive.requireDense",
            "ts.array.primitive.truncateDense",
            "ts.array.push",
            "ts.array.reduce",
            "ts.array.reverse",
            TsArrayShiftIntrinsicModel.MODEL_ID,
            "ts.array.slice",
            "ts.array.unshift",
            "ts.arrayBuffer.constructor",
            "ts.dataView.constructor",
            "ts.dataView.getBigInt64",
            "ts.dataView.getBigUint64",
            "ts.dataView.getUint16",
            "ts.dataView.getUint32",
            "ts.dataView.getUint8",
            "ts.dataView.setFloat32",
            "ts.dataView.setFloat64",
            "ts.dataView.setUint16",
            "ts.dataView.setUint32",
            "ts.dataView.setUint8",
            TsErrorEtsIrModelFamily.CONSTRUCTOR_ID,
            "ts.int32Array.constructor",
            "ts.int32Array.from",
            TsNumericIntrinsicModelFamily.MATH_ABS_ID,
            TsNumericIntrinsicModelFamily.MATH_CEIL_ID,
            TsNumericIntrinsicModelFamily.MATH_FLOOR_ID,
            TsNumericIntrinsicModelFamily.MATH_MAX_ID,
            TsNumericIntrinsicModelFamily.MATH_MIN_ID,
            TsNumericIntrinsicModelFamily.MATH_ROUND_ID,
            TsNumericIntrinsicModelFamily.MATH_SQRT_ID,
            TsNumericIntrinsicModelFamily.MATH_TRUNC_ID,
            TsModelAssume.id,
            TsNumericIntrinsicModelFamily.NUMBER_IS_FINITE_ID,
            TsNumericIntrinsicModelFamily.NUMBER_IS_INTEGER_ID,
            TsNumericIntrinsicModelFamily.NUMBER_IS_NAN_ID,
            TsNumericIntrinsicModelFamily.NUMBER_IS_SAFE_INTEGER_ID,
            "ts.number.parseFloat",
            "ts.object.entries",
            "ts.object.hasOwn",
            "ts.object.keys",
            "ts.object.values",
            "ts.string.charAt",
            "ts.string.charCodeAt",
            "ts.string.endsWith",
            "ts.string.includes",
            "ts.string.indexOf",
            "ts.string.lastIndexOf",
            "ts.string.primitive.codeUnitAt",
            "ts.string.primitive.copyNormalizedRange",
            "ts.string.primitive.fromCodeUnit",
            "ts.string.primitive.isWhitespace",
            "ts.string.replaceAll",
            "ts.string.slice",
            "ts.string.split",
            "ts.string.startsWith",
            "ts.string.substring",
            "ts.string.toLowerCase",
            "ts.string.toUpperCase",
            "ts.string.trim",
            "ts.string.trimEnd",
            "ts.string.trimStart",
            "ts.typeError.constructor",
            "ts.uint8Array.constructor",
            "ts.uint8Array.subarray",
        )

        assertEquals(expectedModelIds, catalog.modelIds.filterNot { it.startsWith("ts.date.") })
        assertTrue("ts.date.constructor" in catalog.modelIds)
        assertTrue("ts.date.now" in catalog.modelIds)
        assertEquals(expected = 38, actual = catalog.modelIds.count { it.startsWith("ts.date.") })
        assertSame(catalog, TsBuiltInUnknownCallModels.catalog())
        assertFailsWith<UnsupportedOperationException> { (catalog.modelIds as MutableList<String>).clear() }
        assertEquals(
            catalog.modelIds,
            TsBuiltInUnknownCallModels.catalog().modelIds,
        )
        assertTrue(TsBuiltInUnknownCallModels.catalog(TsUnknownCallModelSelection.Only(emptySet())).modelIds.isEmpty())
    }

    @Test
    fun `array and string built in model families are discovered`() {
        val modelIds = TsBuiltInUnknownCallModels.catalog().modelIds
        val expectedModelIds = listOf(
            "ts.array.includes",
            "ts.array.indexOf",
            "ts.array.lastIndexOf",
            "ts.string.charAt",
            "ts.string.charCodeAt",
            "ts.string.endsWith",
            "ts.string.includes",
            "ts.string.indexOf",
            "ts.string.lastIndexOf",
            "ts.string.primitive.codeUnitAt",
            "ts.string.primitive.fromCodeUnit",
            "ts.string.slice",
            "ts.string.startsWith",
            "ts.string.toLowerCase",
            "ts.string.toUpperCase",
        )
        assertTrue(modelIds.containsAll(expectedModelIds))
    }

    @Test
    fun `unmatched call selects no model`() {
        val catalog = TsUnknownCallModelCatalog(listOf(model(id = "known", methodName = "known")))

        assertNull(catalog.select(call(className = "A", reason = TsUnknownCallFailureReason.PARTIAL_APPROXIMATION)))
    }

    private fun call(className: String, reason: TsUnknownCallFailureReason) = TsUnknownCall(
        callee = EtsMethodSignature(
            enclosingClass = EtsClassSignature.UNKNOWN.copy(name = className),
            name = "method",
            parameters = emptyList(),
            returnType = EtsUnknownType,
        ),
        receiver = null,
        arguments = emptyList(),
        resultType = EtsUnknownType,
        callSite = callSite,
        failureReason = reason,
    )

    @Test
    fun `same model EtsIR file object is merged once`() {
        val modelFile = etsFile(fileName = "model.ts")
        val catalog = TsUnknownCallModelCatalog(
            models = listOf(
                model(id = "a", methodName = "first", additionalSceneFiles = listOf(modelFile)),
                model(id = "b", methodName = "second", additionalSceneFiles = listOf(modelFile)),
            )
        )

        assertEquals(listOf(modelFile), catalog.additionalSceneFiles)
        assertFailsWith<UnsupportedOperationException> {
            (catalog.additionalSceneFiles as MutableList<EtsFile>).clear()
        }
    }

    @Test
    fun `distinct model EtsIR files with the same signature are rejected`() {
        val first = etsFile(fileName = "model.ts")
        val second = etsFile(fileName = "model.ts")

        val error = assertFailsWith<IllegalArgumentException> {
            TsUnknownCallModelCatalog(
                models = listOf(
                    model(id = "a", methodName = "first", additionalSceneFiles = listOf(first)),
                    model(id = "b", methodName = "second", additionalSceneFiles = listOf(second)),
                )
            )
        }

        assertEquals("Conflicting EtsIR files share signature @test/model", error.message)
    }

    @Test
    fun `application and model EtsIR files with the same signature are rejected`() {
        val applicationFile = etsFile(fileName = "shared.ts")
        val modelFile = etsFile(fileName = "shared.ts")
        val catalog = TsUnknownCallModelCatalog(
            models = listOf(
                model(id = "model", additionalSceneFiles = listOf(modelFile)),
            )
        )

        val error = assertFailsWith<IllegalArgumentException> {
            TsMachine(
                scene = EtsScene(projectFiles = listOf(applicationFile)),
                options = UMachineOptions(solverType = SolverType.YICES),
                tsOptions = TsOptions(),
                unknownCallModels = catalog,
            )
        }

        assertEquals("Conflicting EtsIR files share signature @test/shared", error.message)
    }

    @Test
    fun `SDK and model EtsIR files with the same signature are rejected`() {
        val sdkFile = etsFile(fileName = "shared.ts")
        val modelFile = etsFile(fileName = "shared.ts")
        val catalog = TsUnknownCallModelCatalog(
            models = listOf(model(id = "model", additionalSceneFiles = listOf(modelFile))),
        )

        val error = assertFailsWith<IllegalArgumentException> {
            TsMachine(
                scene = EtsScene(projectFiles = emptyList(), sdkFiles = listOf(sdkFile)),
                options = UMachineOptions(solverType = SolverType.YICES),
                tsOptions = TsOptions(),
                unknownCallModels = catalog,
            ).close()
        }

        assertEquals("Conflicting EtsIR files share signature @test/shared", error.message)
    }

    private fun model(
        id: String,
        methodName: String = "target-$id",
        failureReason: TsUnknownCallFailureReason? = null,
        className: String? = null,
        additionalSceneFiles: List<EtsFile> = emptyList(),
        requiredModelIds: Set<String> = emptySet(),
    ): TsUnknownCallModel = FakeModel(
        id = id,
        target = TsUnknownCallTarget(
            methodName = methodName,
            failureReason = failureReason,
            enclosingClassName = className,
        ),
        additionalSceneFiles = additionalSceneFiles,
        requiredModelIds = requiredModelIds,
    )

    private class FakeModel(
        override val id: String,
        override val target: TsUnknownCallTarget,
        override val additionalSceneFiles: List<EtsFile> = emptyList(),
        override val requiredModelIds: Set<String> = emptySet(),
    ) : TsUnknownCallModel {
        override fun apply(state: TsState, call: TsUnknownCall): TsUnknownCallModelExecution =
            error("Fake model must not execute in catalog metadata tests")
    }

    private fun etsFile(fileName: String): EtsFile = EtsFile(
        signature = EtsFileSignature(projectName = "test", fileName = fileName),
        classes = emptyList(),
        namespaces = emptyList(),
    )
}
