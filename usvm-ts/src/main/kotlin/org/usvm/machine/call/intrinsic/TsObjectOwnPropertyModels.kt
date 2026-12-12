package org.usvm.machine.call.intrinsic

import io.ksmt.expr.KBitVec32Value
import io.ksmt.expr.KFp64Value
import org.jacodb.ets.model.EtsArrayType
import org.jacodb.ets.model.EtsBooleanType
import org.jacodb.ets.model.EtsClassCategory
import org.jacodb.ets.model.EtsClassSignature
import org.jacodb.ets.model.EtsClassType
import org.jacodb.ets.model.EtsNumberType
import org.jacodb.ets.model.EtsUnknownType
import org.jacodb.ets.utils.CONSTRUCTOR_NAME
import org.jacodb.ets.utils.INSTANCE_INIT_METHOD_NAME
import org.usvm.UBoolExpr
import org.usvm.UConcreteHeapRef
import org.usvm.UExpr
import org.usvm.UHeapRef
import org.usvm.api.initializeArray
import org.usvm.api.typeStreamOf
import org.usvm.isAllocatedConcreteHeapRef
import org.usvm.isFalse
import org.usvm.isTrue
import org.usvm.machine.TS_TYPE_ERROR_TYPE
import org.usvm.machine.TsSizeSort
import org.usvm.machine.call.TsUnknownCall
import org.usvm.machine.call.TsUnknownCallFailureReason.PARTIAL_APPROXIMATION
import org.usvm.machine.call.TsUnknownCallModel
import org.usvm.machine.call.TsUnknownCallModelCompletion
import org.usvm.machine.call.TsUnknownCallModelExecution
import org.usvm.machine.call.TsUnknownCallModelSuccessor
import org.usvm.machine.call.TsUnknownCallTarget
import org.usvm.machine.expr.PROTOTYPE_PROPERTY_NAME
import org.usvm.machine.expr.deletedFieldLValue
import org.usvm.machine.expr.hasPreviousPropertyDeletion
import org.usvm.machine.expr.mayHaveUnknownOwnProperties
import org.usvm.machine.expr.toEcmaScriptString
import org.usvm.machine.expr.writtenPropertyLValue
import org.usvm.machine.state.TsState
import org.usvm.machine.types.EtsFakeType
import org.usvm.machine.types.TsUnresolvedArrayKind
import org.usvm.machine.types.TsUnresolvedValue
import org.usvm.machine.types.extractValue
import org.usvm.machine.types.readUnresolvedArrayElement
import org.usvm.sizeSort
import org.usvm.types.singleOrNull
import org.usvm.util.EtsHierarchy
import org.usvm.util.componentType
import org.usvm.util.hasDenseArrayShape
import org.usvm.util.initializeArrayKind
import org.usvm.util.knownArrayIndexPresence
import org.usvm.util.markDenseArrayOwnSlots
import org.usvm.util.mkArrayLengthLValue
import org.usvm.util.mkFieldLValue
import org.usvm.util.readTypedArrayElement

/** Own enumerable data properties of bounded arrays, literals, and supported primitive values. */
internal object TsObjectOwnPropertyModels : TsBuiltInUnknownCallModelFamily {
    private enum class Operation(val member: String) {
        KEYS("keys"), VALUES("values"), ENTRIES("entries"), HAS_OWN("hasOwn");

        val target = "%object.$member"
    }

    override val models: List<TsUnknownCallModel> = Operation.entries.map(::OwnPropertyModel)

    // Iterator models already have unqualified keys/values/entries targets. The SDK constructor is distinct
    // from those receivers and is the only value for which the call is canonicalized here.
    fun canonicalModelCall(state: TsState, call: TsUnknownCall): TsUnknownCall? {
        val operation = Operation.entries.firstOrNull { it.member == call.callee.name } ?: return null
        val owner = nativeOwner(state, receiver = call.receiver?.resolved, method = operation.member) ?: return null

        return call.copy(
            callee = call.callee.copy(name = operation.target, enclosingClass = owner),
            failureReason = PARTIAL_APPROXIMATION,
        )
    }

    fun isNativeOwnPropertyCall(state: TsState, receiver: UExpr<*>, method: String): Boolean {
        if (Operation.entries.none { it.member == method }) return false
        return nativeOwner(state, receiver, method) != null
    }

