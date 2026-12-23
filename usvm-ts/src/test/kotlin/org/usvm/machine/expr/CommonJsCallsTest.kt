package org.usvm.machine.expr

import org.jacodb.ets.dto.AssignStmtDto
import org.jacodb.ets.dto.ClassSignatureDto
import org.jacodb.ets.dto.EtsFileDto
import org.jacodb.ets.dto.FileSignatureDto
import org.jacodb.ets.dto.IfStmtDto
import org.jacodb.ets.dto.MethodDto
import org.jacodb.ets.dto.StaticCallExprDto
import org.jacodb.ets.dto.StmtDto
import org.jacodb.ets.dto.ValueDto
import org.jacodb.ets.dto.toEtsFile
import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.utils.EtsIrProvider
import org.jacodb.ets.utils.generateEtsIR
import org.usvm.StateCollectionStrategy
import org.usvm.api.TsTestValue.TsNumber
import org.usvm.machine.TsMachine
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.getResourcePath
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertTrue

class CommonJsCallsTest : TsMethodTestRunner() {
    override val scene = importedCallScene()

    init {
        options = options.copy(stopOnCoverage = 0, stateCollectionStrategy = StateCollectionStrategy.ALL)
    }

    @Test
    fun `the first record can have the same or another low endpoint`() {
        val method = getMethod(methodName = "symbolic", className = "CommonJsCalls")

        discoverProperties<TsNumber, TsNumber, TsNumber>(
            method = method,
            { low, other, result -> low.number == other.number && result.number == 1.0 },
            { low, other, result -> low.number != other.number && result.number == 0.0 },
            invariants = arrayOf({ low, other, result ->
                result.number == if (low.number == other.number) 1.0 else 0.0
            }),
        )
    }

    @Test
    fun `keys and values follow strict shallow comparison`() {
        val names = listOf("distinctData", "keys", "strictEquality", "mutation", "nestedReferences")

        for (name in names) {
            val method = getMethod(methodName = name, className = "CommonJsCalls")

            discoverProperties<TsNumber>(
                method = method,
                { result -> result.number == 1.0 },
                invariants = arrayOf({ result -> result.number == 1.0 }),
            )
        }
    }

    @Test
    fun `mismatched modules and unsupported comparisons never yield a result`() {
        val names = listOf("changed", "renamed", "comparator", "array", "deleted", "dynamic", "prototype", "getter")
        val machineOptions = options.copy(throwExceptionOnStepFailure = false)

        for (name in names) {
            val method = getMethod(methodName = name, className = "CommonJsCalls")

            val result = TsMachine(scene = scene, options = machineOptions, tsOptions = tsOptions).use {
                it.analyzeWithOutcome(methods = listOf(method))
            }

            assertTrue(result.states.isEmpty(), name)
            assertTrue(result.unsupportedPaths.isNotEmpty(), name)
        }
    }

    // Pinned JacoDB predates import-equals metadata. Supply only the external signatures,
    // keeping the frontend-generated argument expressions and object allocations intact.
    private fun importedCallScene(): EtsScene {
        val source = getResourcePath("/models/CommonJsCalls.ts")
        val output = generateEtsIR(source, isProject = false, timeout = null, provider = EtsIrProvider.TS_FRONTEND)
        val file = EtsFileDto.loadFromJson(output.readText())
        val classes = file.classes.map { clazz -> clazz.copy(methods = clazz.methods.map(::withImports)) }

        return EtsScene(projectFiles = listOf(file.copy(classes = classes).toEtsFile()))
    }

    private fun withImports(method: MethodDto): MethodDto {
        val body = method.body ?: return method
        val blocks = body.cfg.blocks.map { block -> block.copy(stmts = block.stmts.map(::importCall)) }

        return method.copy(body = body.copy(cfg = body.cfg.copy(blocks = blocks)))
    }

    private fun importCall(statement: StmtDto): StmtDto = when (statement) {
        is AssignStmtDto -> statement.copy(right = bindExport(statement.right))
        is IfStmtDto -> statement.copy(condition = bindExport(statement.condition))
        else -> statement
    }

    private fun bindExport(value: ValueDto): ValueDto {
        val call = value as? StaticCallExprDto ?: return value
        if (call.method.declaringClass.name != "ExternalDependency") return value

        val original = FileSignatureDto(
            projectName = "sha256:9b3e054c49fda8b75d8b79d6472c3116d3ac43347d6439ae07a9a4c105075f76",
            fileName = "shallowequal@1.1.0/index.js",
        )
        val entry = when (call.method.name) {
            "changed" -> original.copy(projectName = "sha256:" + "0".repeat(64))
            "renamed" -> original.copy(fileName = "other@1.1.0/index.js")
            else -> original
        }
        val owner = ClassSignatureDto(name = "%commonjs", declaringFile = entry)
        val callee = call.method.copy(name = "%exports", declaringClass = owner, parameters = emptyList())

        return call.copy(method = callee)
    }
}
