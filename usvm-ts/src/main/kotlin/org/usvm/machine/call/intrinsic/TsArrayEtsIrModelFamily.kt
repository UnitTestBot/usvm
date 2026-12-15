package org.usvm.machine.call.intrinsic

import io.ksmt.expr.KBitVec32Value
import io.ksmt.utils.asExpr
import io.ksmt.utils.cast
import org.jacodb.ets.model.EtsAnyType
import org.jacodb.ets.model.EtsArrayType
import org.jacodb.ets.model.EtsFunctionType
import org.jacodb.ets.model.EtsLocal
import org.jacodb.ets.model.EtsNumberType
import org.jacodb.ets.model.EtsUnknownType
import org.usvm.UConcreteHeapRef
import org.usvm.UExpr
import org.usvm.api.initializeArray
import org.usvm.api.initializeArrayLength
import org.usvm.api.typeStreamOf
import org.usvm.isAllocatedConcreteHeapRef
import org.usvm.isFalse
import org.usvm.isTrue
import org.usvm.machine.call.TsEtsIrUnknownCallModel
import org.usvm.machine.call.TsEtsIrUnknownCallModelArtifact
import org.usvm.machine.call.TsEtsIrUnknownCallModelDomainGuard
import org.usvm.machine.call.TsEtsIrUnknownCallModelInputAdapter
import org.usvm.machine.call.TsResidualCallPolicy
import org.usvm.machine.call.TsUnknownCall
import org.usvm.machine.call.TsUnknownCallFailureReason
import org.usvm.machine.call.TsUnknownCallModel
import org.usvm.machine.call.TsUnknownCallModelCompletion
import org.usvm.machine.call.TsUnknownCallModelExecution
import org.usvm.machine.call.TsUnknownCallModelSuccessor
import org.usvm.machine.call.TsUnknownCallTarget
import org.usvm.machine.call.loadBundledEtsIrUnknownCallModelArtifact
import org.usvm.machine.call.resolvedInstanceInputs
import org.usvm.machine.expr.mkFpToUint32AfterValidation
import org.usvm.machine.expr.mkValidArrayLength
import org.usvm.machine.state.TsState
import org.usvm.machine.types.TsUnresolvedArrayKind
import org.usvm.sizeSort
import org.usvm.types.singleOrNull
import org.usvm.util.arrayStorageType
import org.usvm.util.componentType
import org.usvm.util.hasDenseArrayShape
import org.usvm.util.initializeArrayKind
import org.usvm.util.isUnmodifiedDenseInputArray
import org.usvm.util.knownArrayIndexPresence
import org.usvm.util.mkArrayLengthLValue

/** Built-in Array algorithms implemented by ordinary TypeScript bodies. */
internal object TsArrayEtsIrModelFamily : TsBuiltInUnknownCallModelFamily {
    private const val CLASS_NAME = "ArrayModels"
    private const val PRIMITIVES_CLASS_NAME = "ArrayModelPrimitives"
    private const val RESOURCE_NAME = "/org/usvm/machine/call/models/ArrayModels.ts"
    private const val MAX_SOURCE_ARRAY_LENGTH = 16
    private const val MAX_VARIADIC_ARGUMENTS = 3
    private const val MAX_FILL_ARGUMENTS = 3

    private val baseArtifact by lazy {
        loadBundledEtsIrUnknownCallModelArtifact(
            resourceName = RESOURCE_NAME,
            sourceFileName = "ArrayModels.ts",
            entryPointClassName = CLASS_NAME,
            entryPointMethodName = "pop",
        )
    }

    private val sourceModelIds by lazy {
        models.filterIsInstance<TsEtsIrUnknownCallModel>().map { model -> model.id }.toSet()
    }

    private val primitiveClassSignature by lazy {
        baseArtifact.file.allClasses.single { it.name == PRIMITIVES_CLASS_NAME }.signature
    }

