package org.usvm.machine.expr

import io.ksmt.expr.KFp64Value
import io.ksmt.utils.asExpr
import kotlinx.serialization.json.JsonPrimitive
import mu.KotlinLogging
import org.jacodb.ets.model.EtsAddExpr
import org.jacodb.ets.model.EtsAndExpr
import org.jacodb.ets.model.EtsAnyType
import org.jacodb.ets.model.EtsArrayAccess
import org.jacodb.ets.model.EtsArrayType
import org.jacodb.ets.model.EtsAssignStmt
import org.jacodb.ets.model.EtsAwaitExpr
import org.jacodb.ets.model.EtsBinaryExpr
import org.jacodb.ets.model.EtsBitAndExpr
import org.jacodb.ets.model.EtsBitNotExpr
import org.jacodb.ets.model.EtsBitOrExpr
import org.jacodb.ets.model.EtsBitXorExpr
import org.jacodb.ets.model.EtsBooleanConstant
import org.jacodb.ets.model.EtsCastExpr
import org.jacodb.ets.model.EtsCaughtExceptionRef
import org.jacodb.ets.model.EtsClassCategory
import org.jacodb.ets.model.EtsClassSignature
import org.jacodb.ets.model.EtsClassType
import org.jacodb.ets.model.EtsClassValueRef
import org.jacodb.ets.model.EtsClosureFieldRef
import org.jacodb.ets.model.EtsConstant
import org.jacodb.ets.model.EtsDeleteExpr
import org.jacodb.ets.model.EtsDivExpr
import org.jacodb.ets.model.EtsEntity
import org.jacodb.ets.model.EtsEqExpr
import org.jacodb.ets.model.EtsExpExpr
import org.jacodb.ets.model.EtsFieldSignature
import org.jacodb.ets.model.EtsFileSignature
import org.jacodb.ets.model.EtsFunctionType
import org.jacodb.ets.model.EtsGlobalRef
import org.jacodb.ets.model.EtsGtEqExpr
import org.jacodb.ets.model.EtsGtExpr
import org.jacodb.ets.model.EtsInExpr
import org.jacodb.ets.model.EtsInstanceCallExpr
import org.jacodb.ets.model.EtsInstanceFieldRef
import org.jacodb.ets.model.EtsInstanceOfExpr
import org.jacodb.ets.model.EtsLeftShiftExpr
import org.jacodb.ets.model.EtsLexicalEnvType
import org.jacodb.ets.model.EtsLocal
import org.jacodb.ets.model.EtsLtEqExpr
import org.jacodb.ets.model.EtsLtExpr
import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsMulExpr
import org.jacodb.ets.model.EtsNegExpr
import org.jacodb.ets.model.EtsNewArrayExpr
import org.jacodb.ets.model.EtsNewExpr
import org.jacodb.ets.model.EtsNotEqExpr
import org.jacodb.ets.model.EtsNotExpr
import org.jacodb.ets.model.EtsNullConstant
import org.jacodb.ets.model.EtsNullishCoalescingExpr
import org.jacodb.ets.model.EtsNumberConstant
import org.jacodb.ets.model.EtsNumberType
import org.jacodb.ets.model.EtsOrExpr
import org.jacodb.ets.model.EtsParameterRef
import org.jacodb.ets.model.EtsPostDecExpr
import org.jacodb.ets.model.EtsPostIncExpr
import org.jacodb.ets.model.EtsPreDecExpr
import org.jacodb.ets.model.EtsPreIncExpr
import org.jacodb.ets.model.EtsPropertyRef
import org.jacodb.ets.model.EtsPtrCallExpr
import org.jacodb.ets.model.EtsRawEntity
import org.jacodb.ets.model.EtsRefType
import org.jacodb.ets.model.EtsRemExpr
import org.jacodb.ets.model.EtsRequireObjectCoercibleExpr
import org.jacodb.ets.model.EtsRightShiftExpr
import org.jacodb.ets.model.EtsStaticCallExpr
import org.jacodb.ets.model.EtsStaticFieldRef
import org.jacodb.ets.model.EtsStmt
import org.jacodb.ets.model.EtsStrictEqExpr
import org.jacodb.ets.model.EtsStrictNotEqExpr
import org.jacodb.ets.model.EtsStringConstant
import org.jacodb.ets.model.EtsStringLiteralType
import org.jacodb.ets.model.EtsStringType
import org.jacodb.ets.model.EtsSubExpr
import org.jacodb.ets.model.EtsThis
import org.jacodb.ets.model.EtsToNumericExpr
import org.jacodb.ets.model.EtsToPropertyKeyExpr
import org.jacodb.ets.model.EtsType
import org.jacodb.ets.model.EtsTypeOfExpr
import org.jacodb.ets.model.EtsUnaryExpr
import org.jacodb.ets.model.EtsUnaryPlusExpr
import org.jacodb.ets.model.EtsUnclearRefType
import org.jacodb.ets.model.EtsUndefinedConstant
import org.jacodb.ets.model.EtsUnionType
import org.jacodb.ets.model.EtsUnknownType
import org.jacodb.ets.model.EtsUnsignedRightShiftExpr
import org.jacodb.ets.model.EtsValue
import org.jacodb.ets.model.EtsVoidExpr
import org.jacodb.ets.model.EtsYieldExpr
import org.jacodb.ets.utils.ANONYMOUS_METHOD_PREFIX
import org.jacodb.ets.utils.DEFAULT_ARK_CLASS_NAME
import org.jacodb.ets.utils.DEFAULT_ARK_METHOD_NAME
import org.jacodb.ets.utils.NAMED_FUNCTION_REFERENCE_PREFIX
import org.jacodb.ets.utils.getDeclaredLocals
import org.usvm.UBoolExpr
import org.usvm.UConcreteHeapRef
import org.usvm.UExpr
import org.usvm.UHeapRef
import org.usvm.UIteExpr
import org.usvm.USort
import org.usvm.api.allocateConcreteRef
import org.usvm.api.evalTypeEquals
import org.usvm.api.initializeArrayLength
import org.usvm.api.memcpy
import org.usvm.api.typeStreamOf
import org.usvm.dataflow.ts.infer.tryGetKnownType
import org.usvm.dataflow.ts.util.type
import org.usvm.isAllocatedConcreteHeapRef
import org.usvm.isTrue
import org.usvm.machine.TsConcreteMethodCallStmt
import org.usvm.machine.TsContext
import org.usvm.machine.TsInterpreterObserver
import org.usvm.machine.TsOptions
import org.usvm.machine.TsRuntimeFeatureLimitationEvent
import org.usvm.machine.TsRuntimeFeatureLimitationReason
import org.usvm.machine.call.TsUnknownCallDispatcher
import org.usvm.machine.call.TsUnknownCallFailureReason
import org.usvm.machine.call.dispatch
import org.usvm.machine.interpreter.PromiseCallback
import org.usvm.machine.interpreter.PromiseState
import org.usvm.machine.interpreter.TsStepScope
import org.usvm.machine.interpreter.getGlobals
import org.usvm.machine.interpreter.getResolvedValue
import org.usvm.machine.interpreter.isDefinitelyNonThenable
import org.usvm.machine.interpreter.isResolved
import org.usvm.machine.interpreter.markResolved
import org.usvm.machine.interpreter.setResolvedValue
import org.usvm.machine.onRuntimeFeatureLimitationSafely
import org.usvm.machine.operator.TsBinaryOperator
import org.usvm.machine.operator.TsUnaryOperator
import org.usvm.machine.runtimeFunctionType
import org.usvm.machine.sdkConstructorForGlobal
import org.usvm.machine.state.TsMethodResult
import org.usvm.machine.state.lastStmt
import org.usvm.machine.state.localsCount
import org.usvm.machine.state.newStmt
import org.usvm.machine.throwTypeError
import org.usvm.machine.types.EtsNominalType
import org.usvm.machine.types.iteWriteIntoFakeObject
import org.usvm.sizeSort
import org.usvm.types.singleOrNull
import org.usvm.util.EtsHierarchy
import org.usvm.util.SymbolResolutionResult
import org.usvm.util.arrayStorageType
import org.usvm.util.getAllMethods
import org.usvm.util.isResolved
import org.usvm.util.mkFieldLValue
import org.usvm.util.mkRegisterStackLValue
import org.usvm.util.mkStringBackingLValue
import org.usvm.util.mkStringBackingLengthLValue
import org.usvm.util.resolveImportInfo

private val logger = KotlinLogging.logger {}

/**
 * ECMAScript specification requires bitwise operations to be performed on 32-bit
 * signed integers. All numeric operands are converted to 32-bit integers
 * before the operation and the result is converted back to a Number type.
 */
private const val ECMASCRIPT_BITWISE_INTEGER_SIZE = 32

/**
 * ECMAScript bitwise shift operations mask the shift amount to 5 bits,
 * which means the effective shift amount is in the range [0, 31].
 * For example, `x << 32` is equivalent to `x << 0`,
 * and `x << 37` is equivalent to `x << 5`.
 */
private const val ECMASCRIPT_BITWISE_SHIFT_MASK = 0b11111
private const val UNKNOWN_SIGNATURE_COMPONENT = "%unk"

private enum class UpdateOperator {
    INCREMENT,
    DECREMENT,
}

