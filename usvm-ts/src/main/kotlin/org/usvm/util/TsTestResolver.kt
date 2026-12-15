package org.usvm.util

import io.ksmt.expr.KBitVec16Value
import io.ksmt.expr.KFpValue
import io.ksmt.utils.asExpr
import org.jacodb.ets.model.EtsArrayType
import org.jacodb.ets.model.EtsBooleanType
import org.jacodb.ets.model.EtsClass
import org.jacodb.ets.model.EtsClassType
import org.jacodb.ets.model.EtsFieldImpl
import org.jacodb.ets.model.EtsFileSignature
import org.jacodb.ets.model.EtsFunctionType
import org.jacodb.ets.model.EtsLiteralType
import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsNeverType
import org.jacodb.ets.model.EtsNullType
import org.jacodb.ets.model.EtsNumberType
import org.jacodb.ets.model.EtsPrimitiveType
import org.jacodb.ets.model.EtsRefType
import org.jacodb.ets.model.EtsStringType
import org.jacodb.ets.model.EtsType
import org.jacodb.ets.model.EtsUnclearRefType
import org.jacodb.ets.model.EtsUndefinedType
import org.jacodb.ets.model.EtsUnknownType
import org.jacodb.ets.model.EtsVoidType
import org.jacodb.ets.utils.UNKNOWN_CLASS_NAME
import org.usvm.UAddressSort
import org.usvm.UBoolSort
import org.usvm.UConcreteHeapRef
import org.usvm.UExpr
import org.usvm.UFpSort
import org.usvm.UHeapRef
import org.usvm.USort
import org.usvm.api.GlobalFieldValue
import org.usvm.api.TsParametersState
import org.usvm.api.TsTest
import org.usvm.api.TsTestValue
import org.usvm.api.typeStreamOf
import org.usvm.collection.array.UArrayIndexLValue
import org.usvm.collection.field.UFieldLValue
import org.usvm.isAllocated
import org.usvm.isAllocatedConcreteHeapRef
import org.usvm.isTrue
import org.usvm.machine.TS_TYPE_ERROR_TYPE
import org.usvm.machine.TsContext
import org.usvm.machine.TsSizeSort
import org.usvm.machine.expr.TrackedObjectProperty
import org.usvm.machine.expr.TsCollectionKind
import org.usvm.machine.expr.TsCollectionSnapshot
import org.usvm.machine.expr.TsUnresolvedSort
import org.usvm.machine.expr.collectionSnapshot
import org.usvm.machine.expr.deletedFieldLValue
import org.usvm.machine.expr.extractDouble
import org.usvm.machine.expr.extractInt
import org.usvm.machine.expr.initialPropertyPresenceLValue
import org.usvm.machine.expr.nativeCollectionKind
import org.usvm.machine.expr.readInputPropertyValue
import org.usvm.machine.expr.toConcreteBoolValue
import org.usvm.machine.expr.writtenPropertyLValue
import org.usvm.machine.state.TsInitialEnvironmentHeap
import org.usvm.machine.state.TsMethodResult
import org.usvm.machine.state.TsState
import org.usvm.machine.state.hasPendingInitialEnvironment
import org.usvm.machine.types.TsUnresolvedValue
import org.usvm.machine.types.readUnresolvedArrayElement
import org.usvm.memory.ULValue
import org.usvm.memory.UReadOnlyMemory
import org.usvm.mkSizeExpr
import org.usvm.model.UModelBase
import org.usvm.sizeSort
import org.usvm.types.first

/** A satisfying state lacks the modeled data needed to emit a concrete witness. */
open class TsUnsupportedWitnessException(message: String) : IllegalStateException(message)

/** Original inputs are available, but complete source environment restoration is unsupported. */
class TsUnsupportedEnvironmentWitnessException(message: String) : TsUnsupportedWitnessException(message)