    private val arrayDomain = TsEtsIrUnknownCallModelDomainGuard { state, call, inputs ->
        with(state.ctx) {
            val receiver = inputs.firstOrNull()
            val staticType = call.receiver?.source?.type
            if (staticType == null || receiver?.sort != addressSort) {
                falseExpr
            } else {
                val array = receiver.asExpr(addressSort)
                val receiverType = state.arrayStorageType(array, staticType) as? EtsArrayType
                    ?: return@TsEtsIrUnknownCallModelDomainGuard falseExpr
                val searchElement = inputs.getOrNull(1)
                val searchRef = searchElement
                    ?.takeIf { it.sort == addressSort }
                    ?.asExpr(addressSort)
                val hasUnsupportedArrayShape = array.hasFakeValueBranch() || receiverType.dimensions != 1 ||
                    searchRef?.hasFakeValueBranch() == true
                if (hasUnsupportedArrayShape) {
                    falseExpr
                } else {
                    val elementSort = typeToSort(receiverType.componentType)
                    val hasNoMissingSlots = array is UConcreteHeapRef &&
                        state.hasDenseArrayShape(array, receiverType)
                    val excludesMissingSlot = when {
                        searchElement == mkUndefinedValue() &&
                            (
                                call.callee.name in setOf("indexOf", "lastIndexOf") ||
                                    elementSort == fp64Sort || elementSort == boolSort
                                ) -> mkBool(hasNoMissingSlots)

                        elementSort == fp64Sort && searchElement?.sort == fp64Sort -> {
                            val searchNumber = searchElement.asExpr(fp64Sort)
                            val zero = mkFp64(0.0)

                            mkOr(mkBool(hasNoMissingSlots), mkNot(mkFpEqualExpr(searchNumber, zero)))
                        }

                        elementSort == boolSort && searchElement?.sort == boolSort -> {
                            mkOr(mkBool(hasNoMissingSlots), searchElement.asExpr(boolSort))
                        }

                        else -> trueExpr
                    }

                    mkAnd(
                        state.memory.types.evalIsSubtype(array, receiverType),
                        excludesMissingSlot,
                    )
                }
            }
        }
    }

    private val receiverOnlyAdapter = TsEtsIrUnknownCallModelInputAdapter { _, call ->
        call.resolvedInstanceInputs(maxArgumentCount = 0)
    }

    private val pushDomain = TsEtsIrUnknownCallModelDomainGuard { state, call, inputs ->
        val (array, arrayType) = state.concreteArray(call, inputs)
            ?: return@TsEtsIrUnknownCallModelDomainGuard state.ctx.falseExpr
        val arguments = call.arguments.map { argument ->
            argument.resolved ?: return@TsEtsIrUnknownCallModelDomainGuard state.ctx.falseExpr
        }
        state.boundedArrayGuard(array, arrayType, maximumLength = MAX_SOURCE_ARRAY_LENGTH - arguments.size)
    }

    private val fillDomain = TsEtsIrUnknownCallModelDomainGuard { state, call, inputs ->
        val (array, arrayType) = state.concreteArray(call, inputs)
            ?: return@TsEtsIrUnknownCallModelDomainGuard state.ctx.falseExpr
        val fillsWholeArray = call.arguments.size == 1
        val hasKnownSlotValues = fillsWholeArray || state.isUnmodifiedDenseInputArray(array, arrayType)
        if (!hasKnownSlotValues) {
            return@TsEtsIrUnknownCallModelDomainGuard state.ctx.falseExpr
        }

        state.boundedArrayGuard(array, arrayType, maximumLength = MAX_SOURCE_ARRAY_LENGTH)
    }

    private val denseReceiverDomain = TsEtsIrUnknownCallModelDomainGuard { state, call, inputs ->
        val (array, arrayType) = state.concreteArray(call, inputs)
            ?: return@TsEtsIrUnknownCallModelDomainGuard state.ctx.falseExpr
        if (!state.hasDenseArrayShape(array, arrayType)) {
            return@TsEtsIrUnknownCallModelDomainGuard state.ctx.falseExpr
        }

        state.boundedArrayGuard(array, arrayType, maximumLength = MAX_SOURCE_ARRAY_LENGTH)
    }