class TsExprResolver(
    internal val ctx: TsContext,
    internal val scope: TsStepScope,
    internal val options: TsOptions,
    internal val hierarchy: EtsHierarchy,
    internal val unknownCallDispatcher: TsUnknownCallDispatcher,
    internal val observer: TsInterpreterObserver? = null,
) : EtsEntity.Visitor<UExpr<out USort>?> {

    val simpleValueResolver: TsSimpleValueResolver =
        TsSimpleValueResolver(ctx, scope, observer = observer)

    fun resolve(expr: EtsEntity): UExpr<out USort>? {
        return expr.accept(this)
    }

    override fun visit(value: EtsRawEntity): UExpr<out USort>? {
        if (value.kind == "UnsupportedValue") {
            val kindName = when (val raw = value.extra["kindName"]) {
                is JsonPrimitive -> raw.content
                is String -> raw
                else -> null
            }
            val reason = if (kindName == "RegularExpressionLiteral") {
                TsRuntimeFeatureLimitationReason.REGULAR_EXPRESSION_LITERAL
            } else {
                TsRuntimeFeatureLimitationReason.FRONTEND_UNSUPPORTED_VALUE
            }
            stopRuntimeFeatureLimitation(reason = reason, detail = "Unsupported frontend value: $value")
            return null
        }

        error("Cannot handle ${value::class.java.simpleName}: $value")
    }

    internal fun reportRuntimeFeatureLimitation(reason: TsRuntimeFeatureLimitationReason, detail: String) {
        val statement = scope.calcOnState { lastStmt }
        reportRuntimeFeatureLimitation(reason = reason, detail = detail, statement = statement)
    }

    private fun reportRuntimeFeatureLimitation(
        reason: TsRuntimeFeatureLimitationReason,
        detail: String,
        statement: EtsStmt,
    ) {
        observer?.onRuntimeFeatureLimitationSafely(
            TsRuntimeFeatureLimitationEvent(statement = statement, reason = reason, detail = detail),
        )
    }

    internal fun stopRuntimeFeatureLimitation(reason: TsRuntimeFeatureLimitationReason, detail: String) {
        reportRuntimeFeatureLimitation(reason = reason, detail = detail)
        scope.doWithState { terminateAsUnsupported(reason = "$reason: $detail") }
    }

    private fun resolveUnaryOperator(
        operator: TsUnaryOperator,
        expr: EtsUnaryExpr,
    ): UExpr<out USort>? = resolveUnaryOperator(operator, expr.arg)

    private fun resolveUnaryOperator(
        operator: TsUnaryOperator,
        arg: EtsEntity,
    ): UExpr<out USort>? = resolveAfterResolved(arg) { resolved ->
        with(operator) { ctx.resolve(resolved, scope) }
    }

    private fun resolveBinaryOperator(
        operator: TsBinaryOperator,
        expr: EtsBinaryExpr,
    ): UExpr<out USort>? = resolveBinaryOperator(operator, expr.left, expr.right)

    private fun resolveBinaryOperator(
        operator: TsBinaryOperator,
        lhv: EtsEntity,
        rhv: EtsEntity,
    ): UExpr<out USort>? = resolveAfterResolved(lhv, rhv) { lhs, rhs ->
        with(operator) { ctx.resolve(lhs, rhs, scope) }
    }

    internal inline fun <T> resolveAfterResolved(
        dependency: EtsEntity,
        block: (UExpr<out USort>) -> T,
    ): T? {
        val result = resolve(dependency) ?: return null
        return block(result)
    }

    internal inline fun <T> resolveAfterResolved(
        dependency0: EtsEntity,
        dependency1: EtsEntity,
        block: (UExpr<out USort>, UExpr<out USort>) -> T,
    ): T? {
        val result0 = resolve(dependency0) ?: return null
        val result1 = resolve(dependency1) ?: return null
        return block(result0, result1)
    }

    // region SIMPLE VALUE

    override fun visit(value: EtsLocal): UExpr<out USort>? {
        return simpleValueResolver.visit(value)
    }

    override fun visit(value: EtsClassValueRef): UExpr<out USort> = ctx.classConstructorRef(value.signature, scope)

    override fun visit(value: EtsParameterRef): UExpr<out USort>? {
        return simpleValueResolver.visit(value)
    }

    override fun visit(value: EtsThis): UExpr<out USort>? {
        return simpleValueResolver.visit(value)
    }

    // endregion

    // region CONSTANT

    override fun visit(value: EtsConstant): UExpr<out USort>? {
        return simpleValueResolver.visit(value)
    }

    override fun visit(value: EtsStringConstant): UExpr<out USort>? {
        return simpleValueResolver.visit(value)
    }

    override fun visit(value: EtsBooleanConstant): UExpr<out USort> {
        return simpleValueResolver.visit(value)
    }

    override fun visit(value: EtsNumberConstant): UExpr<out USort> {
        return simpleValueResolver.visit(value)
    }

    override fun visit(value: EtsNullConstant): UExpr<out USort> {
        return simpleValueResolver.visit(value)
    }

    override fun visit(value: EtsUndefinedConstant): UExpr<out USort> {
        return simpleValueResolver.visit(value)
    }

    // endregion

    // region UNARY

    override fun visit(expr: EtsNotExpr): UExpr<out USort>? {
        return resolveUnaryOperator(TsUnaryOperator.Not, expr)
    }

    override fun visit(expr: EtsNegExpr): UExpr<out USort>? {
        return resolveUnaryOperator(TsUnaryOperator.Neg, expr)
    }

    override fun visit(expr: EtsUnaryPlusExpr): UExpr<out USort>? = with(ctx) {
        // Unary plus converts its operand to a number
        val arg = resolve(expr.arg) ?: return null
        return mkNumericExpr(arg, scope)
    }

    override fun visit(expr: EtsToNumericExpr): UExpr<out USort>? = with(ctx) {
        val arg = resolve(expr.arg) ?: return null
        return mkNumericExpr(arg, scope)
    }

    override fun visit(expr: EtsToPropertyKeyExpr): UExpr<out USort>? = with(ctx) {
        var value = resolve(expr.arg) ?: return null
        if (value.isFakeObject()) {
            val type = value.getFakeType(scope)
            value = when {
                type.boolTypeExpr.isTrue -> value.extractBool(scope)
                type.fpTypeExpr.isTrue -> value.extractFp(scope)
                type.refTypeExpr.isTrue -> value.extractRef(scope)
                else -> throw UnsupportedOperationException("Symbolic property key conversion: ${expr.arg}")
            }
        }
        // Indexed properties retain evaluated numeric keys; object receivers convert concrete keys below.
        if (value.sort == fp64Sort) return value

        val key = concreteStringValue(value)
            ?: throw UnsupportedOperationException("Unmodeled property key conversion: ${expr.arg}")
        mkStringConstant(key, scope)
    }

    override fun visit(expr: EtsRequireObjectCoercibleExpr): UExpr<out USort>? = with(ctx) {
        val value = resolve(expr.arg) ?: return null
        if (value.sort == addressSort) {
            val reference = if (value.isFakeObject()) value.extractRef(scope) else value.asExpr(addressSort)
            val referenceGuard = if (value.isFakeObject()) value.getFakeType(scope).refTypeExpr else trueExpr
            val valid = mkOr(mkNot(referenceGuard), mkNotNullOrUndefined(reference))
            scope.fork(valid, blockOnFalseState = {
                this.throwTypeError()
            }) ?: return null
        }
        value
    }

    override fun visit(expr: EtsPostIncExpr): UExpr<out USort>? {
        return resolveUpdateExpression(expr.arg, UpdateOperator.INCREMENT, returnOldValue = true)
    }

    override fun visit(expr: EtsPostDecExpr): UExpr<out USort>? {
        return resolveUpdateExpression(expr.arg, UpdateOperator.DECREMENT, returnOldValue = true)
    }

    override fun visit(expr: EtsPreIncExpr): UExpr<out USort>? {
        return resolveUpdateExpression(expr.arg, UpdateOperator.INCREMENT, returnOldValue = false)
    }

    override fun visit(expr: EtsPreDecExpr): UExpr<out USort>? {
        return resolveUpdateExpression(expr.arg, UpdateOperator.DECREMENT, returnOldValue = false)
    }

    private fun resolveUpdateExpression(
        target: EtsEntity,
        operator: UpdateOperator,
        returnOldValue: Boolean,
    ): UExpr<out USort>? = with(ctx) {
        val oldValue = resolve(target) ?: return null
        val oldNumericValue = mkNumericExpr(oldValue, scope)
        val one = mkFp64(1.0)
        val updatedValue = when (operator) {
            UpdateOperator.INCREMENT -> mkFpAddExpr(fpRoundingModeSortDefaultValue(), oldNumericValue, one)
            UpdateOperator.DECREMENT -> mkFpSubExpr(fpRoundingModeSortDefaultValue(), oldNumericValue, one)
        }

        // The native frontend saves ToNumeric's result and writes the source target
        // in a separate assignment. Mutating that snapshot would corrupt postfix results.
        val frontendTemp = target as? EtsLocal
        val isFrontendTemp = frontendTemp?.name?.startsWith("%") == true
        val numericSnapshot = isFrontendTemp && scope.calcOnState {
            lastEnteredMethod.cfg.stmts.any { stmt ->
                stmt is EtsAssignStmt && stmt.lhv == frontendTemp && stmt.rhv is EtsToNumericExpr
            }
        }
        if (numericSnapshot) return updatedValue

        when (target) {
            is EtsLocal -> handleAssignToLocal(target, updatedValue)
            is EtsArrayAccess -> handleAssignToArrayIndex(target, updatedValue)
            is EtsClosureFieldRef -> handleAssignToClosureField(target, updatedValue)
            is EtsInstanceFieldRef -> handleAssignToInstanceField(target, updatedValue)
            is EtsStaticFieldRef -> handleAssignToStaticField(target, updatedValue)
            else -> error("Increment and decrement require an assignable target, got: $target")
        } ?: return null

        if (returnOldValue) oldNumericValue else updatedValue
    }

    override fun visit(expr: EtsBitNotExpr): UExpr<out USort>? = with(ctx) {
        // Bitwise NOT: converts operand to 32-bit signed integer and inverts all bits
        val arg = resolve(expr.arg) ?: return null
        val numericArg = mkNumericExpr(arg, scope)

        // Convert to the total ECMAScript 32-bit pattern, perform bitwise NOT, then convert back to number.
        val bvArg = mkEcmaScriptToUint32(numericArg.asExpr(fp64Sort))
        val notResult = mkBvNotExpr(bvArg)

        return mkBvToFpExpr(
            fp64Sort,
            fpRoundingModeSortDefaultValue(),
            notResult,
            signed = true
        )
    }

    override fun visit(expr: EtsCastExpr): UExpr<*>? {
        val value = resolve(expr.arg) ?: return null
        if (options.eraseTypeAssertions) return value

        return ctx.applyCastConstraints(scope = scope, value = value, type = expr.type)
    }

    override fun visit(expr: EtsTypeOfExpr): UExpr<out USort>? = with(ctx) {
        val arg = resolve(expr.arg) ?: return null

        if (arg.sort == fp64Sort) {
            return mkStringConstant("number", scope)
        }
        if (arg.sort == boolSort) {
            return mkStringConstant("boolean", scope)
        }
        if (arg.sort == addressSort) {
            return resolveReferenceTypeof(arg.asExpr(addressSort))
        }

        logger.error { "visit(${expr::class.simpleName}) is not implemented yet" }
        error("Not supported $expr")
    }

    private fun resolveReferenceTypeof(ref: UHeapRef): UHeapRef = with(ctx) {
        if (ref.isFakeObject()) {
            val type = ref.getFakeType(scope)
            val numberValue = mkStringConstant(value = "number", scope = scope)
            val booleanValue = mkStringConstant(value = "boolean", scope = scope)
            val referenceValue = resolveReferenceTypeof(ref.extractRef(scope))
            val nonNumberValue = mkIte(type.boolTypeExpr, booleanValue, referenceValue)
            return mkIte(type.fpTypeExpr, numberValue, nonNumberValue)
        }
        if (ref is UIteExpr<*>) {
            val trueBranch = ref.trueBranch.asExpr(addressSort)
            val falseBranch = ref.falseBranch.asExpr(addressSort)
            val trueValue = resolveReferenceTypeof(trueBranch)
            val falseValue = resolveReferenceTypeof(falseBranch)
            return mkIte(
                condition = ref.condition,
                trueBranch = trueValue,
                falseBranch = falseValue,
            )
        }

        val functionValue = mkStringConstant("function", scope)
        val isClassConstructor = ref is UConcreteHeapRef && classConstructorSignature(ref) != null
        if (isClassConstructor) return functionValue

        val isKnownFunction = scope.calcOnState {
            ref is UConcreteHeapRef && (
                associatedFunction[ref] != null ||
                    capturedInstanceCalls[ref] != null ||
                    memory.types.getTypeStream(ref).singleOrNull() is EtsFunctionType
                )
        }
        if (isKnownFunction) return functionValue

        val objectValue = mkStringConstant("object", scope)
        val stringValue = mkStringConstant("string", scope)
        val undefinedValue = mkStringConstant("undefined", scope)

        val isString = scope.calcOnState {
            memory.types.evalTypeEquals(ref, EtsStringType)
        }
        val isUndefined = mkHeapRefEq(ref, mkUndefinedValue())
        val isNull = mkHeapRefEq(ref, mkTsNullValue())
        val objectOrString = mkIte(isString, stringValue, objectValue)
        val notNull = mkIte(isUndefined, undefinedValue, objectOrString)
        mkIte(isNull, objectValue, notNull)
    }

    override fun visit(expr: EtsDeleteExpr): UExpr<out USort>? = with(ctx) {
        when (val operand = expr.arg) {
            is EtsInstanceFieldRef -> {
                val resolved = resolve(operand.instance) ?: return null
                val rawInstance = if (resolved.isFakeObject()) {
                    scope.assert(resolved.getFakeType(scope).refTypeExpr) ?: return null
                    resolved.extractRef(scope)
                } else {
                    resolved.asExpr(addressSort)
                }

                checkUndefinedOrNullPropertyRead(scope, rawInstance, operand.field.name) ?: return null
                val instance = resolveHeapRef(scope, rawInstance) ?: return null
                val byteView = scope.calcOnState { byteObject(instance) }
                val deletesByteIndex = byteView?.kind == TsByteObjectKind.UINT8_ARRAY &&
                    operand.field.name.canonicalByteIndex() != null
                if (deletesByteIndex) {
                    scope.doWithState {
                        terminateAsUnsupported(reason = "Deleting typed-array indices is unsupported")
                    }
                    return null
                }

                val nativeMathConstant = scope.calcOnState { isNativeMathConstant(instance, operand.field.name) }
                if (nativeMathConstant) {
                    scope.doWithState {
                        terminateAsUnsupported(reason = "Deleting readonly native Math constants is not modeled")
                    }
                    return null
                }

                val prototypeFallback = prototypeFallbackReason(instance, operand)
                if (prototypeFallback != null) {
                    throw UnsupportedOperationException(prototypeFallback)
                }

                if (!isAllocatedConcreteHeapRef(instance)) {
                    trackInputProperty(scope, instance, operand.instance, operand.field.name, hierarchy) ?: return null
                }

                scope.doWithState {
                    memory.write(deletedFieldLValue(instance, operand.field), trueExpr, guard = trueExpr)
                    val storageType = arrayStorageType(instance, operand.instance.type)
                    if (storageType is EtsArrayType) unsupportedIteratorArrays += instance
                }

                mkTrue()
            }

            is EtsPropertyRef -> {
                val normalized = normalizePropertyRef(operand, isRead = false) ?: return null
                visit(EtsDeleteExpr(arg = normalized))
            }

            is EtsCastExpr -> visit(EtsDeleteExpr(arg = operand.arg))

            is EtsArrayAccess -> {
                when (val result = tryDeleteArrayIndex(operand)) {
                    is TsExprApproximationResult.SuccessfulApproximation -> return result.expr
                    TsExprApproximationResult.ResolveFailure -> return null
                    TsExprApproximationResult.NoApproximation -> {}
                }

                val index = resolve(operand.index) ?: return null
                val propertyName = concreteStringValue(index)
                    ?: throw UnsupportedOperationException("Symbolic object property keys in delete are not supported")
                val field = EtsFieldSignature(
                    enclosingClass = EtsClassSignature.UNKNOWN,
                    name = propertyName,
                    type = EtsUnknownType,
                )
                val property = EtsInstanceFieldRef(instance = operand.array, field = field, type = field.type)
                visit(EtsDeleteExpr(arg = property))
            }

            is EtsStaticFieldRef,
            is EtsLocal,
            is EtsParameterRef,
            is EtsGlobalRef,
            is EtsClosureFieldRef,
            is EtsCaughtExceptionRef,
            -> {
                resolve(operand) ?: return null
                throw UnsupportedOperationException("Deleting ${operand::class.simpleName} is not supported")
            }

            else -> {
                resolve(operand) ?: return null
                mkTrue()
            }
        }
    }

    private fun prototypeFallbackReason(instance: UHeapRef, operand: EtsInstanceFieldRef): String? {
        val name = operand.field.name
        if (ctx.isIntrinsicDateConstructorProperty(scope, instance, name)) return null
        if (name in OBJECT_PROTOTYPE_PROPERTIES) {
            return "Deleting '$name' requires unsupported Object.prototype lookup"
        }

        val receiverType = scope.calcOnState { arrayStorageType(instance, operand.instance.type) }
        if (receiverType is EtsArrayType) {
            if (name == "length") {
                return "Deleting Array.length is not supported"
            }

            return "Deleting a named Array property requires unsupported Array.prototype lookup"
        }

        if (receiverType !is EtsClassType) return null

        val inheritedMethod = hierarchy.classesForType(receiverType)
            .asSequence()
            .filter { clazz -> clazz.category != EtsClassCategory.OBJECT }
            .flatMap { clazz -> clazz.getAllMethods(hierarchy).asSequence() }
            .any { method -> !method.isStatic && method.name == name }
        return if (inheritedMethod) "Deleting '$name' requires unsupported class prototype method lookup" else null
    }

    override fun visit(expr: EtsVoidExpr): UExpr<out USort>? = with(ctx) {
        // The void operator evaluates its operand for side effects and returns undefined.
        resolve(expr.arg) ?: return null
        return mkUndefinedValue()
    }

    override fun visit(expr: EtsAwaitExpr): UExpr<out USort>? = with(ctx) {
        val arg = resolve(expr.arg) ?: return null

        val awaited = if (arg.isFakeObject()) {
            arg.extractSingleValueFromFakeObjectOrNull(scope)
                ?: throw UnsupportedOperationException("Awaiting a value with symbolic runtime kind is not modeled")
        } else {
            arg
        }

        // Awaiting primitives does nothing.
        if (awaited.sort != addressSort) {
            return awaited
        }
        // ...including null/undefined
        if (awaited == mkTsNullValue() || awaited == mkUndefinedValue()) {
            return awaited
        }

        val promise = awaited.asExpr(addressSort)
        if (!isAllocatedConcreteHeapRef(promise)) {
            throw UnsupportedOperationException("Awaiting a symbolic object or thenable is not modeled")
        }

        val registeredState = scope.calcOnState { promiseState[promise] }
        val registeredExecutor = scope.calcOnState { promiseExecutor[promise] }
        if (registeredState == null && registeredExecutor == null) {
            if (isDefinitelyNonThenable(scope, promise, hierarchy)) {
                return promise
            }

            throw UnsupportedOperationException("Awaiting an unmodeled object or thenable is not supported")
        }

        val promiseState = registeredState ?: PromiseState.PENDING

        val isResolved = scope.calcOnState { isResolved(promise) }
        val methodResult = scope.calcOnState { methodResult }
        val completedExecutorResult = methodResult as? TsMethodResult.Success.RegularCall
        val returnedFromThisExecutor = completedExecutorResult?.method == registeredExecutor &&
            registeredExecutor != null
        if (returnedFromThisExecutor) {
            if (!isResolved) {
                throw UnsupportedOperationException("Awaited Promise executor returned before settling $promise")
            }

            scope.doWithState { this.methodResult = TsMethodResult.NoCall }
        }

        return if (!isResolved) {
            // If the promise is not resolved yet, we need to call the executor to resolve it.
            check(promiseState == PromiseState.PENDING) {
                "Promise state should be PENDING, but it is $promiseState for $promise"
            }
            val executor = registeredExecutor
                ?: error("Await expression should have a promise executor, but it is not set for $promise")
            check(executor.cfg.stmts.isNotEmpty())

            invokePromiseExecutor(promise, executor)
            null
        } else {
            when (promiseState) {
                PromiseState.PENDING -> {
                    error("Promise state should not be PENDING, but it is for $promise")
                }

                PromiseState.FULFILLED -> {
                    // If the promise is already resolved, we can return this value.
                    // val sort = typeToSort(expr.arg.type)
                    val sort = typeToSort(EtsUnknownType)
                    if (sort == unresolvedSort) {
                        val value = scope.calcOnState {
                            getResolvedValue(promise, addressSort)
                        }
                        check(value.isFakeObject())
                        value
                    } else {
                        scope.calcOnState {
                            getResolvedValue(promise, sort)
                        }
                    }
                }

                PromiseState.REJECTED -> {
                    // If the promise is rejected, we throw an exception.
                    val reason = scope.calcOnState {
                        getResolvedValue(promise, addressSort)
                    }
                    scope.doWithState {
                        // TODO: create proper exception
                        this.methodResult = TsMethodResult.TsException(reason, EtsStringType)
                    }
                    null
                }
            }
        }
    }

    private fun invokePromiseExecutor(promise: UConcreteHeapRef, executor: EtsMethod) {
        val args = buildPromiseExecutorArguments(promise, executor)

        scope.doWithState {
            pushSortsForActualArguments(args)
            memory.stack.push(args.toTypedArray(), executor.localsCount)
            registerCallee(currentStatement, executor.cfg)
            callStack.push(executor, currentStatement)
            newStmt(executor.cfg.stmts.first())
        }
    }

    private fun buildPromiseExecutorArguments(
        promise: UConcreteHeapRef,
        executor: EtsMethod,
    ): List<UExpr<*>> = with(ctx) {
        val args: MutableList<UExpr<*>> = mutableListOf()

        val function = scope.calcOnState { promiseExecutorFunctions[promise] }
        args += function?.thisInstance ?: mkUndefinedValue()

        val params = executor.parameters.toMutableList()
        if (params.isNotEmpty() && params[0].type is EtsLexicalEnvType) {
            params.removeFirst()
            val closure = function?.closure
                ?: throw UnsupportedOperationException("Promise executor closure is unavailable")
            args += closure
        }

        if (params.isNotEmpty()) {
            val resolveCallback = allocateConcreteRef()
            args += resolveCallback
            scope.doWithState {
                registerPromiseCallback(
                    resolveCallback,
                    PromiseCallback(promise = promise, settlement = PromiseState.FULFILLED),
                )
            }
        }

        if (params.size >= 2) {
            val rejectCallback = allocateConcreteRef()
            args += rejectCallback
            scope.doWithState {
                registerPromiseCallback(
                    rejectCallback,
                    PromiseCallback(promise = promise, settlement = PromiseState.REJECTED),
                )
            }
        }

        if (params.size >= 3) {
            error(
                "Promise executor should have at most 3 parameters" +
                    " (closures, resolve, reject), but got ${params.size}"
            )
        }

        args
    }

    override fun visit(expr: EtsYieldExpr): UExpr<out USort>? {
        logger.warn { "visit(${expr::class.simpleName}) is not implemented yet" }
        throw UnsupportedOperationException("Not supported $expr")
    }

    // endregion

    // region BINARY

    override fun visit(expr: EtsAddExpr): UExpr<out USort>? {
        if (expr.type == EtsStringType) {
            return resolveAfterResolved(expr.left, expr.right) { lhs, rhs ->
                val lhsString = concreteStringValue(lhs)
                val rhsString = concreteStringValue(rhs)
                if (lhsString != null && rhsString != null) {
                    return@resolveAfterResolved ctx.mkStringConstant(lhsString + rhsString, scope)
                }

                val left = stringOperand(lhs, expr.left.type) ?: return null
                val right = stringOperand(rhs, expr.right.type) ?: return null

                with(ctx) {
                    val leftChars = scope.calcOnState {
                        memory.read(mkStringBackingLValue(left))
                    }
                    val rightChars = scope.calcOnState {
                        memory.read(mkStringBackingLValue(right))
                    }
                    val leftLength = scope.calcOnState {
                        memory.read(mkStringBackingLengthLValue(leftChars))
                    }
                    val rightLength = scope.calcOnState {
                        memory.read(mkStringBackingLengthLValue(rightChars))
                    }
                    val resultLength = mkBvAddExpr(leftLength, rightLength)

                    val nonNegative = mkBvSignedGreaterOrEqualExpr(resultLength, mkBv(0))
                    val withinMaximum = mkBvSignedLessOrEqualExpr(resultLength, mkBv(options.maxArraySize))
                    val resultWithinBound = mkAnd(nonNegative, withinMaximum)
                    scope.fork(resultWithinBound, blockOnFalseState = {
                        terminateAsUnsupported(
                            reason = "String concatenation result exceeds the configured length bound " +
                                options.maxArraySize,
                        )
                    }) ?: return@resolveAfterResolved null

                    scope.calcOnState {
                        val result = memory.allocConcrete(EtsStringType)
                        val resultChars = memory.allocConcrete(EtsArrayType(EtsNumberType, dimensions = 1))
                        memory.write(
                            mkStringBackingLValue(result),
                            resultChars,
                            guard = trueExpr,
                        )
                        memory.write(mkStringBackingLengthLValue(resultChars), resultLength, guard = trueExpr)
                        val leftBound = boundedStringBackingRefs.getValue(left)
                        val rightBound = boundedStringBackingRefs.getValue(right)
                        val resultBound = minOf(options.maxArraySize.toLong(), leftBound.toLong() + rightBound)
                        boundedStringBackingRefs += result to resultBound.toInt()

                        memory.memcpy(
                            srcRef = leftChars,
                            dstRef = resultChars,
                            type = stringBackingArrayDescriptor,
                            elementSort = bv16Sort,
                            fromSrc = mkBv(0),
                            fromDst = mkBv(0),
                            length = leftLength,
                        )
                        memory.memcpy(
                            srcRef = rightChars,
                            dstRef = resultChars,
                            type = stringBackingArrayDescriptor,
                            elementSort = bv16Sort,
                            fromSrc = mkBv(0),
                            fromDst = leftLength,
                            length = rightLength,
                        )

                        result
                    }
                }
            }
        }

        return resolveBinaryOperator(TsBinaryOperator.Add, expr)
    }

    private fun stringOperand(value: UExpr<*>, type: EtsType): UHeapRef? = with(ctx) {
        val operand = value.extractSingleValueFromFakeObjectOrNull(scope) ?: if (value.isFakeObject()) {
            val referenceKind = value.getFakeType(scope).refTypeExpr
            scope.fork(referenceKind, blockOnFalseState = {
                val detail = "Unsupported string concatenation operand: $type, $value"
                reportRuntimeFeatureLimitation(
                    reason = TsRuntimeFeatureLimitationReason.STRING_CONCAT_OPERAND_CONVERSION,
                    detail = detail,
                    statement = lastStmt,
                )
                terminateAsUnsupported(reason = detail)
            }) ?: return null
            value.extractRef(scope)
        } else {
            value
        }
        concreteStringValue(operand)?.let { return mkStringConstant(it, scope) }
        if (!isStringOperandType(type) || operand.sort != addressSort) {
            stopRuntimeFeatureLimitation(
                reason = TsRuntimeFeatureLimitationReason.STRING_CONCAT_OPERAND_CONVERSION,
                detail = "Unsupported string concatenation operand: $type, $operand",
            )
            return null
        }

        // Resolve a conditional field payload through the same forker used for property and array receivers.
        val ref = resolveHeapRef(scope, operand.asExpr(addressSort)) ?: return null
        concreteStringValue(ref)?.let { return mkStringConstant(it, scope) }
        val hasModeledStringBacking = scope.calcOnState { ref in boundedStringBackingRefs }
        if (!hasModeledStringBacking) {
            stopRuntimeFeatureLimitation(
                reason = TsRuntimeFeatureLimitationReason.STRING_CONCAT_OPERAND_CONVERSION,
                detail = "String concatenation needs a modeled string backing for $ref",
            )
            return null
        }
        ref
    }

    private fun isStringOperandType(type: EtsType): Boolean = when (type) {
        is EtsStringType, is EtsStringLiteralType -> true
        is EtsUnionType -> type.types.isNotEmpty() && type.types.all(::isStringOperandType)
        else -> false
    }

    internal fun concreteStringValue(value: UExpr<*>): String? = with(ctx) {
        when {
            value == trueExpr -> "true"
            value == falseExpr -> "false"
            value == mkTsNullValue() -> "null"
            value == mkUndefinedValue() -> "undefined"
            value is KFp64Value -> value.value.toEcmaScriptString()
            value is UConcreteHeapRef -> getStringConstantValue(value)
            else -> null
        }
    }

    override fun visit(expr: EtsSubExpr): UExpr<out USort>? {
        return resolveBinaryOperator(TsBinaryOperator.Sub, expr)
    }

    override fun visit(expr: EtsMulExpr): UExpr<out USort>? {
        return resolveBinaryOperator(TsBinaryOperator.Mul, expr)
    }

    override fun visit(expr: EtsAndExpr): UExpr<out USort>? {
        return resolveBinaryOperator(TsBinaryOperator.And, expr)
    }

    override fun visit(expr: EtsOrExpr): UExpr<out USort>? {
        return resolveBinaryOperator(TsBinaryOperator.Or, expr)
    }

    override fun visit(expr: EtsDivExpr): UExpr<out USort>? {
        return resolveBinaryOperator(TsBinaryOperator.Div, expr)
    }

    override fun visit(expr: EtsRemExpr): UExpr<out USort>? {
        return resolveBinaryOperator(TsBinaryOperator.Rem, expr)
    }

    override fun visit(expr: EtsExpExpr): UExpr<out USort>? {
        return resolveAfterResolved(expr.left, expr.right) { left, right ->
            with(ctx) {
                val unsupportedReason = "Exponentiation operand outside the supported Number conversion model"
                val base = mkNumberPrimitiveExpr(left, scope, unsupportedReason = unsupportedReason)
                    ?: return@with null
                val exponent = mkNumberPrimitiveExpr(right, scope, unsupportedReason = unsupportedReason)
                    ?: return@with null

                mkNumberExponentiationExpr(base, exponent, scope)
            }
        }
    }

    override fun visit(expr: EtsBitAndExpr): UExpr<out USort>? = with(ctx) {
        val left = resolve(expr.left) ?: return null
        val right = resolve(expr.right) ?: return null

        val leftNum = mkNumericExpr(left, scope)
        val rightNum = mkNumericExpr(right, scope)

        // Convert to 32-bit integers, perform bitwise AND, then convert back
        val leftBv = mkEcmaScriptToUint32(leftNum.asExpr(fp64Sort))
        val rightBv = mkEcmaScriptToUint32(rightNum.asExpr(fp64Sort))
        val result = mkBvAndExpr(leftBv, rightBv)

        return mkBvToFpExpr(fp64Sort, fpRoundingModeSortDefaultValue(), result, signed = true)
    }

    override fun visit(expr: EtsBitOrExpr): UExpr<out USort>? = with(ctx) {
        val left = resolve(expr.left) ?: return null
        val right = resolve(expr.right) ?: return null

        val leftNum = mkNumericExpr(left, scope)
        val rightNum = mkNumericExpr(right, scope)

        // Convert to 32-bit integers, perform bitwise OR, then convert back
        val leftBv = mkEcmaScriptToUint32(leftNum.asExpr(fp64Sort))
        val rightBv = mkEcmaScriptToUint32(rightNum.asExpr(fp64Sort))
        val result = mkBvOrExpr(leftBv, rightBv)

        return mkBvToFpExpr(fp64Sort, fpRoundingModeSortDefaultValue(), result, signed = true)
    }

    override fun visit(expr: EtsBitXorExpr): UExpr<out USort>? = with(ctx) {
        val left = resolve(expr.left) ?: return null
        val right = resolve(expr.right) ?: return null

        val leftNum = mkNumericExpr(left, scope)
        val rightNum = mkNumericExpr(right, scope)

        // Convert to 32-bit integers, perform bitwise XOR, then convert back
        val leftBv = mkEcmaScriptToUint32(leftNum.asExpr(fp64Sort))
        val rightBv = mkEcmaScriptToUint32(rightNum.asExpr(fp64Sort))
        val result = mkBvXorExpr(leftBv, rightBv)

        return mkBvToFpExpr(fp64Sort, fpRoundingModeSortDefaultValue(), result, signed = true)
    }

    override fun visit(expr: EtsLeftShiftExpr): UExpr<out USort>? = with(ctx) {
        val left = resolve(expr.left) ?: return null
        val right = resolve(expr.right) ?: return null

        val leftNum = mkNumericExpr(left, scope)
        val rightNum = mkNumericExpr(right, scope)

        // Convert to 32-bit integers and perform left shift
        val leftBv = mkEcmaScriptToUint32(leftNum.asExpr(fp64Sort))
        val rightBv = mkEcmaScriptToUint32(rightNum.asExpr(fp64Sort))

        // Mask the shift amount to 5 bits (0-31) as per JavaScript spec
        val shiftAmount = mkBvAndExpr(
            rightBv,
            mkBv(ECMASCRIPT_BITWISE_SHIFT_MASK, ECMASCRIPT_BITWISE_INTEGER_SIZE.toUInt())
        )
        val result = mkBvShiftLeftExpr(leftBv, shiftAmount)

        return mkBvToFpExpr(fp64Sort, fpRoundingModeSortDefaultValue(), result, signed = true)
    }

    override fun visit(expr: EtsRightShiftExpr): UExpr<out USort>? = with(ctx) {
        val left = resolve(expr.left) ?: return null
        val right = resolve(expr.right) ?: return null

        val leftNum = mkNumericExpr(left, scope)
        val rightNum = mkNumericExpr(right, scope)

        // Convert to 32-bit integers and perform signed right shift
        val leftBv = mkEcmaScriptToUint32(leftNum.asExpr(fp64Sort))
        val rightBv = mkEcmaScriptToUint32(rightNum.asExpr(fp64Sort))

        // Mask the shift amount to 5 bits (0-31)
        val shiftAmount = mkBvAndExpr(
            rightBv,
            mkBv(ECMASCRIPT_BITWISE_SHIFT_MASK, ECMASCRIPT_BITWISE_INTEGER_SIZE.toUInt())
        )
        val result = mkBvArithShiftRightExpr(leftBv, shiftAmount)

        return mkBvToFpExpr(
            sort = fp64Sort,
            roundingMode = fpRoundingModeSortDefaultValue(),
            value = result,
            signed = true,
        )
    }

    override fun visit(expr: EtsUnsignedRightShiftExpr): UExpr<out USort>? = with(ctx) {
        val left = resolve(expr.left) ?: return null
        val right = resolve(expr.right) ?: return null

        val leftNum = mkNumericExpr(left, scope)
        val rightNum = mkNumericExpr(right, scope)

        // Convert to 32-bit integers and perform unsigned right shift
        val leftBv = mkEcmaScriptToUint32(leftNum.asExpr(fp64Sort))
        val rightBv = mkEcmaScriptToUint32(rightNum.asExpr(fp64Sort))

        // Mask the shift amount to 5 bits (0-31)
        val shiftAmount = mkBvAndExpr(
            rightBv,
            mkBv(ECMASCRIPT_BITWISE_SHIFT_MASK, ECMASCRIPT_BITWISE_INTEGER_SIZE.toUInt())
        )
        val result = mkBvLogicalShiftRightExpr(leftBv, shiftAmount)

        return mkBvToFpExpr(
            sort = fp64Sort,
            roundingMode = fpRoundingModeSortDefaultValue(),
            value = result,
            signed = false,
        )
    }

    override fun visit(expr: EtsNullishCoalescingExpr): UExpr<out USort>? = with(ctx) {
        val left = resolve(expr.left) ?: return null
        val right = resolve(expr.right) ?: return null

        val leftIsNullish = mkNullishExpr(left, scope)

        // If both operands have the same sort, use mkIte directly
        if (left.sort == right.sort) {
            val commonSort = left.sort
            return mkIte(
                condition = leftIsNullish,
                trueBranch = right.asExpr(commonSort),
                falseBranch = left.asExpr(commonSort)
            )
        }

        // If sorts differ, create a fake object that can hold either value
        return iteWriteIntoFakeObject(scope, leftIsNullish, right, left)
    }

    // endregion

    // region RELATION

    override fun visit(expr: EtsEqExpr): UExpr<out USort>? {
        return resolveBinaryOperator(TsBinaryOperator.Eq, expr)
    }

    override fun visit(expr: EtsNotEqExpr): UExpr<out USort>? {
        return resolveBinaryOperator(TsBinaryOperator.Neq, expr)
    }

    override fun visit(expr: EtsStrictEqExpr): UExpr<out USort>? {
        return resolveBinaryOperator(TsBinaryOperator.StrictEq, expr)
    }

    override fun visit(expr: EtsStrictNotEqExpr): UExpr<out USort>? {
        return resolveBinaryOperator(TsBinaryOperator.StrictNeq, expr)
    }

    override fun visit(expr: EtsLtExpr): UExpr<out USort>? {
        return resolveBinaryOperator(TsBinaryOperator.Lt, expr)
    }

    override fun visit(expr: EtsGtExpr): UExpr<out USort>? {
        return resolveBinaryOperator(TsBinaryOperator.Gt, expr)
    }

    override fun visit(expr: EtsLtEqExpr): UExpr<out USort>? {
        return resolveBinaryOperator(TsBinaryOperator.LtEq, expr)
    }

    override fun visit(expr: EtsGtEqExpr): UExpr<out USort>? {
        return resolveBinaryOperator(TsBinaryOperator.GtEq, expr)
    }

    override fun visit(expr: EtsInExpr): UExpr<out USort>? = with(ctx) {
        val property = resolve(expr.left) ?: return null
        val resolvedObject = resolve(expr.right) ?: return null
        if (resolvedObject.sort != addressSort) {
            throw UnsupportedOperationException(
                "The right operand of 'in' is not modeled as an object: $resolvedObject"
            )
        }
        val rawObject = if (resolvedObject.isFakeObject()) {
            scope.assert(resolvedObject.getFakeType(scope).refTypeExpr) ?: return null
            resolvedObject.extractRef(scope)
        } else {
            resolvedObject.asExpr(addressSort)
        }

        checkUndefinedOrNullPropertyRead(scope, rawObject, propertyName = "<in>") ?: return null
        val obj = resolveHeapRef(scope, rawObject) ?: return null

        if (expr.right is EtsLocal && expr.right.type is EtsArrayType) {
            throw UnsupportedOperationException("The 'in' operator for arrays requires element presence semantics")
        }
        val propertyName = concreteStringValue(property)
            ?: throw UnsupportedOperationException("Symbolic property keys in 'in' are not supported: $property")

        if (!isAllocatedConcreteHeapRef(obj)) {
            val local = expr.right as? EtsLocal
            val initial = trackInputProperty(scope, obj, local, propertyName, hierarchy) ?: return null
            return inputPropertyPresence(scope, obj, propertyName, initial)
        }

        val objectClass = objectLiteralClass(scope, obj, hierarchy)
            ?: throw UnsupportedOperationException("The 'in' operator requires an object literal: $obj")
        scope.ensureNoPrototypeMutation(obj, objectClass)

        // Presence depends on own declarations and writes, never on the payload's value.
        val wasWritten = scope.calcOnState { (obj to propertyName) in writtenConcreteFields }
        val hasOwnProperty = objectClass.hasOwnProperty(propertyName) || wasWritten
        val deleted = scope.calcOnState { memory.read(deletedFieldLValue(obj, propertyName)) }
        ensureOwnPropertyLookup(propertyName, hasOwnProperty, deleted)

        if (hasOwnProperty) mkNot(deleted) else mkFalse()
    }

    override fun visit(expr: EtsInstanceOfExpr): UExpr<out USort>? = with(ctx) {
        val arg = resolve(expr.arg) ?: return null
        val checkValue = expr.checkValue

        val checkType = if (checkValue == null) {
            // Legacy EtsIR contains only a static target. New frontend IR always evaluates the RHS.
            expr.checkType as? EtsRefType
                ?: return falseExpr
        } else {
            resolveRuntimeConstructor(checkValue, operation = RuntimeConstructorOperation.INSTANCEOF) ?: return null
        }

        if (arg.sort != addressSort || arg == mkUndefinedValue() || arg == mkTsNullValue()) return falseExpr
        if (arg.isFakeObject()) {
            val fakeType = arg.getFakeType(scope)
            val refValue = arg.extractRef(scope)
            val isInstance = referenceInstanceof(refValue, checkType)

            return mkAnd(fakeType.refTypeExpr, isInstance)
        }

        referenceInstanceof(arg.asExpr(addressSort), checkType)
    }

    private fun referenceInstanceof(ref: UHeapRef, checkType: EtsRefType): UBoolExpr = with(ctx) {
        if (ref == mkUndefinedValue() || ref == mkTsNullValue()) return falseExpr
        if (ref is UIteExpr<*>) {
            val trueValue = referenceInstanceof(ref.trueBranch.asExpr(addressSort), checkType)
            val falseValue = referenceInstanceof(ref.falseBranch.asExpr(addressSort), checkType)
            return mkIte(ref.condition, trueValue, falseValue)
        }

        // Wrappers and conditional values retain the represented function's identity.
        val isFunctionObject = ref is UConcreteHeapRef && (
            classConstructorSignature(ref) != null || scope.calcOnState { associatedFunction[ref] != null }
            )
        if (isFunctionObject) return runtimeInstanceof(scene.runtimeFunctionType(), checkType)

        if (isAllocatedConcreteHeapRef(ref) && checkType is EtsClassType) {
            // allocConcrete records one runtime type, even when the frontend local has a union type.
            // The stream utility keeps absent, ambiguous or timed-out identities unresolved instead of choosing one.
            val objectType = scope.calcOnState { memory.typeStreamOf(ref).singleOrNull() } as? EtsClassType
            if (objectType != null) return runtimeInstanceof(objectType, checkType)
        }

        val isInstance = scope.calcOnState { memory.types.evalIsSubtype(ref, EtsNominalType(checkType)) }
        mkAnd(mkNotNullOrUndefined(ref), isInstance)
    }

    private fun runtimeInstanceof(objectType: EtsRefType, checkType: EtsRefType): UBoolExpr = with(ctx) {
        val runtimeType = if (objectType == intrinsicDateInstanceType) {
            EtsClassType(intrinsicDateConstructorSignature)
        } else {
            objectType
        }
        val objectClass = hierarchy.classesForType(runtimeType).singleOrNull()
            ?: throw UnsupportedOperationException("Unknown instanceof receiver class: $objectType")
        val constructorClass = hierarchy.classesForType(checkType).singleOrNull()
            ?: throw UnsupportedOperationException("Unknown instanceof constructor class: $checkType")
        mkBool(constructorClass in hierarchy.getAncestors(objectClass))
    }

    /**
     * Resolve the evaluated identity once. `instanceof` can invoke a custom Symbol.hasInstance on its RHS,
     * whereas `new` requires [[Construct]]; an ordinary object with that symbol is still not constructable.
     */
    private fun resolveRuntimeConstructor(
        value: EtsEntity,
        operation: RuntimeConstructorOperation,
    ): EtsClassType? = with(ctx) {
        val constructor = resolve(value) ?: return null
        if (constructor.sort == fp64Sort || constructor.sort == boolSort) return throwTypeError()
        if (constructor == mkTsNullValue() || constructor == mkUndefinedValue()) return throwTypeError()

        if (constructor.sort != addressSort || constructor.isFakeObject()) {
            val target = if (operation == RuntimeConstructorOperation.INSTANCEOF) {
                "instanceof RHS"
            } else {
                "new constructor"
            }
            throw UnsupportedOperationException("Unresolved $target callability is not modeled")
        }

        val constructorRef = constructor as? UConcreteHeapRef
            ?: throw UnsupportedOperationException("Symbolic ${operation.operator} constructor identity is not modeled")
        if (getStringConstantValue(constructorRef) != null) return throwTypeError()

        val signature = classConstructorSignature(constructorRef)
            ?: return rejectNonConstructorValue(constructorRef, operation)
        val clazz = hierarchy.classesForType(EtsClassType(signature)).singleOrNull()
            ?: throw UnsupportedOperationException("Unknown or ambiguous ${operation.operator} class: $signature")
        val hasPotentialCustomHasInstance = hierarchy.getAncestors(clazz).any { ancestor ->
            ancestor.methods.any { method ->
                method.modifiers.isStatic && (method.name == "%computed" || method.name == "Symbol.hasInstance")
            } || ancestor.fields.any { field ->
                field.modifiers.isStatic && (field.name == "%computed" || field.name == "Symbol.hasInstance")
            }
        }
        val hasUnsupportedInstanceOverride = operation == RuntimeConstructorOperation.INSTANCEOF &&
            hasPotentialCustomHasInstance
        if (hasUnsupportedInstanceOverride) {
            throw UnsupportedOperationException("Custom Symbol.hasInstance may override instanceof for $signature")
        }

        EtsClassType(clazz.signature)
    }

    private fun rejectNonConstructorValue(
        ref: UConcreteHeapRef,
        operation: RuntimeConstructorOperation,
    ): Nothing? = with(ctx) {
        val objectType = if (isAllocatedConcreteHeapRef(ref)) {
            scope.calcOnState { memory.typeStreamOf(ref).singleOrNull() }
        } else {
            null
        }
        if (objectType == EtsStringType) return throwTypeError()

        val objectClass = (objectType as? EtsClassType)?.let { type ->
            hierarchy.classesForType(type).singleOrNull()
        }
        if (objectClass != null) {
            // Computed members may include Symbol.hasInstance, so their instances need a separate model.
            val ordinaryObject = objectClass.category == EtsClassCategory.CLASS ||
                objectClass.category == EtsClassCategory.OBJECT
            val hasComputedMember = hierarchy.getAncestors(objectClass).any { ancestor ->
                ancestor.methods.any { it.name == "%computed" || it.name == "Symbol.hasInstance" } ||
                    ancestor.fields.any { it.name == "%computed" || it.name == "Symbol.hasInstance" }
            }
            val isFunction = scope.calcOnState { associatedFunction[ref] != null }

            val mayHandleInstanceof = operation == RuntimeConstructorOperation.INSTANCEOF && hasComputedMember
            val isKnownNonConstructor = ordinaryObject && !mayHandleInstanceof && !isFunction
            if (isKnownNonConstructor) return throwTypeError()
        }

        throw UnsupportedOperationException("Unknown ${operation.operator} constructor value: $ref")
    }

    private fun throwTypeError(): Nothing? {
        scope.doWithState {
            this.throwTypeError()
        }

        return null
    }

    // endregion

    // region CALL

    override fun visit(expr: EtsInstanceCallExpr): UExpr<*>? = handleInstanceCall(expr)

    override fun visit(expr: EtsStaticCallExpr): UExpr<*>? = handleStaticCall(expr)

    override fun visit(expr: EtsPtrCallExpr): UExpr<out USort>? = with(ctx) {
        if (expr.isBuiltInNumberConverter()) {
            return handleNumberConverter(expr.args)
        }

        if (isBuiltInStringConverter(expr)) {
            return handleStringConverter(expr.args)
        }

        when (val result = scope.calcOnState { methodResult }) {
            is TsMethodResult.Success -> {
                scope.doWithState { methodResult = TsMethodResult.NoCall }
                result.value
            }

            is TsMethodResult.TsException -> {
                error("Exception should be handled earlier")
            }

            is TsMethodResult.NoCall -> {
                val ptr = resolveCallPointer(expr.ptr) ?: return null
                if (isNativeBoolean(ptr)) return callNativeBoolean(expr.args)

                val captured = (ptr as? UConcreteHeapRef)?.let { scope.calcOnState { capturedInstanceCalls[it] } }
                if (captured != null) return handleCapturedInstanceCall(expr, captured)

                if (isAllocatedConcreteHeapRef(ptr)) {
                    val callback = scope.calcOnState { promiseCallbacks[ptr] }
                    if (callback != null) {
                        val value = resolvePromiseSettlementArguments(expr.args) ?: return null
                        val fakeValue = value.toFakeObject(scope) ?: return null
                        scope.doWithState {
                            if (!isResolved(callback.promise)) {
                                markResolved(callback.promise)
                                setPromiseState(callback.promise, callback.settlement)
                                setResolvedValue(callback.promise, fakeValue)
                            }
                        }
                        return mkUndefinedValue()
                    }

                    val callee = scope.calcOnState { associatedFunction[ptr] }
                    if (callee == null) {
                        dispatchUnresolvedPointer(
                            expr = expr,
                            pointer = ptr,
                            fallbackReason = TsUnknownCallFailureReason.POINTER_TARGET_NOT_FOUND,
                        )
                        return null
                    }
                    val resolvedArgs = mutableListOf<UExpr<*>>()
                    callee.closure?.let(resolvedArgs::add)
                    for (argument in expr.args) {
                        val resolved = resolve(argument) ?: return null
                        resolvedArgs += resolved
                    }

                    when (val approximation = tryApproximateResolvedFunctionCall(callee.method)) {
                        is TsExprApproximationResult.SuccessfulApproximation -> return approximation.expr
                        TsExprApproximationResult.ResolveFailure -> return null
                        TsExprApproximationResult.NoApproximation -> {}
                    }

                    val explicitReceiver = expr.receiver
                    val boundInstance = callee.thisInstance
                    val instance = if (boundInstance != null) {
                        boundInstance
                    } else if (explicitReceiver != null) {
                        val resolvedReceiver = resolve(explicitReceiver) ?: return null
                        resolvedReceiver.asExpr(addressSort)
                    } else {
                        ctx.mkUndefinedValue()
                    }

                    val concreteCall = TsConcreteMethodCallStmt(
                        callee = callee.method,
                        call = expr,
                        resolvedReceiver = ptr,
                        instance = instance,
                        args = resolvedArgs,
                        returnSite = scope.calcOnState { lastStmt },
                    )
                    scope.doWithState { newStmt(concreteCall) }
                } else {
                    dispatchUnresolvedPointer(
                        expr = expr,
                        pointer = ptr,
                        fallbackReason = TsUnknownCallFailureReason.NON_REFERENCE_POINTER,
                    )
                }

                null
            }
        }
    }

    private fun dispatchUnresolvedPointer(
        expr: EtsPtrCallExpr,
        pointer: UExpr<*>,
        fallbackReason: TsUnknownCallFailureReason,
    ) {
        val builtinArrayConstructor = expr.isBuiltInArrayConstructor()
        val failureReason = if (builtinArrayConstructor) {
            TsUnknownCallFailureReason.POINTER_TARGET_NOT_FOUND
        } else {
            fallbackReason
        }
        val resolvedArguments = if (builtinArrayConstructor) {
            val argument = resolve(expr.args.single()) ?: return
            listOf(argument)
        } else {
            List(expr.args.size) { null }
        }

        unknownCallDispatcher.dispatch(
            scope = scope,
            call = expr,
            callSite = scope.calcOnState { lastStmt },
            failureReason = failureReason,
            resolvedReceiver = pointer,
            resolvedArguments = resolvedArguments,
        )
    }

    private fun EtsPtrCallExpr.isBuiltInArrayConstructor(): Boolean {
        if (callee.name != "Array" || ptr.name != "Array" || args.size != 1) {
            return false
        }

        val signature = (ptr.type as? EtsFunctionType)?.signature ?: return false
        val parameter = signature.parameters.singleOrNull() ?: return false
        val returnType = signature.returnType as? EtsArrayType ?: return false
        val signatureFile = signature.enclosingClass.file

        return signatureFile.projectName == UNKNOWN_SIGNATURE_COMPONENT &&
            signatureFile.fileName == UNKNOWN_SIGNATURE_COMPONENT &&
            signature.name.isEmpty() &&
            parameter.type == EtsNumberType &&
            parameter.isOptional &&
            !parameter.isRest &&
            returnType.elementType == EtsAnyType &&
            returnType.dimensions == 1
    }

    private fun EtsPtrCallExpr.isBuiltInNumberConverter(): Boolean {
        val hasBuiltInCallSite = callee.name == "Number" &&
            callee.enclosingClass == EtsClassSignature.UNKNOWN &&
            ptr.name == "Number"
        if (!hasBuiltInCallSite) {
            return false
        }

        val signature = (ptr.type as? EtsFunctionType)?.signature ?: return false
        val parameter = signature.parameters.singleOrNull() ?: return false
        return signature.enclosingClass == EtsClassSignature.UNKNOWN &&
            signature.name.isEmpty() &&
            signature.returnType == EtsNumberType &&
            parameter.type == EtsAnyType &&
            parameter.isOptional &&
            !parameter.isRest
    }

    // endregion

    // region ACCESS

    override fun visit(value: EtsArrayAccess): UExpr<*>? = handleArrayAccess(value)

    override fun visit(value: EtsPropertyRef): UExpr<*>? = handlePropertyRef(value)

    override fun visit(value: EtsInstanceFieldRef): UExpr<*>? = handleInstanceFieldRef(value)

    override fun visit(value: EtsStaticFieldRef): UExpr<*>? = handleStaticFieldRef(value)

    override fun visit(value: EtsCaughtExceptionRef): UExpr<out USort>? {
        return scope.calcOnState { caughtException }
            ?: throw UnsupportedOperationException("Caught exception value is unavailable")
    }

    override fun visit(value: EtsGlobalRef): UExpr<out USort>? {
        logger.warn { "visit(${value::class.simpleName}) is not implemented yet" }
        error("Not supported $value")
    }

    override fun visit(value: EtsClosureFieldRef): UExpr<out USort>? = with(ctx) {
        val obj = resolve(value.base) ?: return null
        check(isAllocatedConcreteHeapRef(obj)) {
            "Closure object should be a concrete heap reference, but got $obj"
        }

        val sort = typeToSort(value.type)
        if (sort is TsUnresolvedSort) {
            val lValue = mkFieldLValue(addressSort, obj, value.fieldName)
            scope.calcOnState { memory.read(lValue) }
        } else {
            val lValue = mkFieldLValue(sort, obj, value.fieldName)
            scope.calcOnState { memory.read(lValue) }
        }
    }

    // endregion

    // region OTHER

    override fun visit(expr: EtsNewExpr): UExpr<out USort>? = with(ctx) {
        expr.constructorValue?.let { return@with constructRuntimeClass(it) }

        val classType = expr.type as? EtsClassType
        val hasRegexName = classType?.signature?.name == "RegExp"
        val hasIntrinsicOwner = classType != null && (
            classType.signature.file == EtsFileSignature.UNKNOWN ||
                scene.sdkClasses.any { owner -> owner.signature == classType.signature }
            )
        val intrinsicRegex = hasRegexName && hasIntrinsicOwner
        if (intrinsicRegex) {
            return@with allocateRegExpLiteral(checkNotNull(classType))
        }

        // Try to resolve the concrete type if possible.
        // Otherwise, create an object with UnclearRefType
        val resolvedType = if (expr.type.isResolved()) {
            scene.projectAndSdkClasses
                .singleOrNull { it.name == expr.type.typeName }?.type
                ?: expr.type
        } else {
            expr.type
        }

        if (expr.type.typeName == "Boolean") {
            val clazz = scene.sdkClasses.filter { it.name == "Boolean" }.maxByOrNull { it.methods.size }
                ?: error("No Boolean class found in SDK")
            return@with scope.calcOnState { memory.allocConcrete(clazz.type) }
        }

        if (expr.type.typeName == "Number") {
            val clazz = scene.sdkClasses.filter { it.name == "Number" }.maxByOrNull { it.methods.size }
                ?: error("No Number class found in SDK")
            return@with scope.calcOnState { memory.allocConcrete(clazz.type) }
        }

        scope.calcOnState { memory.allocConcrete(resolvedType) }
    }

    private fun constructRuntimeClass(constructorValue: EtsValue): UExpr<out USort>? = with(ctx) {
        val constructorType = resolveRuntimeConstructor(constructorValue, operation = RuntimeConstructorOperation.NEW)
            ?: return@with null
        if (constructorType.signature == intrinsicDateConstructorSignature) {
            return@with scope.calcOnState { memory.allocConcrete(intrinsicDateInstanceType) }
        }

        val clazz = scene.projectClasses.singleOrNull { it.signature == constructorType.signature }
            ?: throw UnsupportedOperationException("Unknown new project class: ${constructorType.signature}")

        scope.calcOnState { memory.allocConcrete(clazz.type) }
    }

    override fun visit(expr: EtsNewArrayExpr): UExpr<out USort>? = with(ctx) {
        val arrayType = expr.type

        require(arrayType is EtsArrayType) {
            "Expected EtsArrayType in newArrayExpr, but got ${arrayType::class.simpleName}"
        }

        scope.calcOnState {
            val size = resolve(expr.size) ?: return@calcOnState null

            if (size.sort != fp64Sort) {
                TODO()
            }

            val fpSize = size.asExpr(fp64Sort)
            val validLength = mkValidArrayLength(fpSize)

            scope.fork(
                validLength,
                blockOnFalseState = { throwException("RangeError: Invalid array length: $fpSize") },
            ) ?: return@calcOnState null

            val maximumSupportedLength = mkFp64(options.maxArraySize.toDouble())
            val withinModelCapacity = mkFpLessOrEqualExpr(fpSize, maximumSupportedLength)
            if (scope.checkSat(mkNot(withinModelCapacity)) != null) {
                reportRuntimeFeatureLimitation(
                    reason = TsRuntimeFeatureLimitationReason.ARRAY_LENGTH_CAPACITY,
                    detail = "new Array length exceeds model capacity: $fpSize",
                )
            }
            scope.assert(withinModelCapacity) ?: return@calcOnState null

            val bvSize = mkFpToUint32AfterValidation(fpSize, validLength)

            if (arrayType.elementType is EtsArrayType) {
                TODO("Multidimensional arrays are not supported yet, https://github.com/UnitTestBot/usvm/issues/287")
            }

            val descriptor = arrayDescriptorOf(arrayType)
            val address = memory.allocConcrete(descriptor)
            memory.initializeArrayLength(address, descriptor, sizeSort, bvSize.asExpr(sizeSort))
            knownArrayPropertyPresence += address

            address
        }
    }

    // endregion
}

