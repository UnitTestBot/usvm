package org.usvm.machine.call.intrinsic

import io.ksmt.expr.KBitVec32Value
import org.jacodb.ets.model.EtsArrayType
import org.jacodb.ets.model.EtsAssignStmt
import org.jacodb.ets.model.EtsBlockCfg
import org.jacodb.ets.model.EtsDivExpr
import org.jacodb.ets.model.EtsGtExpr
import org.jacodb.ets.model.EtsIfStmt
import org.jacodb.ets.model.EtsInstanceFieldRef
import org.jacodb.ets.model.EtsLocal
import org.jacodb.ets.model.EtsLtExpr
import org.jacodb.ets.model.EtsNumberConstant
import org.jacodb.ets.model.EtsParameterRef
import org.jacodb.ets.model.EtsReturnStmt
import org.jacodb.ets.model.EtsStmt
import org.jacodb.ets.model.EtsSubExpr
import org.jacodb.ets.model.EtsThis
import org.jacodb.ets.model.EtsThrowStmt
import org.usvm.UConcreteHeapRef
import org.usvm.isFalse
import org.usvm.isTrue
import org.usvm.machine.call.TsEtsIrUnknownCallModelInputAdapter
import org.usvm.machine.call.resolvedInstanceInputs
import org.usvm.machine.expr.TsUnresolvedSort
import org.usvm.machine.expr.deletedFieldLValue
import org.usvm.machine.state.TsState
import org.usvm.machine.types.TsUnresolvedValue
import org.usvm.machine.types.readUnresolvedArrayElement
import org.usvm.util.componentType
import org.usvm.util.knownArrayIndexPresence
import org.usvm.util.mkArrayLengthLValue
import org.usvm.util.mkFieldLValue
import org.usvm.util.readTypedArrayElement

/** Validate the comparator and its inputs. The interpreter executes the original function. */
internal object TsArraySortModelSupport {
    private const val PARAMETER_AND_THIS_LOADS = 3
    private const val FIELD_TEST_SIZE = 4

    val adapter = TsEtsIrUnknownCallModelInputAdapter { state, call ->
        if (call.arguments.size != 1) return@TsEtsIrUnknownCallModelInputAdapter null

        val inputs = call.resolvedInstanceInputs(maxArgumentCount = 1)
            ?: return@TsEtsIrUnknownCallModelInputAdapter null
        val (array, type) = state.concreteArray(call, inputs) ?: return@TsEtsIrUnknownCallModelInputAdapter null
        val callback = inputs[1] as? UConcreteHeapRef ?: return@TsEtsIrUnknownCallModelInputAdapter null
        val function = state.associatedFunction[callback] ?: return@TsEtsIrUnknownCallModelInputAdapter null

        val shadowed = (array to "sort") in state.writtenConcreteFields
        val unsupportedFunction = function.closure != null || function.method.isAsync ||
            function.method.parameters.size != 2
        if (shadowed || unsupportedFunction) return@TsEtsIrUnknownCallModelInputAdapter null

        val comparison = comparison(function.method.cfg) ?: return@TsEtsIrUnknownCallModelInputAdapter null
        inputs.takeIf { state.supportsElements(array, type, comparison) }
    }

    private data class Comparison(val stringField: String? = null)

    // A syntactic whitelist alone cannot rule out observable getters and user-defined coercions.
    private fun TsState.supportsElements(
        array: UConcreteHeapRef,
        type: EtsArrayType,
        comparison: Comparison,
    ): Boolean = with(ctx) {
        val length = memory.read(mkArrayLengthLValue(array, type)) as? KBitVec32Value ?: return false
        if (length.intValue !in 0..SOURCE_ARRAY_MODEL_CAPACITY) return false

        val unresolved = typeToSort(type.componentType) is TsUnresolvedSort
        for (i in 0 until length.intValue) {
            val index = mkBv(i)
            val present = knownArrayIndexPresence(array, index)
            if (present?.isFalse == true) continue

            val value = if (unresolved) {
                readUnresolvedArrayElement(memory, array, index)
            } else {
                readTypedArrayElement(array, index, type).unresolvedValue
            }
            if (!supportsElement(value, comparison.stringField)) return false
        }
        true
    }

    private fun TsState.supportsElement(value: TsUnresolvedValue, field: String?): Boolean = with(ctx) {
        if (value.type.fpTypeExpr.isTrue) return field == null
        if (!value.type.refTypeExpr.isTrue) return false

        val stored = value.refValue
        val ref = if (stored.isFakeObject()) {
            val kind = stored.getFakeType(memory)
            if (kind.fpTypeExpr.isTrue) return field == null
            if (!kind.refTypeExpr.isTrue) return false

            stored.extractRef(memory)
        } else {
            stored
        }
        if (ref == mkUndefinedValue()) return true
        if (field == null || ref !is UConcreteHeapRef) return false

        val key = ref to field
        val ownDataProperty = key in writtenConcreteFields && writtenObjectLiteralFieldSorts[key] == addressSort
        if (!ownDataProperty) return false
        val deleted = memory.read(deletedFieldLValue(ref, field))
        if (!deleted.isFalse) return false

        val string = memory.read(mkFieldLValue(addressSort, ref, field)) as? UConcreteHeapRef ?: return false
        getStringConstantValue(string) != null
    }