    private val concatAdapter = TsEtsIrUnknownCallModelInputAdapter { state, call ->
        val receiver = call.receiver?.resolved ?: return@TsEtsIrUnknownCallModelInputAdapter null
        val argument = call.arguments.singleOrNull()?.resolved as? UConcreteHeapRef
            ?: return@TsEtsIrUnknownCallModelInputAdapter null

        val other = state.concatArgument(argument) ?: return@TsEtsIrUnknownCallModelInputAdapter null
        listOf(receiver, other)
    }

    // An iterator may box an array reference. Pass its proven payload to the guard and the body.
    private fun TsState.concatArgument(argument: UConcreteHeapRef): UConcreteHeapRef? = with(ctx) {
        if (!argument.isFakeObject()) return argument

        val kind = argument.getFakeType(memory)
        val definiteReference = kind.refTypeExpr.isTrue && kind.boolTypeExpr.isFalse && kind.fpTypeExpr.isFalse
        if (!definiteReference) return null

        val payload = argument.extractRef(memory) as? UConcreteHeapRef ?: return null
        if (payload.isFakeObject()) return null
        payload
    }

    // The source model writes every slot. Copying a hole would create an own undefined property.
    private fun TsState.isDenseLocalArray(
        array: UConcreteHeapRef,
        type: EtsArrayType,
        requireEmpty: Boolean = false,
    ): Boolean {
        if (!isAllocatedConcreteHeapRef(array) || array !in knownArrayPropertyPresence) return false
        val hasNamedMutation = array in unsupportedIteratorArrays || writtenConcreteFields.any { it.first == array }
        if (hasNamedMutation) return false

        val runtimeType = memory.typeStreamOf(array).singleOrNull()
        if (runtimeType != type) return false

        val length = memory.read(mkArrayLengthLValue(array, type)) as? KBitVec32Value ?: return false
        val size = length.intValue
        if (size !in 0..MAX_SOURCE_ARRAY_LENGTH) return false
        if (requireEmpty) return size == 0

        return (0 until size).all { index ->
            knownArrayIndexPresence(array, ctx.mkBv(index))?.isTrue == true
        }
    }

    private val concatDomain = TsEtsIrUnknownCallModelDomainGuard { state, call, inputs ->
        val (array, arrayType) = state.concreteArray(call, inputs)
            ?: return@TsEtsIrUnknownCallModelDomainGuard state.ctx.falseExpr
        val other = inputs.getOrNull(1) as? UConcreteHeapRef
            ?: return@TsEtsIrUnknownCallModelDomainGuard state.ctx.falseExpr
        val otherStaticType = call.arguments.singleOrNull()?.source?.type
            ?: return@TsEtsIrUnknownCallModelDomainGuard state.ctx.falseExpr
        val otherType = state.arrayStorageType(other, otherStaticType) as? EtsArrayType
            ?: return@TsEtsIrUnknownCallModelDomainGuard state.ctx.falseExpr

        val denseInputs = arrayType == otherType &&
            state.isUnmodifiedDenseInputArray(array, arrayType) &&
            state.isUnmodifiedDenseInputArray(other, otherType)

        // ArrayModels.concat copies one element at a time, so an untyped accumulator can box numbers.
        val compatibleReceiver = arrayType.elementType == EtsNumberType || arrayType.elementType == EtsUnknownType
        val untypedSource = otherType.elementType == EtsUnknownType
        val compatibleSource = otherType.dimensions == 1 && (otherType.elementType == EtsNumberType || untypedSource)
        val denseLocals = compatibleSource && compatibleReceiver && state.isDenseLocalArray(array, arrayType) &&
            state.isDenseLocalArray(other, otherType, requireEmpty = untypedSource)
        if (!denseInputs && !denseLocals) {
            return@TsEtsIrUnknownCallModelDomainGuard state.ctx.falseExpr
        }

        with(state.ctx) {
            val firstLength = state.memory.read(mkArrayLengthLValue(array, arrayType))
            val secondLength = state.memory.read(mkArrayLengthLValue(other, otherType))
            val firstIsBounded = state.boundedArrayGuard(
                array,
                arrayType,
                maximumLength = MAX_SOURCE_ARRAY_LENGTH,
            )
            val secondIsBounded = state.boundedArrayGuard(
                other,
                otherType,
                maximumLength = MAX_SOURCE_ARRAY_LENGTH,
            )
            val resultLength = mkBvAddExpr(firstLength, secondLength)
            val maximumResultLength = mkBv(MAX_SOURCE_ARRAY_LENGTH)
            val resultFits = mkBvSignedLessOrEqualExpr(resultLength, maximumResultLength)
            mkAnd(
                firstIsBounded,
                secondIsBounded,
                resultFits,
            )
        }
    }