/** Materializes concrete test values from an existing symbolic model. */
class TsTestResolver(
    private val onClassResolved: (TsTestValue.TsClass, EtsClass) -> Unit = { _, _ -> },
) {
    /**
     * Resolves original entry inputs from the model without requiring a completed call.
     * [inputValues] pins the entry registers when execution is suspended inside a nested call.
     * Disabling [resolveEnvironment] explicitly requests partial roots without static/module data.
     */
    fun resolveInputs(
        method: EtsMethod,
        state: TsState,
        inputValues: List<UExpr<*>>? = null,
        receiverValue: UExpr<*>? = null,
        resolveEnvironment: Boolean = true,
    ): TsParametersState {
        prepareForResolve(state)
        val scope = MemoryScope(
            ctx = state.ctx,
            model = state.models.first(),
            finalStateMemory = state.memory,
            method = method,
            resolvedLValuesToFakeObjects = resolvedLValuesToFakeObjects,
            maxStringLength = state.maxStringLength,
            stringLengthBounds = state.boundedStringBackingRefs,
            propertyState = state,
            onClassResolved = onClassResolved,
            inputValues = inputValues,
            receiverValue = receiverValue,
        )

        val hasReceiver = !method.isStatic && method.name != "constructor"
        return scope.withMode(ResolveMode.MODEL) {
            resolveState(includeReceiver = hasReceiver, resolveEnvironment = resolveEnvironment)
        }
    }

    private val resolvedLValuesToFakeObjects: MutableList<Pair<ULValue<*, *>, UConcreteHeapRef>> = mutableListOf()

    /** [resolveEnvironment] opts into complete touched source data bindings and explicit unsupported failures. */
    fun resolve(method: EtsMethod, state: TsState, resolveEnvironment: Boolean = false): TsTest = with(state.ctx) {
        val model = state.models.first()
        val memory = state.memory

        prepareForResolve(state)

        val beforeMemoryScope = MemoryScope(
            this,
            model,
            memory,
            method,
            resolvedLValuesToFakeObjects,
            state.maxStringLength,
            stringLengthBounds = state.boundedStringBackingRefs,
            propertyState = state,
            onClassResolved = onClassResolved,
        )
        val afterMemoryScope = MemoryScope(
            this,
            model,
            memory,
            method,
            resolvedLValuesToFakeObjects,
            state.maxStringLength,
            stringLengthBounds = state.boundedStringBackingRefs,
            propertyState = state,
            onClassResolved = onClassResolved,
        )

        val result = when (val res = state.methodResult) {
            is TsMethodResult.NoCall -> {
                error("No result found")
            }

            is TsMethodResult.Success -> {
                afterMemoryScope.withMode(ResolveMode.CURRENT) {
                    resolveExpr(res.value)
                }
            }

            is TsMethodResult.TsException -> {
                resolveException(res, afterMemoryScope)
            }
        }

        val before = beforeMemoryScope.withMode(ResolveMode.MODEL) {
            resolveState(resolveEnvironment = resolveEnvironment)
        }
        val after = afterMemoryScope.withMode(ResolveMode.CURRENT) {
            resolveState(resolveEnvironment = resolveEnvironment)
        }

        return TsTest(method, before, after, result, trace = emptyList())
    }

    private fun prepareForResolve(state: TsState) {
        resolvedLValuesToFakeObjects.clear()
        state.lValuesToAllocatedFakeObjects.forEach { (lValue, fakeObject) ->
            when (lValue) {
                is UFieldLValue<*, *> -> {
                    val resolvedRef = state.models.first().eval(lValue.ref)
                    val fieldLValue = UFieldLValue(lValue.sort, resolvedRef, lValue.field)
                    resolvedLValuesToFakeObjects += fieldLValue to fakeObject
                }

                is UArrayIndexLValue<*, *, *> -> {
                    val model = state.models.first()
                    val resolvedRef = model.eval(lValue.ref)
                    val resolvedIndex = model.eval(lValue.index)
                    val arrayIndexLValue = UArrayIndexLValue(
                        lValue.sort,
                        resolvedRef,
                        resolvedIndex,
                        lValue.arrayType,
                    )
                    resolvedLValuesToFakeObjects += arrayIndexLValue to fakeObject
                }

                else -> {
                    error("Unexpected lValue type: ${lValue::class.java.name}")
                }
            }
        }
    }

    private fun resolveException(
        res: TsMethodResult.TsException,
        afterMemoryScope: MemoryScope,
    ): TsTestValue.TsException {
        return afterMemoryScope.withMode(ResolveMode.CURRENT) {
            try {
                // Dispatch based on the exception type, similar to string const resolution
                when (res.type) {
                    TS_TYPE_ERROR_TYPE -> {
                        val concreteRef = evaluateInModel(res.value) as? UConcreteHeapRef
                        check(concreteRef != null && isAllocatedConcreteHeapRef(concreteRef))

                        val value = TsTestValue.TsClass(name = "TypeError", properties = emptyMap())
                        TsTestValue.TsException.ObjectException(value)
                    }

                    is EtsStringType -> {
                        val stringValue = resolveModeledString(res.value)
                        stringValue?.let { TsTestValue.TsException.StringException(it.value) }
                            ?: TsTestValue.TsException.UnknownException
                    }

                    else -> {
                        // Other types of exceptions - resolve and wrap the value
                        val resolvedValue = resolveExpr(res.value)
                        TsTestValue.TsException.ObjectException(resolvedValue)
                    }
                }
            } catch (_: Exception) {
                // Fallback to unknown exception if resolution fails
                TsTestValue.TsException.UnknownException
            }
        }
    }

    private class MemoryScope(
        ctx: TsContext,
        model: UModelBase<EtsType>,
        finalStateMemory: UReadOnlyMemory<EtsType>,
        method: EtsMethod,
        resolvedLValuesToFakeObjects: List<Pair<ULValue<*, *>, UConcreteHeapRef>>,
        maxStringLength: Int,
        stringLengthBounds: Map<UHeapRef, Int>,
        propertyState: TsState,
        inputValues: List<UExpr<*>>? = null,
        receiverValue: UExpr<*>? = null,
        onClassResolved: (TsTestValue.TsClass, EtsClass) -> Unit = { _, _ -> },
    ) : TsTestStateResolver(
        ctx = ctx,
        model = model,
        finalStateMemory = finalStateMemory,
        method = method,
        resolvedLValuesToFakeObjects = resolvedLValuesToFakeObjects,
        maxStringLength = maxStringLength,
        stringLengthBounds = stringLengthBounds,
        propertyState = propertyState,
        inputValues = inputValues,
        receiverValue = receiverValue,
        onClassResolved = onClassResolved,
    ) {
        fun resolveState(
            includeReceiver: Boolean = true,
            resolveEnvironment: Boolean = false,
        ): TsParametersState {
            val thisInstance = if (includeReceiver) resolveThisInstance() else null
            val parameters = resolveParameters()
            val globals = if (resolveEnvironment) resolveGlobals() else emptyMap()
            return TsParametersState(thisInstance, parameters, globals)
        }
    }
}

