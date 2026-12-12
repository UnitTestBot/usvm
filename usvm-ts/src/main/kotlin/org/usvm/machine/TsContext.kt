package org.usvm.machine

import io.ksmt.sort.KBvSort
import io.ksmt.sort.KFp64Sort
import io.ksmt.utils.asExpr
import org.jacodb.ets.model.EtsAliasType
import org.jacodb.ets.model.EtsAnyType
import org.jacodb.ets.model.EtsArrayType
import org.jacodb.ets.model.EtsBigIntType
import org.jacodb.ets.model.EtsBooleanLiteralType
import org.jacodb.ets.model.EtsBooleanType
import org.jacodb.ets.model.EtsClass
import org.jacodb.ets.model.EtsClassSignature
import org.jacodb.ets.model.EtsEnumValueType
import org.jacodb.ets.model.EtsGenericType
import org.jacodb.ets.model.EtsIntersectionType
import org.jacodb.ets.model.EtsLexicalEnvType
import org.jacodb.ets.model.EtsLocal
import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsNullType
import org.jacodb.ets.model.EtsNumberLiteralType
import org.jacodb.ets.model.EtsNumberType
import org.jacodb.ets.model.EtsParameterRef
import org.jacodb.ets.model.EtsRawType
import org.jacodb.ets.model.EtsRefType
import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.model.EtsStringLiteralType
import org.jacodb.ets.model.EtsStringType
import org.jacodb.ets.model.EtsThis
import org.jacodb.ets.model.EtsType
import org.jacodb.ets.model.EtsUndefinedType
import org.jacodb.ets.model.EtsUnionType
import org.jacodb.ets.model.EtsUnknownType
import org.jacodb.ets.model.EtsValue
import org.jacodb.ets.model.EtsVoidType
import org.usvm.UAddressSort
import org.usvm.UBoolExpr
import org.usvm.UBoolSort
import org.usvm.UBv32Sort
import org.usvm.UConcreteHeapRef
import org.usvm.UContext
import org.usvm.UExpr
import org.usvm.UHeapRef
import org.usvm.UIteExpr
import org.usvm.USort
import org.usvm.api.allocateConcreteRef
import org.usvm.api.allocateStaticRef
import org.usvm.api.typeStreamOf
import org.usvm.collection.field.UFieldLValue
import org.usvm.isTrue
import org.usvm.machine.expr.BIGINT_BITS
import org.usvm.machine.expr.PrimitiveConverter
import org.usvm.machine.expr.TsUndefinedSort
import org.usvm.machine.expr.TsUnresolvedSort
import org.usvm.machine.expr.TsVoidSort
import org.usvm.machine.expr.TsVoidValue
import org.usvm.machine.interpreter.TsStepScope
import org.usvm.machine.types.EtsFakeType
import org.usvm.machine.types.iteWriteIntoFakeObject
import org.usvm.memory.UReadOnlyMemory
import org.usvm.types.single
import org.usvm.uctx
import org.usvm.util.componentType
import org.usvm.util.mkFieldLValue
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.contract

typealias TsSizeSort = UBv32Sort