    private val optionalFromIndexAdapter = TsEtsIrUnknownCallModelInputAdapter { state, call ->
        val inputs = call.resolvedInstanceInputs(maxArgumentCount = 2)
            ?: return@TsEtsIrUnknownCallModelInputAdapter null
        if (inputs.size < 2) {
            return@TsEtsIrUnknownCallModelInputAdapter null
        }

        val fromIndex = inputs.getOrNull(2)
        when {
            fromIndex == null || fromIndex == state.ctx.mkUndefinedValue() -> inputs.take(2) + state.ctx.mkFp64(0.0)
            fromIndex.sort == state.ctx.fp64Sort -> inputs
            else -> null
        }
    }

    private val optionalLastIndexAdapter = TsEtsIrUnknownCallModelInputAdapter { state, call ->
        val inputs = call.resolvedInstanceInputs(maxArgumentCount = 2)
            ?: return@TsEtsIrUnknownCallModelInputAdapter null
        if (inputs.size < 2) {
            return@TsEtsIrUnknownCallModelInputAdapter null
        }

        val fromIndex = inputs.getOrNull(2)
        when {
            fromIndex == null -> inputs + state.ctx.mkFpInf(signBit = false, state.ctx.fp64Sort)
            fromIndex == state.ctx.mkUndefinedValue() -> inputs.take(2) + state.ctx.mkFp64(0.0)
            fromIndex.sort == state.ctx.fp64Sort -> inputs
            else -> null
        }
    }

    private val variadicMutationAdapter = TsEtsIrUnknownCallModelInputAdapter { state, call ->
        val inputs = call.resolvedInstanceInputs(
            maxArgumentCount = call.arguments.size,
        ) ?: return@TsEtsIrUnknownCallModelInputAdapter null
        val arguments = inputs.drop(1)
        if (arguments.size > MAX_VARIADIC_ARGUMENTS) {
            return@TsEtsIrUnknownCallModelInputAdapter null
        }

        buildList {
            add(inputs.first())
            addAll(arguments)
            repeat(MAX_VARIADIC_ARGUMENTS - arguments.size) {
                add(state.ctx.mkUndefinedValue())
            }
            add(state.ctx.mkFp64(arguments.size.toDouble()))
        }
    }

    private val fillAdapter = TsEtsIrUnknownCallModelInputAdapter { state, call ->
        val inputs = call.resolvedInstanceInputs(
            maxArgumentCount = MAX_FILL_ARGUMENTS,
        ) ?: return@TsEtsIrUnknownCallModelInputAdapter null
        val arguments = inputs.drop(1)
        if (arguments.isEmpty()) {
            return@TsEtsIrUnknownCallModelInputAdapter null
        }

        val hasUnsupportedIndex = arguments.drop(1).any { value ->
            value != state.ctx.mkUndefinedValue() && value.sort != state.ctx.fp64Sort
        }
        if (hasUnsupportedIndex) {
            return@TsEtsIrUnknownCallModelInputAdapter null
        }

        val start = arguments.getOrNull(1)
            ?.takeUnless { it == state.ctx.mkUndefinedValue() }
            ?: state.ctx.mkFp64(0.0)
        val end = arguments.getOrNull(2)
            ?.takeUnless { it == state.ctx.mkUndefinedValue() }
            ?: state.ctx.mkFpInf(signBit = false, state.ctx.fp64Sort)
        listOf(inputs.first(), arguments.first(), start, end)
    }