class TsSimpleValueResolver(
    private val ctx: TsContext,
    private val scope: TsStepScope,
    private val observer: TsInterpreterObserver? = null,
) : EtsValue.Visitor<UExpr<out USort>?> {

    private fun stopFunctionReferenceResolution(detail: String) {
        val reason = TsRuntimeFeatureLimitationReason.FUNCTION_REFERENCE_RESOLUTION
        scope.doWithState {
            observer?.onRuntimeFeatureLimitationSafely(
                TsRuntimeFeatureLimitationEvent(statement = lastStmt, reason = reason, detail = detail),
            )
            terminateAsUnsupported(reason = "$reason: $detail")
        }
    }

    private fun hasSourceBinding(local: EtsLocal): Boolean {
        val currentMethod = scope.calcOnState { lastEnteredMethod }
        val isCurrentLocal = ctx.getLocalIdx(local, currentMethod) != null
        val isParameter = currentMethod.parameters.any { it.name == local.name }
        if (isCurrentLocal || isParameter) return true

        val currentFile = currentMethod.enclosingClass?.declaringFile
        val defaultClass = currentFile?.classes?.firstOrNull { it.name == DEFAULT_ARK_CLASS_NAME }
        val defaultMethod = defaultClass?.methods?.firstOrNull { it.name == DEFAULT_ARK_METHOD_NAME }
        val isGlobal = defaultMethod?.cfg?.stmts
            ?.filterIsInstance<EtsAssignStmt>()
            ?.any { (it.lhv as? EtsLocal)?.name == local.name } == true
        val isImported = currentFile?.importInfos?.any { it.name == local.name } == true

        return isGlobal || isImported
    }

    private fun resolveLocal(local: EtsValue): UExpr<*>? = with(ctx) {
        check(local is EtsLocal || local is EtsThis || local is EtsParameterRef) {
            "Expected EtsLocal, EtsThis, or EtsParameterRef, but got ${local::class.java}: $local"
        }

        val currentMethod = scope.calcOnState { lastEnteredMethod }

        // Handle closures
        if (local is EtsLocal && local.name.startsWith("%closures")) {
            val idx = getLocalIdx(local, currentMethod)
            if (idx != null) {
                val initializedSort = scope.calcOnState { getSortForLocal(idx) }
                if (initializedSort != null) {
                    val lValue = mkRegisterStackLValue(initializedSort, idx)
                    return scope.calcOnState { memory.read(lValue) }
                }
            }

            val type = local.type
            check(type is EtsLexicalEnvType)
            val obj = allocateConcreteRef()
            for (captured in type.closures) {
                val resolvedCaptured = resolveLocal(captured) ?: return null
                assignToClosureField(scope, obj, captured.name, captured.type, resolvedCaptured) ?: return null
            }
            return obj
        }

        // Locals in %dflt method are a little bit *special*...
        if (currentMethod.name == DEFAULT_ARK_METHOD_NAME) {
            val file = currentMethod.enclosingClass!!.declaringFile!!
            if (local is EtsLocal) {
                val name = local.name
                if (!name.startsWith("%") && !name.startsWith("_tmp") && name != "this") {
                    logger.info {
                        "Reading global variable in %dflt: $local in $file"
                    }
                    return readGlobal(scope, file, name)
                }
            }
        }

        // Get local index
        val idx = getLocalIdx(local, currentMethod)

        // If local is found in the current method:
        if (idx != null) {
            return scope.calcOnState {
                val sort = getOrPutSortForLocal(idx) {
                    val type = local.tryGetKnownType(currentMethod)
                    typeToSort(type).let {
                        if (it is TsUnresolvedSort) {
                            addressSort
                        } else {
                            it
                        }
                    }
                }
                val lValue = mkRegisterStackLValue(sort, idx)
                memory.read(lValue)
            }
        }

        // Local not found, either global or imported
        val file = currentMethod.enclosingClass!!.declaringFile!!
        val globals = file.getGlobals()

        require(local is EtsLocal) {
            "Only locals are supported here, but got ${local::class.java}: $local"
        }

        // If local is a global variable:
        val isGlobal = globals.any { it.name == local.name }
        if (isGlobal) {
            logger.info { "Reading global variable: $local in $file" }
            return readGlobal(scope, file, local.name)
        }

        // If local is an imported variable:
        val importInfo = file.importInfos.find { it.name == local.name }
        if (importInfo != null) {
            when (val resolutionResult = scene.resolveImportInfo(file, importInfo)) {
                is SymbolResolutionResult.Success -> {
                    val importedFile = resolutionResult.file
                    val importedName = resolutionResult.exportInfo.originalName
                    logger.info { "Reading imported variable: $importedName from $importedFile" }
                    return readGlobal(scope, importedFile, importedName)
                }

                is SymbolResolutionResult.FileNotFound -> {
                    logger.error { "Cannot resolve import for '$local': ${resolutionResult.reason}" }
                    scope.assert(falseExpr)
                    return null
                }

                is SymbolResolutionResult.SymbolNotFound -> {
                    logger.error { "Cannot find symbol '$local' in '${resolutionResult.file.name}': ${resolutionResult.reason}" }
                    scope.assert(falseExpr)
                    return null
                }
            }
        }

        val nativeMath = scope.calcOnState { nativeMathGlobal(file = file, name = local.name) }
        if (nativeMath != null) return nativeMath

        logger.error { "Cannot resolve local variable '$local' in method: $currentMethod" }
        scope.assert(falseExpr)
        return null
    }

    override fun visit(local: EtsLocal): UExpr<out USort>? {
        if (local.name == "Math") {
            val currentMethod = scope.calcOnState { lastEnteredMethod }
            val sourceParameter = currentMethod.parameters.any { it.name == local.name }
            val sourceAssignment = currentMethod.cfg.stmts.filterIsInstance<EtsAssignStmt>()
                .any { (it.lhv as? EtsLocal)?.name == local.name }
            // Frontend locals also contain reads of implicit globals; only actual bindings shadow Math.
            if (!sourceParameter && !sourceAssignment) {
                val file = requireNotNull(currentMethod.enclosingClass?.declaringFile)
                val nativeMath = scope.calcOnState { nativeMathGlobal(file = file, name = local.name) }
                if (nativeMath != null) return nativeMath
            }
        }

        val isNonFiniteNumericName = local.name == "NaN" || local.name == "Infinity"
        if (isNonFiniteNumericName && hasSourceBinding(local)) {
            return resolveLocal(local)
        }

        if (local.name == "NaN") {
            return ctx.mkFp64NaN()
        }
        if (local.name == "Infinity") {
            return ctx.mkFpInf(signBit = false, ctx.fp64Sort)
        }

        if (local.name.startsWith(NAMED_FUNCTION_REFERENCE_PREFIX)) {
            val signature = (local.type as? EtsFunctionType)?.signature
            val methods = ctx.scene.projectAndSdkClasses
                .filter { it.signature == signature?.enclosingClass }
                .flatMap { it.methods }
                .filter { it.signature == signature && it.cfg.stmts.isNotEmpty() }
            if (methods.size != 1) {
                stopFunctionReferenceResolution(
                    detail = "Cannot uniquely resolve named function reference $local: " +
                        "${methods.size} executable targets",
                )
                return null
            }

            return scope.calcOnState { getMethodRef(methods.single(), closure = null) }
        }

        if (local.name.startsWith(ANONYMOUS_METHOD_PREFIX)) {
            val currentMethod = scope.calcOnState { lastEnteredMethod }
            // Anonymous names repeat across files, including the synthetic %dflt classes.
            val referenceOwner = (local.type as? EtsFunctionType)?.signature?.enclosingClass
            val hasSourceOwner = referenceOwner != null && referenceOwner.file != EtsFileSignature.UNKNOWN
            val owner = if (hasSourceOwner) referenceOwner else currentMethod.signature.enclosingClass
            val methods = ctx.scene.projectAndSdkClasses
                .filter { it.signature == owner }
                .flatMap { it.methods }
                .filter { it.name == local.name && it.cfg.stmts.isNotEmpty() }
            if (methods.size != 1) {
                stopFunctionReferenceResolution(
                    detail = "Cannot uniquely resolve anonymous function reference $local in $owner: " +
                        "${methods.size} executable targets",
                )
                return null
            }
            val method = methods.single()
            val closureParameter = method.parameters
                .firstOrNull()
                ?.takeIf { it.type is EtsLexicalEnvType }
            val closure: UHeapRef? = if (closureParameter != null) {
                val closureLocal = EtsLocal(closureParameter.name, closureParameter.type)
                val resolved = resolveLocal(closureLocal) ?: return null
                resolved.asExpr(ctx.addressSort)
            } else {
                null
            }
            val ref = scope.calcOnState { getMethodRef(method, closure = closure) }
            return ref
        }

        val currentMethod = scope.calcOnState { lastEnteredMethod }
        val isGlobalThis = local.name == "globalThis" && (local.type as? EtsUnclearRefType)?.name == local.name
        val mayBeBuiltin = isGlobalThis || local.type is EtsFunctionType
        if (mayBeBuiltin && local !in currentMethod.getDeclaredLocals()) {
            val currentFile = currentMethod.enclosingClass?.declaringFile
            val defaultClass = currentFile?.classes?.firstOrNull { it.name == DEFAULT_ARK_CLASS_NAME }
            val defaultMethod = defaultClass?.methods?.firstOrNull { it.name == DEFAULT_ARK_METHOD_NAME }
            val isParameter = currentMethod.parameters.any { it.name == local.name }
            val isGlobal = defaultMethod?.getDeclaredLocals()?.any { it.name == local.name } == true
            val isImported = currentFile?.importInfos?.any { it.name == local.name } == true
            val hasSourceBinding = isParameter || isGlobal || isImported
            if (hasSourceBinding) return resolveLocal(local)

            // A symbolic local would let writes through globalThis silently bypass built-in bindings.
            if (isGlobalThis) {
                scope.doWithState { terminateAsUnsupported(reason = "The globalThis object is not modeled") }
                return null
            }

            if (local.name == "Symbol") {
                throw UnsupportedOperationException("Builtin Symbol values are not modeled")
            }

            if (local.name == "Math") return resolveLocal(local)

            val nativeBoolean = ctx.nativeBooleanGlobal(scope, local, currentMethod)
            if (nativeBoolean != null) {
                if (!ctx.booleanBindingWasWritten(scope, nativeBoolean)) return nativeBoolean

                scope.doWithState { terminateAsUnsupported(reason = "The Boolean binding may have been replaced") }
                return null
            }

            val sdkConstructor = ctx.scene.sdkConstructorForGlobal(local)
            if (sdkConstructor != null) return ctx.classConstructorRef(sdkConstructor.signature, scope)

            // TODO: function pointers should be "singletons"
            return scope.calcOnState { memory.allocConcrete(local.type) }
        }

        return resolveLocal(local)
    }

    override fun visit(value: EtsParameterRef): UExpr<out USort>? {
        return resolveLocal(value)
    }

    override fun visit(value: EtsThis): UExpr<out USort>? {
        return resolveLocal(value)
    }

    override fun visit(value: EtsClassValueRef): UExpr<out USort> = ctx.classConstructorRef(value.signature, scope)

    override fun visit(value: EtsConstant): UExpr<out USort> = with(ctx) {
        logger.warn { "visit(${value::class.simpleName}) is not implemented yet" }
        error("Not supported $value")
    }

    override fun visit(value: EtsStringConstant): UExpr<out USort> = with(ctx) {
        mkStringConstant(value.value, scope)
    }

    override fun visit(value: EtsBooleanConstant): UExpr<out USort> = with(ctx) {
        mkBool(value.value)
    }

    override fun visit(value: EtsNumberConstant): UExpr<out USort> = with(ctx) {
        mkFp64(value.value)
    }

    override fun visit(value: EtsNullConstant): UExpr<out USort> = with(ctx) {
        mkTsNullValue()
    }

    override fun visit(value: EtsUndefinedConstant): UExpr<out USort> = with(ctx) {
        mkUndefinedValue()
    }

    override fun visit(value: EtsArrayAccess): UExpr<out USort>? = with(ctx) {
        error("Should not be called")
    }

    override fun visit(value: EtsInstanceFieldRef): UExpr<out USort> = with(ctx) {
        error("Should not be called")
    }

    override fun visit(value: EtsStaticFieldRef): UExpr<out USort> = with(ctx) {
        error("Should not be called")
    }

    override fun visit(value: EtsCaughtExceptionRef): UExpr<out USort>? {
        error("Should not be called")
    }

    override fun visit(value: EtsGlobalRef): UExpr<out USort>? {
        error("Should not be called")
    }

    override fun visit(value: EtsClosureFieldRef): UExpr<out USort>? {
        error("Should not be called")
    }
}

/** The RHS protocols differ: instanceof uses @@hasInstance, while new requires [[Construct]]. */
private enum class RuntimeConstructorOperation(val operator: String) {
    INSTANCEOF(operator = "instanceof"),
    NEW(operator = "new"),
}