    // Match whole control-flow graphs including the branch destinations. Extra blocks, handlers,
    // mutations and arbitrary calls could make the result depend on comparison order.
    private fun comparison(cfg: EtsBlockCfg): Comparison? {
        val hasHandlers = cfg.exceptionalSuccessors.values.any { it.isNotEmpty() }
        if (hasHandlers) return null

        val entry = cfg.blocks.firstOrNull()?.statements ?: return null
        val left = parameter(entry, index = 0) ?: return null
        val right = parameter(entry, index = 1) ?: return null
        val receiver = entry.getOrNull(2) as? EtsAssignStmt ?: return null
        val validReceiver = receiver.rhv is EtsThis && receiver.lhv is EtsLocal &&
            receiver.lhv != left && receiver.lhv != right
        if (!validReceiver || left == right) return null

        val body = entry.drop(PARAMETER_AND_THIS_LOADS)
        if (cfg.blocks.size == 1 && cfg.successors[0].isNullOrEmpty()) {
            return Comparison().takeIf { isNumericComparison(body, left, right) }
        }

        // Follow true and false edges of "if (a.k < b.k) ...; if (a.k > b.k) ...; return 0".
        val firstBranches = cfg.successors[0].orEmpty()
        if (firstBranches.size != 2) return null
        val (whenLess, next) = firstBranches
        val secondBranches = cfg.successors[next].orEmpty()
        if (secondBranches.size != 2) return null
        val (whenGreater, whenEqual) = secondBranches

        val exits = listOf(whenLess, whenGreater, whenEqual)
        val visited = exits + listOf(0, next)
        val exactGraph = visited.sorted() == cfg.blocks.indices.toList() &&
            exits.all { cfg.successors[it].isNullOrEmpty() }
        if (!exactGraph) return null

        val less = testedField(body, left, right, lessThan = true) ?: return null
        val greater = testedField(cfg.blocks[next].statements, left, right, lessThan = false)
        if (less != greater) return null

        val results = exits.map { returnedNumber(cfg.blocks[it].statements) }
        return Comparison(stringField = less).takeIf { results == listOf(-1.0, 1.0, 0.0) }
    }

    private fun parameter(entry: List<EtsStmt>, index: Int): EtsLocal? {
        val load = entry.getOrNull(index) as? EtsAssignStmt ?: return null
        val parameter = load.rhv as? EtsParameterRef ?: return null

        return (load.lhv as? EtsLocal)?.takeIf { parameter.index == index }
    }

    private fun returnedNumber(body: List<EtsStmt>): Double? {
        if (body.size != 2) return null
        val assign = body[0] as? EtsAssignStmt ?: return null
        val result = body[1] as? EtsReturnStmt ?: return null
        if (assign.lhv !is EtsLocal || result.returnValue != assign.lhv) return null

        return (assign.rhv as? EtsNumberConstant)?.value
    }

    private fun isNumericComparison(body: List<EtsStmt>, left: EtsLocal, right: EtsLocal): Boolean {
        if (body.size != 2) return false
        val assign = body[0] as? EtsAssignStmt ?: return false
        val destination = assign.lhv as? EtsLocal ?: return false
        val end = body[1]
        if (end is EtsThrowStmt) return end.exception == destination && assign.rhv is EtsNumberConstant
        if (end !is EtsReturnStmt || end.returnValue != destination) return false

        return when (val expr = assign.rhv) {
            is EtsSubExpr -> (expr.left == left && expr.right == right) || (expr.left == right && expr.right == left)
            is EtsNumberConstant -> expr.value == 0.0
            is EtsDivExpr -> expr.left == EtsNumberConstant(value = 0.0) && expr.right == EtsNumberConstant(value = 0.0)
            else -> false
        }
    }

    private fun testedField(body: List<EtsStmt>, left: EtsLocal, right: EtsLocal, lessThan: Boolean): String? {
        if (body.size != FIELD_TEST_SIZE) return null
        val first = body[0] as? EtsAssignStmt ?: return null
        val second = body[1] as? EtsAssignStmt ?: return null
        val test = body[2] as? EtsAssignStmt ?: return null
        val branch = body.last() as? EtsIfStmt ?: return null

        val a = first.rhv as? EtsInstanceFieldRef ?: return null
        val b = second.rhv as? EtsInstanceFieldRef ?: return null
        val sameField = a.instance == left && b.instance == right && a.field.name == b.field.name
        if (!sameField || test.lhv != branch.condition) return null

        val locals = listOf(first.lhv, second.lhv, test.lhv)
        val freshLocals = locals.distinct().size == locals.size &&
            locals.all { it is EtsLocal && it != left && it != right }
        if (!freshLocals) return null

        val matches = when (val expr = test.rhv) {
            is EtsLtExpr -> lessThan && expr.left == first.lhv && expr.right == second.lhv
            is EtsGtExpr -> !lessThan && expr.left == first.lhv && expr.right == second.lhv
            else -> false
        }
        return a.field.name.takeIf { matches }
    }
}