    private val sliceAdapter = TsEtsIrUnknownCallModelInputAdapter { state, call ->
        val inputs = call.resolvedInstanceInputs(
            maxArgumentCount = 2,
        ) ?: return@TsEtsIrUnknownCallModelInputAdapter null
        val arguments = inputs.drop(1)
        val hasUnsupportedIndex = arguments.any { value ->
            value != state.ctx.mkUndefinedValue() && value.sort != state.ctx.fp64Sort
        }
        if (hasUnsupportedIndex) {
            return@TsEtsIrUnknownCallModelInputAdapter null
        }

        val start = arguments.getOrNull(0)
            ?.takeUnless { it == state.ctx.mkUndefinedValue() }
            ?: state.ctx.mkFp64(0.0)
        val end = arguments.getOrNull(1)
            ?.takeUnless { it == state.ctx.mkUndefinedValue() }
            ?: state.ctx.mkFpInf(signBit = false, state.ctx.fp64Sort)
        listOf(inputs.first(), start, end)
    }

    private val arrayConstructorAdapter = TsEtsIrUnknownCallModelInputAdapter { state, call ->
        if (!call.hasGlobalArrayConstructorShape() || call.arguments.size != 1) {
            return@TsEtsIrUnknownCallModelInputAdapter null
        }

        val length = call.arguments.single().resolved
            ?.takeIf { value -> value.sort == state.ctx.fp64Sort }
            ?: return@TsEtsIrUnknownCallModelInputAdapter null
        listOf(length)
    }

    override val models: List<TsUnknownCallModel> by lazy {
        val arrayConstructorModel = TsEtsIrUnknownCallModel(
            id = ARRAY_FROM_LENGTH_ID,
            target = TsUnknownCallTarget(
                methodName = "Array",
                failureReason = TsUnknownCallFailureReason.POINTER_TARGET_NOT_FOUND,
            ),
            artifact = artifact("fromLength"),
            inputAdapter = arrayConstructorAdapter,
            requiredModelIds = setOf(PRIMITIVE_ALLOCATE_ID),
        )

        listOf(
            arrayConstructorModel,
            sourceModel(
                id = "ts.array.join",
                methodName = "join",
                inputAdapter = TsDenseArrayModelSupport.joinAdapter,
                domainGuard = TsDenseArrayModelSupport.joinDomain,
            ),
            sourceModel(
                id = "ts.array.reduce",
                methodName = "reduce",
                inputAdapter = TsDenseArrayModelSupport.reduceAdapter,
                domainGuard = TsDenseArrayModelSupport.denseReceiverDomain,
            ),
            sourceModel(
                id = "ts.array.map",
                methodName = "map",
                inputAdapter = TsDenseArrayModelSupport.callbackAdapter,
                domainGuard = TsArraySlotPrimitives.reverseDomain,
            ),
            sourceModel(
                id = "ts.array.forEach",
                methodName = "forEach",
                inputAdapter = TsDenseArrayModelSupport.callbackAdapter,
                domainGuard = TsArraySlotPrimitives.reverseDomain,
            ),
            sourceModel(
                id = "ts.array.pop",
                methodName = "pop",
                inputAdapter = receiverOnlyAdapter,
            ),
            sourceModel(
                id = "ts.array.indexOf",
                methodName = "indexOf",
                inputAdapter = optionalFromIndexAdapter,
            ),
            sourceModel(
                id = "ts.array.includes",
                methodName = "includes",
                inputAdapter = optionalFromIndexAdapter,
            ),
            sourceModel(
                id = "ts.array.lastIndexOf",
                methodName = "lastIndexOf",
                inputAdapter = optionalLastIndexAdapter,
            ),
            sourceModel(
                id = "ts.array.push",
                methodName = "push",
                inputAdapter = variadicMutationAdapter,
                domainGuard = pushDomain,
            ),
            sourceModel(
                id = "ts.array.fill",
                methodName = "fill",
                inputAdapter = fillAdapter,
                domainGuard = fillDomain,
            ),
            sourceModel(
                id = "ts.array.reverse",
                methodName = "reverse",
                inputAdapter = receiverOnlyAdapter,
                domainGuard = TsArraySlotPrimitives.reverseDomain,
            ),
            sourceModel(
                id = "ts.array.unshift",
                methodName = "unshift",
                inputAdapter = variadicMutationAdapter,
                domainGuard = TsArraySlotPrimitives.unshiftDomain,
            ),
            sourceModel(
                id = "ts.array.slice",
                methodName = "slice",
                inputAdapter = sliceAdapter,
                domainGuard = denseReceiverDomain,
            ),
            sourceModel(
                id = "ts.array.concat",
                methodName = "concat",
                inputAdapter = concatAdapter,
                domainGuard = concatDomain,
            ),
            primitiveModel(
                methodName = "elementString",
                arity = 1,
                implementation = TsDenseArrayPrimitives::elementString,
            ),
            primitiveModel(
                methodName = "requireDense",
                arity = 1,
                implementation = TsDenseArrayPrimitives::requireDense,
                unsupportedCallPolicy = TsResidualCallPolicy.STOP_PATH,
            ),
            primitiveModel(
                methodName = "prepareOwnSlots",
                arity = 1,
                implementation = TsArraySlotPrimitives::prepareOwnSlots,
            ),
            primitiveModel(
                methodName = "hasOwnSlot",
                arity = 2,
                implementation = TsArraySlotPrimitives::hasOwnSlot,
            ),
            primitiveModel(
                methodName = "grow",
                arity = 2,
                implementation = ::growArray,
            ),
            primitiveModel(
                methodName = "allocate",
                arity = 1,
                implementation = ::allocateArray,
            ),
            primitiveModel(
                methodName = "allocateLike",
                arity = 2,
                implementation = ::allocateArrayLike,
            ),
        )
    }

