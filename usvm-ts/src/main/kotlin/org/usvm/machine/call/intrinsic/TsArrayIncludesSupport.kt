package org.usvm.machine.call.intrinsic

import io.ksmt.utils.asExpr
import org.usvm.UConcreteHeapRef
import org.usvm.isAllocatedConcreteHeapRef
import org.usvm.isTrue
import org.usvm.machine.call.TsEtsIrUnknownCallModelDomainGuard
import org.usvm.machine.call.TsEtsIrUnknownCallModelInputAdapter
import org.usvm.machine.types.extractValue

internal fun includesSearchAdapter(
    defaultAdapter: TsEtsIrUnknownCallModelInputAdapter,
): TsEtsIrUnknownCallModelInputAdapter = TsEtsIrUnknownCallModelInputAdapter { state, call ->
    val inputs = defaultAdapter.adapt(state, call) ?: return@TsEtsIrUnknownCallModelInputAdapter null
    with(state.ctx) {
        val search = inputs[1]
        val isBoxed = search.sort == addressSort && search.asExpr(addressSort).hasFakeValueBranch()
        if (!isBoxed) return@with inputs

        val (reference, isReference) = state.extractValue(search, addressSort, ::getIntermediateRefLValue)
        if (reference == null || !isReference.isTrue) return@with null

        val knownReference = reference == mkUndefinedValue() || reference == mkTsNullValue() ||
            isAllocatedConcreteHeapRef(reference)
        if (!knownReference || reference.hasFakeValueBranch()) return@with null

        listOf(inputs.first(), reference, inputs.last())
    }
}

internal fun includesSearchDomain(
    defaultDomain: TsEtsIrUnknownCallModelDomainGuard,
): TsEtsIrUnknownCallModelDomainGuard = TsEtsIrUnknownCallModelDomainGuard { state, call, inputs ->
    with(state.ctx) {
        val receiver = inputs.firstOrNull() as? UConcreteHeapRef
        val hasOwnOverride = receiver != null && (receiver to "includes") in state.writtenConcreteFields
        if (hasOwnOverride) return@with falseExpr

        val unboxedSearch = inputs[1] != call.arguments.first().resolved
        val defaultGuard = if (unboxedSearch) falseExpr else defaultDomain.evaluate(state, call, inputs)
        if (defaultGuard.isTrue) return@with defaultGuard

        // Indexed reads use known presence to distinguish a hole from a typed default value.
        val trackedGuard = trackedArrayDomain.evaluate(state, call, inputs)
        mkOr(defaultGuard, trackedGuard)
    }
}