    private fun nativeOwner(state: TsState, receiver: UExpr<*>?, method: String): EtsClassSignature? {
        val reference = receiver as? UConcreteHeapRef ?: return null
        val owner = state.ctx.classConstructorSignature(reference) ?: return null
        if (owner != EtsHierarchy.OBJECT_CLASS.signature) return null

        val written = state.memory.read(state.ctx.writtenPropertyLValue(reference, method))
        val deleted = state.memory.read(state.ctx.deletedFieldLValue(reference, method))
        return owner.takeIf { written.isFalse && deleted.isFalse }
    }

    private class OwnPropertyModel(private val operation: Operation) : TsUnknownCallModel {
        override val id = "ts.object.${operation.member}"
        override val target = TsUnknownCallTarget(methodName = operation.target, failureReason = PARTIAL_APPROXIMATION)

        override fun apply(state: TsState, call: TsUnknownCall): TsUnknownCallModelExecution? = with(state.ctx) {
            val argument = call.arguments.getOrNull(0)
            val input = if (argument == null) mkUndefinedValue() else argument.resolved ?: return null
            val successors = mutableListOf<TsUnknownCallModelSuccessor>()
            val (reference, referenceKind) = state.extractValue(input, addressSort, ::getIntermediateRefLValue)

            if (reference != null && !referenceKind.isFalse) {
                val nullish = mkOr(mkHeapRefEq(reference, mkUndefinedValue()), mkHeapRefEq(reference, mkTsNullValue()))
                val exceptionGuard = mkAnd(referenceKind, nullish)
                if (!exceptionGuard.isFalse) {
                    successors += TsUnknownCallModelSuccessor(
                        guard = exceptionGuard,
                        completion = TsUnknownCallModelCompletion.Exceptional {
                            memory.allocConcrete(TS_TYPE_ERROR_TYPE) to TS_TYPE_ERROR_TYPE
                        },
                    )
                }

                val normalGuard = mkAnd(referenceKind, mkNot(nullish))
                val normal = state.planReference(operation, call, reference)
                if (normal != null && !normalGuard.isFalse) {
                    successors += TsUnknownCallModelSuccessor(guard = normalGuard, completion = normal)
                }
            }

            val primitiveGuard = mkNot(referenceKind)
            val primitive = state.planEmptyObject(operation, call)
            if (primitive != null && !primitiveGuard.isFalse) {
                successors += TsUnknownCallModelSuccessor(guard = primitiveGuard, completion = primitive)
            }

            if (successors.isEmpty()) return null
            val remaining = mkNot(mkOr(successors.map { it.guard }))
            TsUnknownCallModelExecution(successors, residualGuard = remaining.takeUnless { it.isFalse })
        }
    }

    private fun TsState.planEmptyObject(
        operation: Operation,
        call: TsUnknownCall,
    ): TsUnknownCallModelCompletion.Normal? {
        if (operation != Operation.HAS_OWN) return arrayResult(operation, emptyList())
        val key = knownKey(call)
        if (key == null) return null
        return TsUnknownCallModelCompletion.Normal { ctx.falseExpr }
    }

    private fun TsState.planReference(
        operation: Operation,
        call: TsUnknownCall,
        reference: UHeapRef,
    ): TsUnknownCallModelCompletion.Normal? = with(ctx) {
        if (reference !is UConcreteHeapRef || !isAllocatedConcreteHeapRef(reference)) return null
        if (operation == Operation.HAS_OWN) {
            val str = getStringConstantValue(reference)
            val runtimeType = memory.typeStreamOf(reference).singleOrNull()
            val key = knownKey(call) ?: return null
            val result = when {
                str != null -> mkBool(key == "length" || arrayIndex(key)?.let { it < str.length } == true)
                runtimeType is EtsArrayType -> arrayHasOwn(reference, runtimeType, key)
                else -> literalHasOwn(reference, key)
            } ?: return null

            return TsUnknownCallModelCompletion.Normal { result }
        }

        val properties = enumerableProperties(reference) ?: return null
        arrayResult(operation, properties)
    }

    /** Data-only sources have no getters that could change subsequent reads during a copy. */
    fun snapshotForCopy(state: TsState, reference: UConcreteHeapRef): Map<String, TsUnresolvedValue>? = with(state) {
        val properties = enumerableProperties(reference) ?: return null
        properties.associate { it.key to it.value(this) }
    }