    private fun sourceModel(
        id: String,
        methodName: String,
        inputAdapter: TsEtsIrUnknownCallModelInputAdapter = TsEtsIrUnknownCallModelInputAdapter.IDENTITY,
        domainGuard: TsEtsIrUnknownCallModelDomainGuard = arrayDomain,
    ): TsUnknownCallModel {
        val target = TsUnknownCallTarget(
            methodName = methodName,
            enclosingClassName = "Array".takeUnless { methodName == "pop" },
            failureReason = TsUnknownCallFailureReason.PARTIAL_APPROXIMATION,
        )

        return TsEtsIrUnknownCallModel(
            id = id,
            target = target,
            artifact = artifact(methodName),
            domainGuard = domainGuard,
            inputAdapter = inputAdapter,
            requiredModelIds = buildSet {
                if (methodName in setOf("reverse", "unshift", "map", "forEach")) {
                    add("ts.array.primitive.prepareOwnSlots")
                    add("ts.array.primitive.hasOwnSlot")
                }
                if (methodName == "join") {
                    add("ts.array.primitive.elementString")
                    add(TsNumericIntrinsicModelFamily.NUMBER_IS_SAFE_INTEGER_ID)
                    add(MATH_FLOOR_MODEL_ID)
                }
                if (methodName == "reduce") {
                    add("ts.array.primitive.requireDense")
                    add("ts.typeError.constructor")
                }
                if (methodName in setOf("indexOf", "includes", "lastIndexOf", "fill", "reverse", "slice")) {
                    add(MATH_FLOOR_MODEL_ID)
                }
                if (methodName in setOf("push", "unshift")) {
                    add(PRIMITIVE_GROW_ID)
                }
                if (methodName == "map") {
                    add(PRIMITIVE_ALLOCATE_ID)
                }
                if (methodName in setOf("slice", "concat")) {
                    add(PRIMITIVE_ALLOCATE_LIKE_ID)
                }
            },
        )
    }

    private fun artifact(methodName: String): TsEtsIrUnknownCallModelArtifact {
        val artifact = baseArtifact
        val entryPoint = artifact.file.allClasses
            .single { it.name == CLASS_NAME }
            .methods
            .single { it.name == methodName }

        return artifact.copy(entryPoint = entryPoint)
    }

    private fun primitiveModel(
        methodName: String,
        arity: Int,
        implementation: (TsState, List<UExpr<*>>) -> TsUnknownCallModelExecution?,
        unsupportedCallPolicy: TsResidualCallPolicy? = null,
    ): TsUnknownCallModel = TsPrimitiveUnknownCallModel(
        idPrefix = "ts.array.primitive",
        methodName = methodName,
        enclosingClassName = PRIMITIVES_CLASS_NAME,
        arity = arity,
        helperClassSignature = { primitiveClassSignature },
        sourceClassSignature = { baseArtifact.entryPoint.signature.enclosingClass },
        owningModelIds = { sourceModelIds },
        implementation = implementation,
        unsupportedCallPolicy = unsupportedCallPolicy,
    )