class TsContext(
    val scene: EtsScene,
    components: TsComponents,
    internal val applicationAndSdkClasses: List<EtsClass> = scene.projectAndSdkClasses,
    internal val dateNowMilliseconds: Double? = null,
) : UContext<TsSizeSort>(components) {
    private val applicationAndSdkClassSignatures = applicationAndSdkClasses.mapTo(hashSetOf()) { it.signature }

    internal fun isSourceModelClass(signature: EtsClassSignature): Boolean =
        signature !in applicationAndSdkClassSignatures

    val undefinedSort: TsUndefinedSort by lazy { TsUndefinedSort(this) }

    internal val bigIntSort = mkBvSort(BIGINT_BITS.toUInt())

    val unresolvedSort: TsUnresolvedSort = TsUnresolvedSort(this)

    /** Array storage for UTF-16 code units; ordinary TypeScript arrays never use this region. */
    internal val stringBackingArrayDescriptor: EtsType = EtsRawType(kind = "usvm.ts.string.backing")

    val voidSort: TsVoidSort by lazy { TsVoidSort(this) }
    val voidValue: TsVoidValue by lazy { TsVoidValue(this) }

    @Deprecated("Use mkUndefinedValue() or mkTsNullValue() instead")
    override fun mkNullRef(): Nothing {
        error("Use mkUndefinedValue() or mkTsNullValue() instead of mkNullRef() in TS context")
    }

    /**
     * In TS we treat undefined value as a null reference in other objects.
     * For real null represented in the language we create another reference.
     */
    private val undefinedValue: UHeapRef = nullRef
    fun mkUndefinedValue(): UHeapRef = undefinedValue

    private val nullValue: UConcreteHeapRef = allocateStaticRef()
    fun mkTsNullValue(): UConcreteHeapRef = nullValue

    // Keep the identity of a captured global even if the closure calls it through a temporary.
    private val converterRefs = mutableMapOf<PrimitiveConverter, UConcreteHeapRef>()

    internal fun converterRef(converter: PrimitiveConverter): UConcreteHeapRef =
        converterRefs.getOrPut(converter) { allocateStaticRef() }

    internal fun capturedConverter(value: UExpr<*>): PrimitiveConverter? =
        converterRefs.entries.firstOrNull { it.value == value }?.key

    // A mixed array already copies complete cells through its address region. BigInts use private immutable
    // payloads there so an array copy preserves every bit without extending the symbolic input kind selectors.
    private val bigIntArrayCells = mutableMapOf<UConcreteHeapRef, UExpr<KBvSort>>()

    internal fun bigIntArrayCell(value: UExpr<KBvSort>): UConcreteHeapRef =
        allocateConcreteRef().also { bigIntArrayCells[it] = value }

    internal fun bigIntArrayPayload(ref: UHeapRef): UExpr<KBvSort>? {
        if (bigIntArrayCells.isEmpty()) return null
        if (ref is UConcreteHeapRef) return bigIntArrayCells[ref]
        if (ref !is UIteExpr<*>) return null

        // Concrete addresses in the array region can be lifted to conditional branches by a symbolic read.
        val left = bigIntArrayPayload(ref.trueBranch.asExpr(addressSort))
        val right = bigIntArrayPayload(ref.falseBranch.asExpr(addressSort))
        if (left == null && right == null) return null
        if (left == null || right == null) {
            throw UnsupportedOperationException("Conditional BigInt and non-BigInt array cells require a kind split")
        }

        return mkIte(ref.condition, left, right)
    }

    // String constant caching at context level
    private val stringConstants: MutableMap<String, UConcreteHeapRef> = mutableMapOf()

    private val classConstructorRefs: MutableMap<EtsClassSignature, UConcreteHeapRef> = mutableMapOf()
    private val constructorSignatures: MutableMap<UConcreteHeapRef, EtsClassSignature> = mutableMapOf()

    fun classConstructorRef(signature: EtsClassSignature): UConcreteHeapRef =
        classConstructorRefs.getOrPut(signature) {
            allocateStaticRef().also { constructorSignatures[it] = signature }
        }

    fun classConstructorSignature(ref: UConcreteHeapRef): EtsClassSignature? = constructorSignatures[ref]

    /**
     * Reverse mapping from heap references to their original string constant values.
     * This is used during test resolution to retrieve the actual string content when
     * encountering a heap reference that represents a string constant.
     */
    private val heapRefToStringConstant: MutableMap<UConcreteHeapRef, String> = mutableMapOf()

    /**
     * Returns a heap reference for a string constant without any initialization.
     */
    fun mkStringConstantRef(value: String): UConcreteHeapRef {
        return stringConstants.getOrPut(value) {
            val ref = allocateConcreteRef()
            heapRefToStringConstant[ref] = value
            ref
        }
    }

    /**
     * Creates a fully initialized string constant in the given state.
     * This should be used when you need a complete string object with memory initialization.
     */
    fun mkStringConstant(value: String, scope: TsStepScope): UConcreteHeapRef {
        return scope.calcOnState {
            mkInitializedStringConstant(value)
        }
    }

    /**
     * Gets the original string value for a heap reference that represents a string constant.
     * Used by test resolver to retrieve string values.
     */
    fun getStringConstantValue(ref: UConcreteHeapRef): String? {
        return heapRefToStringConstant[ref]
    }

    fun getLocalIdx(local: EtsValue, method: EtsMethod): Int? =
        // Note: below, 'n' means the number of arguments
        when (local) {
            // Note: 'this' has index 0
            is EtsThis -> 0

            // Note: arguments have indices from 1 to n
            is EtsParameterRef -> local.index + 1

            // Note: locals have indices starting from (n+1)
            is EtsLocal -> method.locals.indexOfFirst { it.name == local.name }
                .takeIf { it >= 0 }
                ?.let { it + method.parameters.size + 1 }

            else -> error("Unexpected local: $local")
        }

    fun typeToSort(type: EtsType): USort = when (type) {
        EtsBigIntType -> bigIntSort
        is EtsBooleanLiteralType -> boolSort
        is EtsBooleanType -> boolSort
        is EtsNumberLiteralType -> fp64Sort
        is EtsNumberType -> fp64Sort
        is EtsStringLiteralType -> addressSort
        is EtsStringType -> addressSort
        is EtsNullType -> addressSort
        is EtsUndefinedType -> addressSort
        is EtsVoidType -> addressSort
        is EtsUnionType -> unresolvedSort
        is EtsIntersectionType -> {
            val memberSorts = type.types.map(::typeToSort)
            val commonSort = memberSorts.firstOrNull() ?: unresolvedSort
            val hasCommonSort = memberSorts.all { it == commonSort }

            if (hasCommonSort) commonSort else unresolvedSort
        }
        is EtsRefType -> addressSort
        is EtsLexicalEnvType -> addressSort
        is EtsAnyType -> unresolvedSort
        is EtsUnknownType -> unresolvedSort
        is EtsAliasType -> typeToSort(type.originalType)
        is EtsEnumValueType -> unresolvedSort

        is EtsGenericType -> {
            if (type.constraint == null && type.defaultType == null) {
                unresolvedSort
            } else {
                TODO("Not yet implemented")
            }
        }

        else -> TODO("${type::class.simpleName} is not yet supported: $type")
    }

    fun arrayDescriptorOf(type: EtsArrayType): EtsArrayType {
        val storageElement = arrayStorageElementType(type.componentType)
        return EtsArrayType(elementType = storageElement, dimensions = 1)
    }

    // Descriptor-only operations remain available when the element's expression sort is unsupported.
    private fun arrayStorageElementType(type: EtsType): EtsType = when (type) {
        is EtsBooleanType, is EtsBooleanLiteralType -> EtsBooleanType
        is EtsNumberType, is EtsNumberLiteralType -> EtsNumberType
        is EtsAliasType -> arrayStorageElementType(type.originalType)
        is EtsIntersectionType -> {
            val storageElements = type.types.map(::arrayStorageElementType)
            val commonStorageElement = storageElements.firstOrNull() ?: EtsUnknownType
            val hasCommonStorageElement = storageElements.all { it == commonStorageElement }

            if (hasCommonStorageElement) commonStorageElement else EtsUnknownType
        }

        else -> EtsUnknownType
    }

    fun UConcreteHeapRef.getFakeType(memory: UReadOnlyMemory<*>): EtsFakeType {
        check(isFakeObject())
        return memory.typeStreamOf(this).single() as EtsFakeType
    }

    fun UConcreteHeapRef.getFakeType(scope: TsStepScope): EtsFakeType =
        scope.calcOnState { getFakeType(memory) }

    /**
     * Returns whether this expression is the storage identity of a synthetic fake-value wrapper.
     *
     * A positive result says nothing about the wrapper's active runtime kind. In particular, the expression must not
     * be used as the represented object reference; inspect [EtsFakeType.refTypeExpr] and extract the reference payload.
     */
    @OptIn(ExperimentalContracts::class)
    fun UExpr<*>.isFakeObject(): Boolean {
        contract {
            returns(true) implies (this@isFakeObject is UConcreteHeapRef)
        }

        return sort == addressSort &&
            this is UConcreteHeapRef &&
            uctx === this@TsContext &&
            address in fakeObjectAddresses
    }

    /**
     * Checks result alternatives for fake-wrapper identities. Address-region reads lift stored concrete references
     * into ITE branches; wrappers in a guard or read key are dependencies, not possible results of the expression.
     */
    fun UHeapRef.hasFakeValueBranch(): Boolean = when {
        isFakeObject() -> true
        this is UIteExpr<*> -> trueBranch.asExpr(addressSort).hasFakeValueBranch() ||
            falseBranch.asExpr(addressSort).hasFakeValueBranch()
        else -> false
    }

    fun UExpr<*>.toFakeObject(scope: TsStepScope): UConcreteHeapRef {
        if (isFakeObject()) {
            return this
        }

        val hasFakeResultBranches = sort == addressSort && asExpr(addressSort).hasFakeValueBranch()
        if (this is UIteExpr<*> && hasFakeResultBranches) {
            val trueValue = trueBranch.asExpr(addressSort)
            val falseValue = falseBranch.asExpr(addressSort)

            return iteWriteIntoFakeObject(
                scope = scope,
                condition = condition,
                trueBranchValue = trueValue,
                falseBranchValue = falseValue,
            )
        }

        val ref = createFakeObjectRef()

        scope.doWithState {
            when (sort) {
                boolSort -> {
                    val lvalue = getIntermediateBoolLValue(ref.address)
                    memory.write(lvalue, asExpr(boolSort), guard = trueExpr)
                    memory.types.allocate(ref.address, EtsFakeType.mkBool(this@TsContext))
                }

                fp64Sort -> {
                    val lValue = getIntermediateFpLValue(ref.address)
                    memory.write(lValue, asExpr(fp64Sort), guard = trueExpr)
                    memory.types.allocate(ref.address, EtsFakeType.mkFp(this@TsContext))
                }

                addressSort -> {
                    val lValue = getIntermediateRefLValue(ref.address)
                    memory.write(lValue, asExpr(addressSort), guard = trueExpr)
                    memory.types.allocate(ref.address, EtsFakeType.mkRef(this@TsContext))
                }

                bigIntSort -> throw UnsupportedOperationException("Boxing a BigInt value is not modeled")
                else -> TODO("Not yet supported")
            }
        }

        return ref
    }

    fun UExpr<*>.extractSingleValueFromFakeObjectOrNull(scope: TsStepScope): UExpr<*>? {
        if (!isFakeObject()) return null

        val type = getFakeType(scope)
        return when {
            type.boolTypeExpr.isTrue -> extractBool(scope)
            type.fpTypeExpr.isTrue -> extractFp(scope)
            type.refTypeExpr.isTrue -> extractRef(scope)
            else -> null
        }
    }

    /**
     * Returns the reference payload of a fake-value wrapper without adding a reference-kind constraint.
     *
     * Use this only when [EtsFakeType.refTypeExpr] is already known or the caller guards the result equivalently.
     * Otherwise use [unwrapRefWithPathConstraint].
     */
    fun UHeapRef.unwrapRef(scope: TsStepScope): UHeapRef {
        if (isFakeObject()) {
            return extractRef(scope)
        }
        return this
    }

    /**
     * Extracts the reference payload from a fake-value wrapper and constrains that wrapper to the reference kind.
     */
    fun UHeapRef.unwrapRefWithPathConstraint(scope: TsStepScope): UHeapRef {
        if (isFakeObject()) {
            scope.assert(getFakeType(scope).refTypeExpr)
            return extractRef(scope)
        }
        return this
    }

    private val fakeObjectAddresses = mutableSetOf<Int>()

    fun createFakeObjectRef(): UConcreteHeapRef {
        val address = addressCounter.freshAllocatedAddress()
        val ref = mkConcreteHeapRef(address)
        fakeObjectAddresses += address
        return ref
    }

    fun getIntermediateBoolLValue(addr: Int): UFieldLValue<IntermediateLValueField, UBoolSort> {
        require(addr in fakeObjectAddresses) { "Address $addr is not a fake-value wrapper" }
        return mkFieldLValue(boolSort, mkConcreteHeapRef(addr), IntermediateLValueField.BOOL)
    }

    fun getIntermediateFpLValue(addr: Int): UFieldLValue<IntermediateLValueField, KFp64Sort> {
        require(addr in fakeObjectAddresses) { "Address $addr is not a fake-value wrapper" }
        return mkFieldLValue(fp64Sort, mkConcreteHeapRef(addr), IntermediateLValueField.FP)
    }

    fun getIntermediateRefLValue(addr: Int): UFieldLValue<IntermediateLValueField, UAddressSort> {
        require(addr in fakeObjectAddresses) { "Address $addr is not a fake-value wrapper" }
        return mkFieldLValue(addressSort, mkConcreteHeapRef(addr), IntermediateLValueField.REF)
    }

    fun UConcreteHeapRef.extractBool(memory: UReadOnlyMemory<*>): UBoolExpr {
        check(isFakeObject())
        val lValue = getIntermediateBoolLValue(address)
        return memory.read(lValue)
    }

    fun UConcreteHeapRef.extractFp(memory: UReadOnlyMemory<*>): UExpr<KFp64Sort> {
        check(isFakeObject())
        val lValue = getIntermediateFpLValue(address)
        return memory.read(lValue)
    }

    /**
     * Reads the reference payload without constraining [EtsFakeType.refTypeExpr].
     *
     * This operation alone does not prove that the wrapped value is a reference. The caller must either assert the
     * discriminator through a live [TsStepScope] or use the payload only under an equivalent guard.
     */
    fun UConcreteHeapRef.extractRef(memory: UReadOnlyMemory<*>): UHeapRef {
        check(isFakeObject())
        val lValue = getIntermediateRefLValue(address)
        return memory.read(lValue)
    }

    fun UConcreteHeapRef.extractBool(scope: TsStepScope): UBoolExpr {
        return scope.calcOnState { extractBool(memory) }
    }

    fun UConcreteHeapRef.extractFp(scope: TsStepScope): UExpr<KFp64Sort> {
        return scope.calcOnState { extractFp(memory) }
    }

    /** Reads the reference payload through [scope] without adding a reference-kind constraint. */
    fun UConcreteHeapRef.extractRef(scope: TsStepScope): UHeapRef {
        return scope.calcOnState { extractRef(memory) }
    }
}

class Constants {
    companion object {
        const val STATIC_METHODS_FORK_LIMIT = 5

        /** Obsolete fake-address offset retained for source and binary compatibility. */
        @Deprecated("Fake values now use context-owned address provenance")
        const val MAGIC_OFFSET = 1000000
    }
}

enum class IntermediateLValueField {
    BOOL, FP, REF
}