    private fun TsState.enumerableProperties(reference: UConcreteHeapRef): List<Property>? {
        val string = ctx.getStringConstantValue(reference)
        if (string != null) return stringProperties(string)

        val type = memory.typeStreamOf(reference).singleOrNull()
        return if (type is EtsArrayType) arrayProperties(reference, type) else literalProperties(reference)
    }

    private fun TsState.knownKey(call: TsUnknownCall): String? = with(ctx) {
        val argument = call.arguments.getOrNull(1) ?: return "undefined"
        val key = argument.resolved ?: return null
        when {
            key == mkUndefinedValue() -> "undefined"
            key == mkTsNullValue() -> "null"
            key is KFp64Value -> key.value.toEcmaScriptString()
            key == trueExpr -> "true"
            key == falseExpr -> "false"
            key is UConcreteHeapRef -> getStringConstantValue(key)
            else -> null
        }
    }

    private data class Property(val key: String, val value: TsState.() -> TsUnresolvedValue)

    private fun stringProperties(string: String): List<Property>? {
        if (string.length > SOURCE_ARRAY_MODEL_CAPACITY) return null
        return string.mapIndexed { index, codeUnit ->
            Property(index.toString()) { snapshot(mkInitializedStringConstant(codeUnit.toString())) }
        }
    }

    private fun TsState.arrayHasOwn(array: UConcreteHeapRef, type: EtsArrayType, key: String): UBoolExpr? = with(ctx) {
        if (key == "length") return trueExpr
        if (key in writtenNames(array)) return mkNot(memory.read(deletedFieldLValue(array, key)))
        val index = arrayIndex(key) ?: return falseExpr
        if (index > Int.MAX_VALUE) return null

        val position = mkBv(index.toInt())
        val length = memory.read(mkArrayLengthLValue(array, type))
        val inRange = mkBvSignedLessExpr(position, length)
        val supportedPresence = arraySlotPresence(array, type, position) ?: return null
        mkAnd(inRange, supportedPresence)
    }

    private fun TsState.arrayProperties(array: UConcreteHeapRef, type: EtsArrayType): List<Property>? = with(ctx) {
        if (writtenNames(array).isNotEmpty()) return null
        val length = memory.read(mkArrayLengthLValue(array, type)) as? KBitVec32Value ?: return null
        if (length.numberValue !in 0..SOURCE_ARRAY_MODEL_CAPACITY) return null

        val properties = mutableListOf<Property>()
        for (index in 0 until length.numberValue) {
            val position = mkBv(index)
            val present = arraySlotPresence(array, type, position) ?: return null
            if (present.isFalse) continue
            if (!present.isTrue) return null

            properties += Property(index.toString()) {
                if (typeToSort(type.componentType) == unresolvedSort) {
                    readUnresolvedArrayElement(memory, array, position)
                } else {
                    readTypedArrayElement(array, position, type).unresolvedValue
                }
            }
        }
        properties
    }

    private fun TsState.arraySlotPresence(
        array: UConcreteHeapRef,
        type: EtsArrayType,
        position: UExpr<TsSizeSort>,
    ): UBoolExpr? = knownArrayIndexPresence(array, position) ?: ctx.trueExpr.takeIf { hasDenseArrayShape(array, type) }

    private fun TsState.literalHasOwn(reference: UConcreteHeapRef, key: String): UBoolExpr? = with(ctx) {
        val names = literalWrittenNames(reference) ?: return null
        if (key !in names) return falseExpr
        mkNot(memory.read(deletedFieldLValue(reference, key)))
    }

    private fun TsState.literalProperties(reference: UConcreteHeapRef): List<Property>? = with(ctx) {
        val names = literalWrittenNames(reference) ?: return null
        val presentNames = mutableListOf<String>()
        for (name in names) {
            val deleted = memory.read(deletedFieldLValue(reference, name))
            if (deleted.isTrue) continue
            // A reinserted string key's order depends on its last insertion, not its first write.
            val orderIsUnknown = arrayIndex(name) == null && !hasPreviousPropertyDeletion(reference, name).isFalse
            if (!deleted.isFalse || orderIsUnknown) {
                return null
            }
            presentNames += name
        }
        val ordered = presentNames.sortedBy { name -> arrayIndex(name) ?: Long.MAX_VALUE }
        ordered.map { name ->
            val storage = writtenObjectLiteralFieldSorts[reference to name] ?: return null
            val sort = if (storage == unresolvedSort) addressSort else storage
            val value = memory.read(mkFieldLValue(sort, reference, name))
            Property(name) { snapshot(value) }
        }
    }