    private fun growArray(
        state: TsState,
        inputs: List<UExpr<*>>,
    ): TsUnknownCallModelExecution? = with(state.ctx) {
        val receiver = inputs.getOrNull(0) as? UConcreteHeapRef ?: return null
        val fpLength = inputs.getOrNull(1)?.takeIf { it.sort == fp64Sort }?.asExpr(fp64Sort) ?: return null
        val arrayType = state.arrayStorageType(
            receiver,
            EtsArrayType(EtsUnknownType, dimensions = 1),
        ) as? EtsArrayType ?: return null
        val length = mkFpToBvExpr(
            roundingMode = fpRoundingModeSortDefaultValue(),
            value = fpLength,
            bvSize = sizeSort.sizeBits.toInt(),
            isSigned = true,
        ).asExpr(sizeSort)
        val roundTrip = mkBvToFpExpr(
            sort = fp64Sort,
            roundingMode = fpRoundingModeSortDefaultValue(),
            value = length.cast(),
            signed = true,
        )
        val receiverMatchesType = state.memory.types.evalIsSubtype(receiver, arrayType)
        val minimumLength = mkBv(0)
        val maximumLength = mkBv(MAX_SOURCE_ARRAY_LENGTH)
        val guard = mkAnd(
            receiverMatchesType,
            mkFpEqualExpr(roundTrip, fpLength),
            mkBvSignedGreaterOrEqualExpr(length, minimumLength),
            mkBvSignedLessOrEqualExpr(length, maximumLength),
        )
        val successor = TsUnknownCallModelSuccessor(
            guard = guard,
            completion = TsUnknownCallModelCompletion.Normal {
                memory.write(
                    mkArrayLengthLValue(receiver, arrayType),
                    length,
                    guard = trueExpr,
                )
                mkUndefinedValue()
            },
        )

        TsUnknownCallModelExecution(
            successors = listOf(successor),
            residualGuard = guard.takeUnless { it == trueExpr }?.let(::mkNot),
        )
    }

    private fun allocateArray(
        state: TsState,
        inputs: List<UExpr<*>>,
    ): TsUnknownCallModelExecution? = with(state.ctx) {
        val fpLength = inputs.singleOrNull()
            ?.takeIf { value -> value.sort == fp64Sort }
            ?.asExpr(fp64Sort)
            ?: return null
        val validLength = mkValidArrayLength(fpLength)
        val maximumLength = mkFp64(MAX_SOURCE_ARRAY_LENGTH.toDouble())
        val withinModelCapacity = mkFpLessOrEqualExpr(
            fpLength,
            maximumLength,
        )
        val supportedLength = mkAnd(validLength, withinModelCapacity)
        val length = mkFpToUint32AfterValidation(fpLength, validLength).asExpr(sizeSort)
        val arrayType = EtsArrayType(EtsUnknownType, dimensions = 1)

        // The model covers only valid, bounded one-number lengths. All other inputs remain residual.
        val validSuccessor = TsUnknownCallModelSuccessor(
            guard = supportedLength,
            completion = TsUnknownCallModelCompletion.Normal {
                val descriptor = arrayDescriptorOf(arrayType)
                val result = memory.allocConcrete(arrayType)
                val undefinedSlots = List(MAX_SOURCE_ARRAY_LENGTH) { mkUndefinedValue() }
                memory.initializeArray(
                    arrayHeapRef = result,
                    type = descriptor,
                    sort = addressSort,
                    sizeSort = sizeSort,
                    contents = undefinedSlots.asSequence(),
                )
                TsUnresolvedArrayKind.entries.forEach { kind ->
                    initializeArrayKind(
                        array = result,
                        kind = kind,
                        values = List(MAX_SOURCE_ARRAY_LENGTH) { falseExpr },
                    )
                }
                memory.initializeArrayLength(
                    arrayHeapRef = result,
                    type = descriptor,
                    sizeSort = sizeSort,
                    count = length,
                )
                // Fresh allocations have known holes until the source algorithm writes each own slot.
                knownArrayPropertyPresence += result
                result
            },
        )
        TsUnknownCallModelExecution(
            successors = listOf(validSuccessor),
            residualGuard = mkNot(supportedLength),
        )
    }