/** Reads input or current values from the selected model and memory view. */
open class TsTestStateResolver(
    val ctx: TsContext,
    private val model: UModelBase<EtsType>,
    private val finalStateMemory: UReadOnlyMemory<EtsType>,
    val method: EtsMethod,
    val resolvedLValuesToFakeObjects: List<Pair<ULValue<*, *>, UConcreteHeapRef>>,
    val maxStringLength: Int,
    private val stringLengthBounds: Map<UHeapRef, Int> = emptyMap(),
    private val propertyState: TsState? = null,
    private val inputValues: List<UExpr<*>>? = null,
    private val receiverValue: UExpr<*>? = null,
    private val onClassResolved: (TsTestValue.TsClass, EtsClass) -> Unit = { _, _ -> },
) {
    private var initialEnvironmentHeap: TsInitialEnvironmentHeap? = null
    private val resolutionMemory get() = initialEnvironmentHeap?.memory ?: finalStateMemory
    private val trackedProperties get() = initialEnvironmentHeap?.trackedProperties
        ?: propertyState?.trackedObjectProperties.orEmpty()
    private val writtenFields get() = initialEnvironmentHeap?.writtenFields
        ?: propertyState?.writtenConcreteFields.orEmpty()
    private val writtenFieldSorts get() = initialEnvironmentHeap?.writtenFieldSorts
        ?: propertyState?.writtenObjectLiteralFieldSorts
    private val typedArrayOverrides get() = initialEnvironmentHeap?.typedArrayOverrides
        ?: propertyState?.initializedTypedArrayOverrides.orEmpty()

    private val resolvedHeapViews = hashMapOf<UConcreteHeapRef, TsInitialEnvironmentHeap?>()
    private val resolvedClasses = hashMapOf<UConcreteHeapRef, TsTestValue.TsClass>()
    private val resolvedCollections = hashMapOf<UConcreteHeapRef, TsTestValue>()
    private val resolvedArrays = hashMapOf<UConcreteHeapRef, TsTestValue.TsArray<TsTestValue>>()

    fun resolveLValue(
        lValue: ULValue<*, *>,
    ): TsTestValue {
        val expr = memory.read(lValue)

        return resolveExpr(expr)
    }

    fun resolveExpr(
        expr: UExpr<out USort>,
    ): TsTestValue = with(ctx) {
        when (expr.sort) {
            fp64Sort -> {
                resolvePrimitive(expr, EtsNumberType)
            }

            boolSort -> {
                resolvePrimitive(expr, EtsBooleanType)
            }

            addressSort -> {
                if (expr.isFakeObject()) {
                    resolveFakeObject(expr)
                } else {
                    val ref = expr.asExpr(addressSort)
                    resolveTsValue(ref)
                }
            }

            sizeSort -> {
                resolvePrimitive(expr, EtsNumberType)
            }

            else -> TODO("Unsupported sort: ${expr.sort}")
        }
    }

    fun resolveModeledString(expr: UExpr<out USort>): TsTestValue.TsString? {
        if (expr.sort != ctx.addressSort) return null

        val heapRef = expr.asExpr(ctx.addressSort)
        val concreteRef = evaluateInModel(heapRef) as? UConcreteHeapRef ?: return null
        if (concreteRef.address == 0) return null

        val constantValue = ctx.getStringConstantValue(concreteRef)
        if (constantValue != null) return TsTestValue.TsString(constantValue)

        val runtimeType = if (concreteRef.isAllocated) {
            resolutionMemory.typeStreamOf(concreteRef).first()
        } else {
            model.typeStreamOf(concreteRef).first()
        }
        if (runtimeType != EtsStringType) return null

        val hasBoundedBacking = heapRef in stringLengthBounds || concreteRef in stringLengthBounds
        if (!hasBoundedBacking) return null

        return resolveString(heapRef, concreteRef)
    }

    private fun resolveTsValue(
        heapRef: UExpr<UAddressSort>,
    ): TsTestValue {
        val concreteRef = evaluateInModel(heapRef) as UConcreteHeapRef
        if (with(ctx) { concreteRef.isFakeObject() }) return resolveFakeObject(concreteRef)

        if (concreteRef.address == 0) {
            return TsTestValue.TsUndefined
        }

        if (model.eval(ctx.mkHeapRefEq(heapRef, ctx.mkTsNullValue())).isTrue) {
            return TsTestValue.TsNull
        }

        resolveCollection(concreteRef)?.let { return it }

        val type = if (concreteRef.isAllocated) {
            resolutionMemory.typeStreamOf(concreteRef).first()
        } else {
            model.typeStreamOf(concreteRef).first()
        }

        val nativeKind = type.nativeCollectionKind()
        if (nativeKind != null) {
            // A constrained but untouched input has no contents observed by the program.
            val untouched = !concreteRef.isAllocated && propertyState?.inputCollectionTypes?.keys.orEmpty().any {
                evaluateInModel(it) == concreteRef
            }
            if (!untouched) throw TsUnsupportedWitnessException("No native collection snapshot for $concreteRef")

            return materializeCollection(concreteRef, TsCollectionSnapshot(nativeKind, emptyList()))
        }

        return when (type) {
            // TODO add better support
            is EtsUnclearRefType -> {
                resolveTsClass(concreteRef, heapRef)
            }

            is EtsClassType -> {
                resolveTsClass(concreteRef, heapRef)
            }

            is EtsArrayType -> {
                resolveTsArray(heapRef, type)
            }

            is EtsUnknownType -> {
                throw TsUnsupportedWitnessException("Concrete witness runtime type is unresolved")
            }

            is EtsStringType -> {
                resolveString(heapRef, concreteRef)
            }

            else -> error("Unexpected type: $type")
        }
    }

    private fun resolveCollection(reference: UConcreteHeapRef): TsTestValue? {
        val state = propertyState ?: return null
        // The private storage handle and all symbolic aliases denote one JavaScript object.
        val original = state.collectionOriginalReceivers[reference]
        val identity = if (original == null) reference else evaluateInModel(original) as UConcreteHeapRef
        val cached = resolvedCollections[identity]
        if (cached != null) {
            recordResolutionHeap(identity)
            return cached
        }

        val inputHandle = state.inputCollectionReferences.entries.firstOrNull { (receiver, _) ->
            evaluateInModel(receiver) == identity
        }?.value
        val handle = inputHandle ?: reference
        val environment = initialEnvironmentHeap
        val snapshot = when {
            environment != null -> environment.collections[handle]
            resolveMode == ResolveMode.MODEL -> state.initialInputCollections[handle]
            else -> state.modeledCollections[handle]?.let { state.collectionSnapshot(it) }
        }
        if (snapshot != null) return materializeCollection(identity, snapshot)

        if (inputHandle != null) {
            throw TsUnsupportedWitnessException("Native input collection storage is unavailable in the requested heap")
        }
        return null
    }

    private fun materializeCollection(identity: UConcreteHeapRef, snapshot: TsCollectionSnapshot): TsTestValue {
        recordResolutionHeap(identity)

        // The collection representation carries entries only. Reject an additional property
        // instead of emitting a runnable test that silently drops part of its observed state.
        val tracked = trackedProperties.any { evaluateInModel(it.instance) == identity }
        val written = writtenFields.any { it.first == identity }
        if (tracked || written) {
            throw TsUnsupportedWitnessException("Native collection has unrepresented own properties")
        }

        // Reserve the identity before descending into either side of an entry, including cycles.
        val present = snapshot.entries.filter { evaluateInModel(it.present).isTrue }
        return when (snapshot.kind) {
            TsCollectionKind.MAP -> {
                val entries = mutableListOf<Pair<TsTestValue, TsTestValue>>()
                val result = TsTestValue.TsMap(entries)
                resolvedCollections[identity] = result

                for (entry in present) {
                    entries += resolveCollectionValue(entry.key) to resolveCollectionValue(entry.value)
                }
                result
            }

            TsCollectionKind.SET -> {
                val values = mutableListOf<TsTestValue>()
                val result = TsTestValue.TsSet(values)
                resolvedCollections[identity] = result

                for (entry in present) {
                    values += resolveCollectionValue(entry.key)
                }
                result
            }
        }
    }

    private fun resolveCollectionValue(value: TsUnresolvedValue): TsTestValue {
        val boolean = evaluateInModel(value.type.boolTypeExpr).isTrue
        val number = evaluateInModel(value.type.fpTypeExpr).isTrue
        val reference = evaluateInModel(value.type.refTypeExpr).isTrue
        val activeKinds = listOf(boolean, number, reference).count { it }
        if (activeKinds != 1) throw TsUnsupportedWitnessException("Ambiguous native collection entry")

        return when {
            boolean -> resolveExpr(value.boolValue)
            number -> resolveExpr(value.fpValue)
            else -> resolveExpr(value.refValue)
        }
    }

    private fun recordResolutionHeap(reference: UConcreteHeapRef) {
        if (!reference.isAllocated) return
        val priorResolution = reference in resolvedHeapViews
        val priorHeap = resolvedHeapViews[reference]
        if (priorResolution && priorHeap !== initialEnvironmentHeap) {
            throw TsUnsupportedEnvironmentWitnessException(
                "An allocated input aliases a different initial environment heap",
            )
        }

        resolvedHeapViews[reference] = initialEnvironmentHeap
    }

    private fun requireDenseEnvironmentIndex(heapRef: UHeapRef, index: UExpr<TsSizeSort>) {
        val heap = initialEnvironmentHeap ?: return
        if (heapRef !in heap.knownArrayPresence) return

        val initialized = heap.initializedArrayIndices[heapRef].orEmpty()
        val present = with(ctx) {
            mkOr(initialized.map { (writtenIndex, present) -> mkAnd(mkEq(index, writtenIndex), present) })
        }
        if (!model.eval(present).isTrue) {
            throw TsUnsupportedEnvironmentWitnessException(
                "Sparse initial environment arrays require own-index preservation",
            )
        }
    }

    private fun resolveTsArray(
        heapRef: UHeapRef,
        type: EtsArrayType,
    ): TsTestValue.TsArray<*> = with(ctx) {
        val reference = evaluateInModel(heapRef) as UConcreteHeapRef
        recordResolutionHeap(reference)
        val previous = resolvedArrays[reference]
        if (previous != null) return previous

        val elements = mutableListOf<TsTestValue>()
        val result = TsTestValue.TsArray(elements)
        resolvedArrays[reference] = result
        val arrayLength = mkArrayLengthLValue(heapRef, type)
        val length = resolveLValue(arrayLength) as TsTestValue.TsNumber

        val values = (0 until length.number.toInt()).map { i ->
            val index = mkSizeExpr(i)
            requireDenseEnvironmentIndex(reference, index)
            val sort = typeToSort(type.componentType)

            if (sort is TsUnresolvedSort) {
                val value = readUnresolvedArrayElement(memory, heapRef, index)
                val currentRef = evaluateInModel(value.refValue)
                if (currentRef.isFakeObject()) {
                    return@map resolveFakeObject(currentRef)
                }

                return@map when {
                    model.eval(value.type.fpTypeExpr).isTrue -> resolveExpr(value.fpValue)
                    model.eval(value.type.boolTypeExpr).isTrue -> resolveExpr(value.boolValue)
                    model.eval(value.type.refTypeExpr).isTrue -> resolveExpr(value.refValue)
                    else -> TsTestValue.TsUndefined // An unread input element is unconstrained.
                }
            }

            require(sort is UFpSort || sort is UBoolSort || sort is UAddressSort) {
                "Other sorts must be resolved above, but got: $sort"
            }

            val hasTypedOverrides = typedArrayOverrides.any { candidate ->
                model.eval(mkHeapRefEq(candidate, heapRef)).isTrue
            }
            if (resolveMode == ResolveMode.CURRENT && hasTypedOverrides) {
                val hasBoxedValue = memory.read(typedArrayOverrideLValue(heapRef, index))
                if (model.eval(hasBoxedValue).isTrue) {
                    return@map resolveExpr(memory.read(typedArrayBoxedLValue(heapRef, index)))
                }
            }

            val lValue = mkArrayIndexLValue(sort, heapRef, index, type)
            val value = memory.read(lValue)

            if (value.sort is UAddressSort) {
                if (model.eval(mkHeapRefEq(value.asExpr(addressSort), mkUndefinedValue())).isTrue) {
                    return@map TsTestValue.TsUndefined
                }
            }

            resolveExpr(value)
        }

        elements.addAll(values)
        return result
    }

    private fun resolveString(
        heapRef: UHeapRef,
        concreteRef: UConcreteHeapRef,
    ): TsTestValue.TsString = with(ctx) {
        getStringConstantValue(concreteRef)?.let { return TsTestValue.TsString(it) }

        // Symbolic strings have no mutable backing field in the final state. Resolve
        // their backing array from the model in both before and after snapshots.
        val allocated = isAllocatedConcreteHeapRef(concreteRef)
        val stringMemory = if (allocated) resolutionMemory else model
        val stringRef = if (allocated) heapRef else concreteRef
        val backingLValue = mkStringBackingLValue(stringRef)
        val charsRef = evaluateInModel(stringMemory.read(backingLValue)) as UConcreteHeapRef
        if (charsRef.address == 0) {
            throw TsUnsupportedWitnessException("Symbolic string is missing backing array: $concreteRef")
        }

        val lengthLValue = mkStringBackingLengthLValue(charsRef)
        val length = evaluateInModel(stringMemory.read(lengthLValue)).extractInt()
        val lengthBound = stringLengthBounds[heapRef] ?: stringLengthBounds[concreteRef] ?: maxStringLength
        require(length in 0..lengthBound) { "Unsupported symbolic string length: $length" }

        val value = buildString(length) {
            repeat(length) { index ->
                val elementLValue = mkStringBackingElementLValue(charsRef, mkSizeExpr(index))
                val element = evaluateInModel(stringMemory.read(elementLValue)) as KBitVec16Value
                append(element.shortValue.toInt().toChar())
            }
        }

        TsTestValue.TsString(value)
    }

    fun resolveThisInstance(): TsTestValue {
        val initialReceiver = receiverValue
        if (initialReceiver != null) return resolveExpr(evaluateInModel(initialReceiver))

        val ref = mkRegisterStackLValue(ctx.addressSort, idx = 0) // TODO check for statics
        return resolveLValue(ref)
    }

    fun resolveParameters(): List<TsTestValue> = with(ctx) {
        inputValues?.let { values ->
            require(values.size == method.parameters.size) { "Entry input count does not match the method" }
            return values.map { value -> resolveExpr(evaluateInModel(value)) }
        }

        method.parameters.mapIndexed { i, param ->
            val idx = i + 1 // +1 because the register 0 is reserved for `this`
            val sort = typeToSort(param.type)

            if (sort is TsUnresolvedSort) {
                // this means that a fake object was created, and we need to read it from the current memory
                val ref = mkRegisterStackLValue(addressSort, idx)
                val address = resolutionMemory.read(ref)
                check(address.isFakeObject())
                return@mapIndexed resolveFakeObject(address)
            }

            val ref = mkRegisterStackLValue(sort, idx)
            resolveLValue(ref)
        }
    }

    fun resolveGlobals(): Map<EtsClass, List<GlobalFieldValue>> {
        val recordedFailure = propertyState?.initialEnvironmentFailure
        val incompleteInitializer = propertyState?.hasPendingInitialEnvironment() == true
        val failure = recordedFailure ?: "A source initializer has not completed".takeIf { incompleteInitializer }
        if (failure != null) throw TsUnsupportedEnvironmentWitnessException(failure)

        val slots = propertyState?.initialEnvironmentSlots?.values.orEmpty()
        val before = resolveMode == ResolveMode.MODEL
        return slots.groupBy { it.owner }.mapValues { (_, bindings) ->
            bindings.map { slot ->
                val unsupportedKind = when {
                    slot.field.type is EtsFunctionType -> "callable"
                    slot.field.name.startsWith("#") -> "private"
                    else -> null
                }
                if (unsupportedKind != null) {
                    throw TsUnsupportedEnvironmentWitnessException(
                        "Restoring a $unsupportedKind binding is unsupported: ${slot.field}",
                    )
                }

                val previousHeap = initialEnvironmentHeap
                try {
                    if (before) initialEnvironmentHeap = slot.heap
                    val expression = if (before) {
                        slot.value
                    } else {
                        val currentSort = if (slot.moduleBinding) {
                            propertyState?.dfltObjectFieldSorts?.get(slot.owner.signature.file to slot.field.name)
                                ?: slot.storage.sort
                        } else {
                            slot.storage.sort
                        }
                        resolutionMemory.read(mkFieldLValue(currentSort, slot.storage.ref, slot.field.name))
                    }
                    val value = withMode(ResolveMode.CURRENT) { resolveExpr(expression) }
                    GlobalFieldValue(field = slot.field, value = value)
                } finally {
                    initialEnvironmentHeap = previousHeap
                }
            }
        }
    }

    private fun resolveFakeObject(expr: UConcreteHeapRef): TsTestValue = with(ctx) {
        val type = expr.getFakeType(resolutionMemory)
        // Note that everything about the details of a fake object
        // we need to read from the final state of the memory,
        // because they are allocated objects.
        return when {
            model.eval(type.boolTypeExpr).isTrue -> {
                val lValue = getIntermediateBoolLValue(expr.address)
                val value = resolutionMemory.read(lValue)
                resolveExpr(model.eval(value))
            }

            model.eval(type.fpTypeExpr).isTrue -> {
                val lValue = getIntermediateFpLValue(expr.address)
                val value = resolutionMemory.read(lValue)
                resolveExpr(model.eval(value))
            }

            model.eval(type.refTypeExpr).isTrue -> {
                val lValue = getIntermediateRefLValue(expr.address)
                val value = resolutionMemory.read(lValue)
                resolveExpr(model.eval(value))
            }

            else -> error("Unsupported")
        }
    }

    private fun resolvePrimitive(
        expr: UExpr<out USort>,
        type: EtsPrimitiveType,
    ): TsTestValue = with(ctx) {
        when (type) {
            EtsNumberType -> resolveNumber(expr)

            EtsBooleanType -> TsTestValue.TsBoolean(evaluateInModel(expr).toConcreteBoolValue())
            EtsUndefinedType -> TsTestValue.TsUndefined
            is EtsLiteralType -> TODO()
            EtsNullType -> TODO()
            EtsNeverType -> TODO()
            EtsStringType -> error("String values must be resolved from heap references")
            EtsVoidType -> TODO()
            else -> error("Unexpected type: $type")
        }
    }

    private fun resolveNumber(expr: UExpr<out USort>): TsTestValue = with(ctx) {
        val value = evaluateInModel(expr)
        if (value.isFakeObject()) {
            val lValue = getIntermediateFpLValue(value.address)
            val stored = resolutionMemory.read(lValue)
            return resolveExpr(model.eval(stored))
        }

        return if (value is KFpValue<*>) {
            TsTestValue.TsNumber.TsDouble(value.extractDouble())
        } else {
            TsTestValue.TsNumber.TsInteger(value.extractInt())
        }
    }

    private fun resolveClass(
        refType: EtsRefType,
    ): EtsClass {
        if (refType is EtsArrayType) {
            TODO()
        }

        // Special case for Object:
        val name = when (refType) {
            is EtsClassType -> refType.signature.name
            is EtsUnclearRefType -> refType.name
            else -> error("Unsupported $refType")
        }

        val sdkObject = refType is EtsClassType && ctx.scene.sdkClasses.any {
            it.name == "Object" && it.signature == refType.signature
        }
        val unknownObjectSignature = refType is EtsClassType && refType.signature.file == EtsFileSignature.UNKNOWN
        val isCanonicalObject = name == "Object" && (unknownObjectSignature || sdkObject)
        if (isCanonicalObject) return createObjectClass()

        if (name == "Object" && refType is EtsUnclearRefType) {
            val hasNamedClass = ctx.scene.projectClasses.any { it.name == name }
            if (hasNamedClass) throw TsUnsupportedWitnessException("Ambiguous Object prototype identity")
            return createObjectClass()
        }

        // Perfect signature:
        if (name != UNKNOWN_CLASS_NAME) {
            val classes = ctx.scene.projectAndSdkClasses.filter {
                when (refType) {
                    is EtsClassType -> it.signature == refType.signature
                    is EtsUnclearRefType -> it.name == refType.typeName
                    else -> error("TODO")
                }
            }
            val runtimeDeclarations = classes.groupBy { it.signature }.values.flatMap(::canonicalClassDeclarations)
            if (runtimeDeclarations.size == 1) {
                return runtimeDeclarations.single()
            }
        }

        // Sad signature:
        val classes = ctx.scene.projectAndSdkClasses.filter { it.signature.name == name }
        val runtimeDeclarations = classes.groupBy { it.signature }.values.flatMap(::canonicalClassDeclarations)
        if (runtimeDeclarations.size == 1) {
            return runtimeDeclarations.single()
        }

        throw TsUnsupportedWitnessException("Concrete class identity is unresolved or ambiguous: $name")
    }

    private fun resolveTsClass(
        concreteRef: UConcreteHeapRef,
        heapRef: UHeapRef,
    ): TsTestValue.TsClass = with(ctx) {
        recordResolutionHeap(concreteRef)
        resolvedClasses[concreteRef]?.let { return it }

        val type = if (concreteRef.isAllocated) {
            resolutionMemory.typeStreamOf(concreteRef).first()
        } else {
            model.typeStreamOf(concreteRef).first()
        }
        check(type is EtsRefType) { "Expected EtsRefType, but got $type" }
        val clazz = resolveClass(type)
        val properties = linkedMapOf<String, TsTestValue>()
        val result = TsTestValue.TsClass(clazz.name, properties)
        resolvedClasses[concreteRef] = result
        onClassResolved(result, clazz)

        val tracked = trackedProperties
            .filter { evaluateInModel(it.instance) == concreteRef }
            .groupBy { it.name }
        val declaredFields = clazz.fields.filterNot { (it as EtsFieldImpl).modifiers.isStatic }
        declaredFields.forEach { field ->
            if (field.name in tracked) return@forEach
            if ((field as EtsFieldImpl).isOptional && !concreteRef.isAllocated) return@forEach
            if (resolveMode == ResolveMode.CURRENT &&
                model.eval(resolutionMemory.read(deletedFieldLValue(heapRef, field.name))).isTrue
            ) {
                return@forEach
            }

            properties[field.name] = resolveObjectField(concreteRef, heapRef, field.name, field.type)
        }
        tracked.forEach { (name, entries) ->
            val entry = entries.firstOrNull { it.declaredType != null } ?: entries.first()
            resolveTrackedProperty(concreteRef, entry)?.let { properties[name] = it }
        }
        if (resolveMode == ResolveMode.CURRENT) applyConcreteWrites(properties, concreteRef, heapRef)

        result
    }

    private fun resolveTrackedProperty(ref: UConcreteHeapRef, entry: TrackedObjectProperty): TsTestValue? = with(ctx) {
        val name = entry.name
        val propertyRef = entry.instance
        val initialPresence = model.eval(model.read(initialPropertyPresenceLValue(ref, name))).isTrue
        val written = resolveMode == ResolveMode.CURRENT &&
            model.eval(resolutionMemory.read(writtenPropertyLValue(propertyRef, name))).isTrue
        val deleted = resolveMode == ResolveMode.CURRENT &&
            model.eval(resolutionMemory.read(deletedFieldLValue(propertyRef, name))).isTrue
        if ((!initialPresence && !written) || deleted) return null

        val declaredType = entry.declaredType
        val sort = declaredType?.let { typeToSort(it) } ?: unresolvedSort
        if (!written && sort !is TsUnresolvedSort && !entry.optional) {
            val fieldType = requireNotNull(declaredType)
            return resolveObjectField(ref, ref, name, fieldType, initial = true)
        }

        val valueMemory = if (written) resolutionMemory else model
        val valueRef = if (written) propertyRef else ref
        val value = readInputPropertyValue(valueMemory, valueRef, name, written)
        when {
            model.eval(value.type.boolTypeExpr).isTrue -> resolveExpr(value.boolValue)
            model.eval(value.type.fpTypeExpr).isTrue -> resolveExpr(value.fpValue)
            model.eval(value.type.refTypeExpr).isTrue -> resolveExpr(value.refValue)
            else -> TsTestValue.TsUndefined // A property whose value was never read is unconstrained.
        }
    }

    private fun applyConcreteWrites(
        properties: MutableMap<String, TsTestValue>,
        ref: UConcreteHeapRef,
        heapRef: UHeapRef,
    ) = with(ctx) {
        writtenFields.filter { it.first == ref }.forEach { (_, name) ->
            if (model.eval(resolutionMemory.read(deletedFieldLValue(heapRef, name))).isTrue) {
                properties.remove(name)
            } else if (name !in properties) {
                val sort = writtenFieldSorts?.get(ref to name) ?: addressSort
                properties[name] = resolveObjectFieldValue(ref, heapRef, name, sort)
            }
        }
    }

    private fun resolveObjectField(
        ref: UConcreteHeapRef,
        heapRef: UHeapRef,
        name: String,
        type: EtsType,
        initial: Boolean = false,
    ): TsTestValue = resolveObjectFieldValue(ref, heapRef, name, ctx.typeToSort(type), initial)

    private fun resolveObjectFieldValue(
        ref: UConcreteHeapRef,
        heapRef: UHeapRef,
        name: String,
        sort: USort,
        initial: Boolean = false,
    ): TsTestValue = with(ctx) {
        val valueMemory = if (initial) model else memory
        val valueRef = if (initial || resolveMode == ResolveMode.MODEL) ref else heapRef
        if (sort !is TsUnresolvedSort) {
            return resolveExpr(valueMemory.read(mkFieldLValue(sort, valueRef, name)))
        }

        val lValue = mkFieldLValue(addressSort, ref, name)
        if (initialEnvironmentHeap != null) return resolveExpr(valueMemory.read(lValue))

        val fakeObject = if (resolveMode == ResolveMode.MODEL) {
            resolvedLValuesToFakeObjects.firstOrNull { it.first == lValue }?.second
        } else {
            resolvedLValuesToFakeObjects.lastOrNull { it.first == lValue }?.second
        }
        if (fakeObject != null) return resolveFakeObject(fakeObject)

        // Unread fields can be concretized to undefined. Evaluating also recognizes symbolic wrapper branches.
        resolveExpr(valueMemory.read(mkFieldLValue(addressSort, valueRef, name)))
    }

    internal var resolveMode: ResolveMode = ResolveMode.ERROR

    fun <T : USort> evaluateInModel(expr: UExpr<T>): UExpr<T> {
        return model.eval(expr)
    }

    val memory: UReadOnlyMemory<EtsType>
        get() = when (resolveMode) {
            ResolveMode.MODEL -> model
            ResolveMode.CURRENT -> resolutionMemory
            ResolveMode.ERROR -> error("Illegal operation for a model")
        }
}

/** Chooses original model values or the heap at the reached execution point. */
enum class ResolveMode {
    MODEL, CURRENT, ERROR
}

internal inline fun <S : TsTestStateResolver, R> S.withMode(
    resolveMode: ResolveMode,
    body: S.() -> R,
): R {
    val prevValue = this.resolveMode
    try {
        this.resolveMode = resolveMode
        return body()
    } finally {
        this.resolveMode = prevValue
    }
}