    private fun TsState.literalWrittenNames(reference: UConcreteHeapRef): List<String>? {
        if (mayHaveUnknownOwnProperties(reference)) return null

        val type = memory.typeStreamOf(reference).singleOrNull() as? EtsClassType ?: return null
        val clazz = ctx.scene.projectClasses.singleOrNull { it.signature == type.signature } ?: return null
        if (clazz.category != EtsClassCategory.OBJECT) return null
        val hasNonDataMembers = clazz.methods.any { it.name !in setOf(CONSTRUCTOR_NAME, INSTANCE_INIT_METHOD_NAME) } ||
            clazz.fields.any { it.name == "%computed" || it.name.startsWith("Symbol.") }
        if (hasNonDataMembers) return null

        val names = writtenNames(reference)
        val incomplete = clazz.fields.any { it.name !in names }
        if (incomplete || PROTOTYPE_PROPERTY_NAME in names || names.size > SOURCE_ARRAY_MODEL_CAPACITY) return null
        return names
    }

    private fun TsState.writtenNames(reference: UConcreteHeapRef): List<String> =
        writtenConcreteFields.asSequence().filter { it.first == reference }.map { it.second }.toList()

    private fun arrayIndex(key: String): Long? {
        val numeric = key.toLongOrNull() ?: return null
        val isArrayIndex = numeric in 0 until UInt.MAX_VALUE.toLong() && numeric.toString() == key
        return numeric.takeIf { isArrayIndex }
    }

    private fun arrayResult(operation: Operation, properties: List<Property>): TsUnknownCallModelCompletion.Normal =
        TsUnknownCallModelCompletion.Normal {
            val elements = properties.map { property ->
                when (operation) {
                    Operation.KEYS -> snapshot(mkInitializedStringConstant(property.key))
                    Operation.VALUES -> property.value(this)
                    Operation.ENTRIES -> {
                        val key = snapshot(mkInitializedStringConstant(property.key))
                        val pair = allocateArray(listOf(key, property.value(this)))
                        snapshot(pair)
                    }
                    Operation.HAS_OWN -> error("hasOwn does not return an array")
                }
            }
            allocateArray(elements)
        }

    private fun TsState.snapshot(value: UExpr<*>): TsUnresolvedValue = with(ctx) {
        val (bool, boolKind) = extractValue(value, boolSort, ::getIntermediateBoolLValue)
        val (fp, fpKind) = extractValue(value, fp64Sort, ::getIntermediateFpLValue)
        val (ref, refKind) = extractValue(value, addressSort, ::getIntermediateRefLValue)
        TsUnresolvedValue(
            boolValue = bool ?: falseExpr,
            fpValue = fp ?: mkFp64(0.0),
            refValue = ref ?: mkUndefinedValue(),
            type = EtsFakeType(boolKind, fpKind, refKind),
        )
    }

    private fun TsState.allocateArray(elements: List<TsUnresolvedValue>): UConcreteHeapRef = with(ctx) {
        val type = EtsArrayType(EtsUnknownType, dimensions = 1)
        val result = memory.allocConcrete(type)
        val boolType = EtsArrayType(EtsBooleanType, dimensions = 1)
        val fpType = EtsArrayType(EtsNumberType, dimensions = 1)
        memory.initializeArray(result, type, addressSort, sizeSort, elements.asSequence().map { it.refValue })
        memory.initializeArray(result, boolType, boolSort, sizeSort, elements.asSequence().map { it.boolValue })
        memory.initializeArray(result, fpType, fp64Sort, sizeSort, elements.asSequence().map { it.fpValue })
        initializeArrayKind(result, TsUnresolvedArrayKind.BOOLEAN, elements.map { it.type.boolTypeExpr })
        initializeArrayKind(result, TsUnresolvedArrayKind.NUMBER, elements.map { it.type.fpTypeExpr })
        markDenseArrayOwnSlots(array = result, length = mkBv(elements.size), capacity = elements.size)
        result
    }
}