    private fun allocateArrayLike(
        state: TsState,
        inputs: List<UExpr<*>>,
    ): TsUnknownCallModelExecution? = with(state.ctx) {
        val receiver = inputs.getOrNull(0) as? UConcreteHeapRef ?: return null
        val fpLength = inputs.getOrNull(1)?.takeIf { it.sort == fp64Sort }?.asExpr(fp64Sort) ?: return null
        val arrayType = state.arrayStorageType(
            receiver,
            EtsArrayType(EtsUnknownType, dimensions = 1),
        ) as? EtsArrayType ?: return null
        val length = mkFpToBvExpr(
            roundingMode = fpRoundingModeSortDefaultValue(),
            value = fpLength,
            bvSize = sizeSort.sizeBits.toInt(),
            isSigned = true,
        ).asExpr(sizeSort)
        val receiverMatchesType = state.memory.types.evalIsSubtype(receiver, arrayType)
        val minimumLength = mkBv(0)
        val maximumLength = mkBv(MAX_SOURCE_ARRAY_LENGTH)
        val guard = mkAnd(
            receiverMatchesType,
            mkBvSignedGreaterOrEqualExpr(length, minimumLength),
            mkBvSignedLessOrEqualExpr(length, maximumLength),
        )
        val successor = TsUnknownCallModelSuccessor(
            guard = guard,
            completion = TsUnknownCallModelCompletion.Normal {
                val descriptor = arrayDescriptorOf(arrayType)
                val result = memory.allocConcrete(arrayType)
                memory.initializeArrayLength(
                    arrayHeapRef = result,
                    type = descriptor,
                    sizeSort = sizeSort,
                    count = length,
                )
                // Like allocate(), this starts with holes. Writes in slice and concat establish presence.
                knownArrayPropertyPresence += result
                result
            },
        )

        TsUnknownCallModelExecution(
            successors = listOf(successor),
            residualGuard = guard.takeUnless { it == trueExpr }?.let(::mkNot),
        )
    }

    private fun TsUnknownCall.hasGlobalArrayConstructorShape(): Boolean {
        val owner = receiver?.source as? EtsLocal ?: return false
        val ownerSignature = (owner.type as? EtsFunctionType)?.signature ?: return false
        val ownerParameter = ownerSignature.parameters.singleOrNull() ?: return false
        val ownerReturnType = ownerSignature.returnType as? EtsArrayType ?: return false
        val callReturnType = resultType as? EtsArrayType ?: return false
        val signatureFile = ownerSignature.enclosingClass.file

        return owner.name == "Array" &&
            signatureFile.projectName == UNKNOWN_SIGNATURE_COMPONENT &&
            signatureFile.fileName == UNKNOWN_SIGNATURE_COMPONENT &&
            ownerSignature.name.isEmpty() &&
            ownerParameter.type == EtsNumberType &&
            ownerParameter.isOptional &&
            !ownerParameter.isRest &&
            ownerReturnType.elementType == EtsAnyType &&
            ownerReturnType.dimensions == 1 &&
            callReturnType.elementType == EtsAnyType &&
            callReturnType.dimensions == 1
    }

    private const val MATH_FLOOR_MODEL_ID = "ts.math.floor"
    private const val ARRAY_FROM_LENGTH_ID = "ts.array.fromLength"
    private const val PRIMITIVE_GROW_ID = "ts.array.primitive.grow"
    private const val PRIMITIVE_ALLOCATE_ID = "ts.array.primitive.allocate"
    private const val PRIMITIVE_ALLOCATE_LIKE_ID = "ts.array.primitive.allocateLike"
    private const val UNKNOWN_SIGNATURE_COMPONENT = "%unk"
}
