package org.usvm.machine.operator

import io.ksmt.expr.KBvToFpExpr
import io.ksmt.expr.KFp64Value
import io.ksmt.sort.KFp64Sort
import io.ksmt.utils.asExpr
import io.ksmt.utils.cast
import mu.KotlinLogging
import org.jacodb.ets.model.EtsStringType
import org.usvm.UAddressSort
import org.usvm.UBoolExpr
import org.usvm.UBoolSort
import org.usvm.UConcreteHeapRef
import org.usvm.UExpr
import org.usvm.UHeapRef
import org.usvm.UIteExpr
import org.usvm.USort
import org.usvm.api.evalTypeEquals
import org.usvm.isFalse
import org.usvm.isTrue
import org.usvm.machine.TsContext
import org.usvm.machine.TsSizeSort
import org.usvm.machine.expr.ensureTruthinessSupported
import org.usvm.machine.expr.mkIsNullOrUndefined
import org.usvm.machine.expr.mkNotNullOrUndefined
import org.usvm.machine.expr.mkNumericExpr
import org.usvm.machine.expr.mkNumericExprWithGuard
import org.usvm.machine.expr.mkTruthyExpr
import org.usvm.machine.interpreter.TsStepScope
import org.usvm.machine.state.prepareStringBacking
import org.usvm.machine.types.ExprWithTypeConstraint
import org.usvm.machine.types.iteWriteIntoFakeObject
import org.usvm.util.boolToFp
import org.usvm.util.mkStringBackingElementLValue
import org.usvm.util.mkStringBackingLValue
import org.usvm.util.mkStringBackingLengthLValue

private fun TsContext.stringReferenceKind(
    reference: UHeapRef,
    scope: TsStepScope,
): UBoolExpr {
    if (reference is UIteExpr<*>) {
        val trueReference = reference.trueBranch.asExpr(addressSort)
        val falseReference = reference.falseBranch.asExpr(addressSort)
        val trueIsString = stringReferenceKind(trueReference, scope)
        val falseIsString = stringReferenceKind(falseReference, scope)

        return mkIte(reference.condition, trueIsString, falseIsString)
    }

    return scope.calcOnState { memory.types.evalTypeEquals(reference, EtsStringType) }
}

private fun TsContext.stringReferenceAndKind(
    value: UExpr<*>,
    scope: TsStepScope,
): Pair<UHeapRef?, UBoolExpr> {
    val (reference, referenceKind) = when {
        value.isFakeObject() -> value.extractRef(scope) to value.getFakeType(scope).refTypeExpr
        value.sort == addressSort -> value.asExpr(addressSort) to trueExpr
        else -> return null to falseExpr
    }

    val stringKind = stringReferenceKind(reference, scope)

    return reference to mkAnd(referenceKind, stringKind)
}

private fun TsContext.primitiveStringKind(
    value: UExpr<*>,
    scope: TsStepScope,
): UBoolExpr {
    if (value is UIteExpr<*>) {
        val trueIsString = primitiveStringKind(value.trueBranch, scope)
        val falseIsString = primitiveStringKind(value.falseBranch, scope)

        return mkIte(value.condition, trueIsString, falseIsString)
    }

    return stringReferenceAndKind(value, scope).second
}

/** Compare backed primitive strings by the first differing UTF-16 code unit, then by length. */
private fun TsContext.stringValueLessThan(
    lhs: UHeapRef,
    rhs: UHeapRef,
    scope: TsStepScope,
    activeGuard: UBoolExpr,
): UBoolExpr {
    if (lhs is UIteExpr<*>) {
        val trueGuard = mkAnd(activeGuard, lhs.condition)
        val falseGuard = mkAnd(activeGuard, mkNot(lhs.condition))
        val trueResult = stringValueLessThan(lhs.trueBranch.asExpr(addressSort), rhs, scope, trueGuard)
        val falseResult = stringValueLessThan(lhs.falseBranch.asExpr(addressSort), rhs, scope, falseGuard)

        return mkIte(lhs.condition, trueResult, falseResult)
    }

    if (rhs is UIteExpr<*>) {
        val trueGuard = mkAnd(activeGuard, rhs.condition)
        val falseGuard = mkAnd(activeGuard, mkNot(rhs.condition))
        val trueResult = stringValueLessThan(lhs, rhs.trueBranch.asExpr(addressSort), scope, trueGuard)
        val falseResult = stringValueLessThan(lhs, rhs.falseBranch.asExpr(addressSort), scope, falseGuard)

        return mkIte(rhs.condition, trueResult, falseResult)
    }

    val lhsConstant = (lhs as? UConcreteHeapRef)?.let(::getStringConstantValue)
    val rhsConstant = (rhs as? UConcreteHeapRef)?.let(::getStringConstantValue)
    if (lhsConstant != null && rhsConstant != null) {
        return if (lhsConstant < rhsConstant) trueExpr else falseExpr
    }

    val (lhsBound, rhsBound, machineBound) = scope.calcOnState {
        Triple(boundedStringBackingRefs[lhs], boundedStringBackingRefs[rhs], maxStringLength)
    }
    val backedWithinLimit = lhsBound != null && rhsBound != null &&
        lhsBound >= 0 && lhsBound <= machineBound &&
        rhsBound >= 0 && rhsBound <= machineBound
    val unsupportedReason = "Relational string comparison needs bounded primitive string backings"
    if (!backedWithinLimit) {
        val inactive = scope.fork(mkNot(activeGuard), blockOnFalseState = {
            terminateAsUnsupported(reason = unsupportedReason)
        })
        if (inactive == null) throw UnsupportedOperationException(unsupportedReason)

        return falseExpr
    }

    val leftBound = requireNotNull(lhsBound)
    val rightBound = requireNotNull(rhsBound)
    val comparison = scope.calcOnState {
        val leftChars = memory.read(mkStringBackingLValue(lhs))
        val rightChars = memory.read(mkStringBackingLValue(rhs))
        val leftLengthLocation = mkStringBackingLengthLValue(leftChars)
        val leftLength = memory.read(leftLengthLocation)
        val rightLengthLocation = mkStringBackingLengthLValue(rightChars)
        val rightLength = memory.read(rightLengthLocation)

        StringComparisonData(
            lhsChars = leftChars,
            rhsChars = rightChars,
            lhsLength = leftLength,
            rhsLength = rightLength,
            maxLength = maxOf(leftBound, rightBound),
        )
    }
    val zero = mkBv(0)
    val leftLengthNonnegative = mkBvSignedGreaterOrEqualExpr(comparison.lhsLength, zero)
    val leftBoundExpr = mkBv(leftBound)
    val leftLengthWithinBound = mkBvSignedLessOrEqualExpr(comparison.lhsLength, leftBoundExpr)
    val rightLengthNonnegative = mkBvSignedGreaterOrEqualExpr(comparison.rhsLength, zero)
    val rightBoundExpr = mkBv(rightBound)
    val rightLengthWithinBound = mkBvSignedLessOrEqualExpr(comparison.rhsLength, rightBoundExpr)
    val lengthsWithinBounds = mkAnd(
        leftLengthNonnegative,
        leftLengthWithinBound,
        rightLengthNonnegative,
        rightLengthWithinBound,
    )
    val supported = mkOr(mkNot(activeGuard), lengthsWithinBounds)
    val currentSupported = scope.fork(supported, blockOnFalseState = {
        terminateAsUnsupported(reason = unsupportedReason)
    })
    if (currentSupported == null) throw UnsupportedOperationException(unsupportedReason)

    var lessThan = mkBvSignedLessExpr(comparison.lhsLength, comparison.rhsLength)
    for (index in (0 until comparison.maxLength).reversed()) {
        val position = mkBv(index)
        val bothHaveCodeUnit = mkAnd(
            mkBvSignedLessExpr(position, comparison.lhsLength),
            mkBvSignedLessExpr(position, comparison.rhsLength),
        )
        val (leftCodeUnit, rightCodeUnit) = scope.calcOnState {
            memory.read(mkStringBackingElementLValue(comparison.lhsChars, position)) to
                memory.read(mkStringBackingElementLValue(comparison.rhsChars, position))
        }
        val differingCodeUnits = mkAnd(bothHaveCodeUnit, mkNot(mkEq(leftCodeUnit, rightCodeUnit)))

        lessThan = mkIte(differingCodeUnits, mkBvUnsignedLessExpr(leftCodeUnit, rightCodeUnit), lessThan)
    }

    return lessThan
}

private fun TsContext.relationalComparison(
    lhs: UExpr<*>,
    rhs: UExpr<*>,
    scope: TsStepScope,
    activeGuard: UBoolExpr,
    comparison: TsBinaryOperator.Relational.Comparison,
): UBoolExpr {
    if (lhs is UIteExpr<*>) {
        val trueGuard = mkAnd(activeGuard, lhs.condition)
        val falseGuard = mkAnd(activeGuard, mkNot(lhs.condition))
        val trueResult = relationalComparison(lhs.trueBranch, rhs, scope, trueGuard, comparison)
        val falseResult = relationalComparison(lhs.falseBranch, rhs, scope, falseGuard, comparison)

        return mkIte(lhs.condition, trueResult, falseResult)
    }

    if (rhs is UIteExpr<*>) {
        val trueGuard = mkAnd(activeGuard, rhs.condition)
        val falseGuard = mkAnd(activeGuard, mkNot(rhs.condition))
        val trueResult = relationalComparison(lhs, rhs.trueBranch, scope, trueGuard, comparison)
        val falseResult = relationalComparison(lhs, rhs.falseBranch, scope, falseGuard, comparison)

        return mkIte(rhs.condition, trueResult, falseResult)
    }

    val (lhsReference, lhsString) = stringReferenceAndKind(lhs, scope)
    val (rhsReference, rhsString) = stringReferenceAndKind(rhs, scope)
    val bothStrings = mkAnd(lhsString, rhsString)
    val stringGuard = mkAnd(activeGuard, bothStrings)
    val numericGuard = mkAnd(activeGuard, mkNot(bothStrings))

    val leftNumber = mkNumericExprWithGuard(expr = lhs, scope = scope, activeGuard = numericGuard)
    val rightNumber = mkNumericExprWithGuard(expr = rhs, scope = scope, activeGuard = numericGuard)
    val numericResult = when (comparison) {
        TsBinaryOperator.Relational.Comparison.LT -> mkFpLessExpr(leftNumber, rightNumber)
        TsBinaryOperator.Relational.Comparison.GT -> mkFpGreaterExpr(leftNumber, rightNumber)
        TsBinaryOperator.Relational.Comparison.LTE -> mkFpLessOrEqualExpr(leftNumber, rightNumber)
        TsBinaryOperator.Relational.Comparison.GTE -> mkFpGreaterOrEqualExpr(leftNumber, rightNumber)
    }
    if (lhsReference == null || rhsReference == null) return numericResult

    val stringResult = when (comparison) {
        TsBinaryOperator.Relational.Comparison.LT -> {
            stringValueLessThan(lhsReference, rhsReference, scope, stringGuard)
        }
        TsBinaryOperator.Relational.Comparison.GT -> {
            stringValueLessThan(rhsReference, lhsReference, scope, stringGuard)
        }
        TsBinaryOperator.Relational.Comparison.LTE -> {
            mkNot(stringValueLessThan(rhsReference, lhsReference, scope, stringGuard))
        }
        TsBinaryOperator.Relational.Comparison.GTE -> {
            mkNot(stringValueLessThan(lhsReference, rhsReference, scope, stringGuard))
        }
    }

    return mkIte(bothStrings, stringResult, numericResult)
}

private val logger = KotlinLogging.logger {}

/** Strings are primitive values even though the TS heap stores their UTF-16 contents behind references. */
private fun TsContext.stringValueEquals(
    lhs: UHeapRef,
    rhs: UHeapRef,
    sameReference: UBoolExpr,
    activeGuard: UBoolExpr,
    scope: TsStepScope,
): UBoolExpr? {
    val lhsConstant = (lhs as? UConcreteHeapRef)?.let(::getStringConstantValue)
    val rhsConstant = (rhs as? UConcreteHeapRef)?.let(::getStringConstantValue)
    if (lhsConstant != null && rhsConstant != null) {
        return if (lhsConstant == rhsConstant) trueExpr else falseExpr
    }

    val (lhsIsString, rhsIsString) = scope.calcOnState {
        memory.types.evalTypeEquals(lhs, EtsStringType) to memory.types.evalTypeEquals(rhs, EtsStringType)
    }
    if (lhsIsString.isFalse || rhsIsString.isFalse) return falseExpr

    val bothStrings = mkAnd(lhsIsString, rhsIsString)
    val lhsNonNullish = mkNotNullOrUndefined(lhs)
    val rhsNonNullish = mkNotNullOrUndefined(rhs)
    val stringComparisonGuard = mkAnd(activeGuard, bothStrings, lhsNonNullish, rhsNonNullish)
    scope.prepareStringBacking(lhs, stringComparisonGuard) ?: return null
    scope.prepareStringBacking(rhs, stringComparisonGuard) ?: return null

    val missingBacking = scope.calcOnState {
        (lhsConstant == null && lhs !in boundedStringBackingRefs) ||
            (rhsConstant == null && rhs !in boundedStringBackingRefs)
    }
    // An alias of a known literal has that literal's value without reading a symbolic backing array.
    val knownLiteralAlias = if (lhsConstant != null || rhsConstant != null) sameReference else falseExpr
    val notBothStrings = mkNot(bothStrings)
    val lhsNullish = mkIsNullOrUndefined(lhs)
    val rhsNullish = mkIsNullOrUndefined(rhs)
    if (missingBacking) {
        val supportedWithoutBacking = mkOr(
            mkNot(activeGuard),
            knownLiteralAlias,
            lhsNullish,
            rhsNullish,
            notBothStrings,
        )
        scope.fork(supportedWithoutBacking, blockOnFalseState = {
            terminateAsUnsupported(reason = "String equality needs a modeled string backing for dynamic references")
        }) ?: return null
        return falseExpr
    }

    val comparison = scope.calcOnState {
        val lhsChars = memory.read(mkStringBackingLValue(lhs))
        val rhsChars = memory.read(mkStringBackingLValue(rhs))
        val lhsLength = memory.read(mkStringBackingLengthLValue(lhsChars))
        val rhsLength = memory.read(mkStringBackingLengthLValue(rhsChars))

        StringComparisonData(
            lhsChars = lhsChars,
            rhsChars = rhsChars,
            lhsLength = lhsLength,
            rhsLength = rhsLength,
            maxLength = maxOf(
                boundedStringBackingRefs[lhs] ?: maxStringLength,
                boundedStringBackingRefs[rhs] ?: maxStringLength,
            ),
        )
    }

    val zero = mkBv(0)
    val maximum = mkBv(comparison.maxLength)
    val boundedLengths = mkAnd(
        if (lhsConstant == null) {
            mkAnd(
                mkBvSignedGreaterOrEqualExpr(comparison.lhsLength, zero),
                mkBvSignedLessOrEqualExpr(comparison.lhsLength, maximum),
            )
        } else {
            trueExpr
        },
        if (rhsConstant == null) {
            mkAnd(
                mkBvSignedGreaterOrEqualExpr(comparison.rhsLength, zero),
                mkBvSignedLessOrEqualExpr(comparison.rhsLength, maximum),
            )
        } else {
            trueExpr
        },
    )
    val supported = mkOr(
        mkNot(activeGuard),
        knownLiteralAlias,
        lhsNullish,
        rhsNullish,
        notBothStrings,
        boundedLengths,
    )
    scope.fork(supported, blockOnFalseState = {
        terminateAsUnsupported(reason = "String equality requires symbolic string length in 0..${comparison.maxLength}")
    }) ?: return null

    // Known literals supply a tighter comparison bound; all other string lengths are constrained above.
    val comparisonLength = lhsConstant?.length ?: rhsConstant?.length ?: comparison.maxLength
    val equalCharacters = (0 until comparisonLength).map { index ->
        val position = mkBv(index)
        val lhsCharacter = scope.calcOnState {
            memory.read(mkStringBackingElementLValue(comparison.lhsChars, position))
        }
        val rhsCharacter = scope.calcOnState {
            memory.read(mkStringBackingElementLValue(comparison.rhsChars, position))
        }
        mkImplies(mkBvSignedLessExpr(position, comparison.lhsLength), mkEq(lhsCharacter, rhsCharacter))
    }

    return mkAnd(lhsIsString, rhsIsString, mkEq(comparison.lhsLength, comparison.rhsLength), mkAnd(equalCharacters))
}

private data class StringComparisonData(
    val lhsChars: UHeapRef,
    val rhsChars: UHeapRef,
    val lhsLength: UExpr<TsSizeSort>,
    val rhsLength: UExpr<TsSizeSort>,
    val maxLength: Int,
)

private fun TsContext.referenceOrStringValueEquals(
    lhs: UHeapRef,
    rhs: UHeapRef,
    scope: TsStepScope,
    activeGuard: UBoolExpr = trueExpr,
): UBoolExpr? {
    if (lhs is UIteExpr<*>) {
        val trueGuard = mkAnd(activeGuard, lhs.condition)
        val falseGuard = mkAnd(activeGuard, mkNot(lhs.condition))
        val trueResult = referenceOrStringValueEquals(lhs.trueBranch.asExpr(addressSort), rhs, scope, trueGuard)
            ?: return null
        val falseResult = referenceOrStringValueEquals(lhs.falseBranch.asExpr(addressSort), rhs, scope, falseGuard)
            ?: return null
        return mkIte(lhs.condition, trueResult, falseResult)
    }
    if (rhs is UIteExpr<*>) {
        return referenceOrStringValueEquals(rhs, lhs, scope, activeGuard)
    }

    val sameReference = mkHeapRefEq(lhs, rhs)
    if (sameReference.isTrue) return trueExpr

    val comparesNullishConstant = mkIsNullOrUndefined(lhs).isTrue || mkIsNullOrUndefined(rhs).isTrue
    if (comparesNullishConstant) return sameReference

    val equalStringValues = stringValueEquals(lhs, rhs, sameReference, activeGuard, scope) ?: return null
    return mkOr(sameReference, equalStringValues)
}

sealed interface TsBinaryOperator {

    fun TsContext.onBool(
        lhs: UBoolExpr,
        rhs: UBoolExpr,
        scope: TsStepScope,
    ): UExpr<*>?

    fun TsContext.onFp(
        lhs: UExpr<KFp64Sort>,
        rhs: UExpr<KFp64Sort>,
        scope: TsStepScope,
    ): UExpr<*>?

    fun TsContext.onRef(
        lhs: UHeapRef,
        rhs: UHeapRef,
        scope: TsStepScope,
    ): UExpr<*>?

    fun TsContext.onRefWithGuard(
        lhs: UHeapRef,
        rhs: UHeapRef,
        scope: TsStepScope,
        activeGuard: UBoolExpr,
    ): UExpr<*>? = onRef(lhs, rhs, scope)

    fun TsContext.resolveFakeObject(
        lhs: UExpr<*>,
        rhs: UExpr<*>,
        scope: TsStepScope,
    ): UExpr<*>?

    fun TsContext.resolveFakeObjectWithGuard(
        lhs: UExpr<*>,
        rhs: UExpr<*>,
        scope: TsStepScope,
        activeGuard: UBoolExpr,
    ): UExpr<*>? = resolveFakeObject(lhs, rhs, scope)

    fun TsContext.internalResolve(
        lhs: UExpr<*>,
        rhs: UExpr<*>,
        scope: TsStepScope,
    ): UExpr<*>?

    fun TsContext.internalResolveWithGuard(
        lhs: UExpr<*>,
        rhs: UExpr<*>,
        scope: TsStepScope,
        activeGuard: UBoolExpr,
    ): UExpr<*>? = internalResolve(lhs, rhs, scope)

    fun TsContext.resolve(
        lhs: UExpr<*>,
        rhs: UExpr<*>,
        scope: TsStepScope,
        activeGuard: UBoolExpr = trueExpr,
    ): UExpr<*>? {
        if (lhs is UIteExpr<*>) {
            val trueBranchGuard = mkAnd(activeGuard, lhs.condition)
            val falseBranchGuard = mkAnd(activeGuard, mkNot(lhs.condition))
            val trueBranch = resolve(lhs.trueBranch, rhs, scope, trueBranchGuard) ?: return null
            val falseBranch = resolve(lhs.falseBranch, rhs, scope, falseBranchGuard) ?: return null
            return lhs.ctx.mkIte(
                lhs.condition,
                trueBranch.asExpr(falseBranch.sort),
                falseBranch.asExpr(trueBranch.sort)
            )
        }

        if (rhs is UIteExpr<*>) {
            val trueBranchGuard = mkAnd(activeGuard, rhs.condition)
            val falseBranchGuard = mkAnd(activeGuard, mkNot(rhs.condition))
            val trueBranch = resolve(lhs, rhs.trueBranch, scope, trueBranchGuard) ?: return null
            val falseBranch = resolve(lhs, rhs.falseBranch, scope, falseBranchGuard) ?: return null
            return lhs.ctx.mkIte(
                rhs.condition,
                trueBranch.asExpr(falseBranch.sort),
                falseBranch.asExpr(trueBranch.sort)
            )
        }

        val lhsValue = lhs.extractSingleValueFromFakeObjectOrNull(scope) ?: lhs
        val rhsValue = rhs.extractSingleValueFromFakeObjectOrNull(scope) ?: rhs

        if (lhsValue.isFakeObject() || rhsValue.isFakeObject()) {
            return resolveFakeObjectWithGuard(lhsValue, rhsValue, scope, activeGuard)
        }

        val lhsSort = lhsValue.sort
        if (lhsSort == rhsValue.sort) {
            return when (lhsSort) {
                boolSort -> onBool(lhsValue.asExpr(boolSort), rhsValue.asExpr(boolSort), scope)
                fp64Sort -> onFp(lhsValue.asExpr(fp64Sort), rhsValue.asExpr(fp64Sort), scope)
                addressSort -> onRefWithGuard(
                    lhsValue.asExpr(addressSort),
                    rhsValue.asExpr(addressSort),
                    scope,
                    activeGuard,
                )
                else -> TODO("Unsupported sort $lhsSort")
            }
        }

        return internalResolveWithGuard(lhsValue, rhsValue, scope, activeGuard)
    }

    @Suppress("LongMethod")
    fun <R : USort> TsContext.commonResolveFakeObject(
        lhs: UExpr<*>,
        rhs: UExpr<*>,
        scope: TsStepScope,
        resultSort: R,
        activeGuard: UBoolExpr = trueExpr,
        reduce: (List<ExprWithTypeConstraint<R>>) -> UExpr<R>,
    ): UExpr<R>? {
        check(lhs.isFakeObject() || rhs.isFakeObject())

        val conjuncts = mutableListOf<ExprWithTypeConstraint<R>>()

        when {
            lhs.isFakeObject() && rhs.isFakeObject() -> {
                val lhsType = lhs.getFakeType(scope)
                val rhsType = rhs.getFakeType(scope)

                val lhsBool = lhs.extractBool(scope)
                val rhsBool = rhs.extractBool(scope)

                val lhsFp = lhs.extractFp(scope)
                val rhsFp = rhs.extractFp(scope)

                val lhsRef = lhs.extractRef(scope)
                val rhsRef = rhs.extractRef(scope)

                // fake(bool) + fake(bool)
                val boolBoolExpr = onBool(lhsBool, rhsBool, scope)?.asExpr(resultSort) ?: return null
                conjuncts += ExprWithTypeConstraint(
                    constraint = mkAnd(lhsType.boolTypeExpr, rhsType.boolTypeExpr),
                    expr = boolBoolExpr
                )

                // fake(bool) + fake(fp)
                val boolFpExpr = internalResolve(lhsBool, rhsFp, scope)?.asExpr(resultSort) ?: return null
                conjuncts += ExprWithTypeConstraint(
                    constraint = mkAnd(lhsType.boolTypeExpr, rhsType.fpTypeExpr),
                    expr = boolFpExpr
                )

                // fake(bool) + fake(ref)
                val boolRefGuard = mkAnd(activeGuard, lhsType.boolTypeExpr, rhsType.refTypeExpr)
                val boolRefExpr = internalResolveWithGuard(lhsBool, rhsRef, scope, boolRefGuard)?.asExpr(resultSort)
                    ?: return null
                conjuncts += ExprWithTypeConstraint(
                    constraint = mkAnd(lhsType.boolTypeExpr, rhsType.refTypeExpr),
                    expr = boolRefExpr
                )

                // fake(fp) + fake(bool)
                val fpBoolExpr = internalResolve(lhsFp, rhsBool, scope)?.asExpr(resultSort) ?: return null
                conjuncts += ExprWithTypeConstraint(
                    constraint = mkAnd(lhsType.fpTypeExpr, rhsType.boolTypeExpr),
                    expr = fpBoolExpr
                )

                // fake(fp) + fake(fp)
                val fpFpExpr = onFp(lhsFp, rhsFp, scope)?.asExpr(resultSort) ?: return null
                conjuncts += ExprWithTypeConstraint(
                    constraint = mkAnd(lhsType.fpTypeExpr, rhsType.fpTypeExpr),
                    expr = fpFpExpr
                )

                // fake(fp) + fake(ref)
                val fpRefGuard = mkAnd(activeGuard, lhsType.fpTypeExpr, rhsType.refTypeExpr)
                val fpRefExpr = internalResolveWithGuard(lhsFp, rhsRef, scope, fpRefGuard)?.asExpr(resultSort)
                    ?: return null
                conjuncts += ExprWithTypeConstraint(
                    constraint = mkAnd(lhsType.fpTypeExpr, rhsType.refTypeExpr),
                    expr = fpRefExpr
                )

                // fake(ref) + fake(bool)
                val refBoolGuard = mkAnd(activeGuard, lhsType.refTypeExpr, rhsType.boolTypeExpr)
                val refBoolExpr = internalResolveWithGuard(lhsRef, rhsBool, scope, refBoolGuard)?.asExpr(resultSort)
                    ?: return null
                conjuncts += ExprWithTypeConstraint(
                    constraint = mkAnd(lhsType.refTypeExpr, rhsType.boolTypeExpr),
                    expr = refBoolExpr
                )

                // fake(ref) + fake(fp)
                val refFpGuard = mkAnd(activeGuard, lhsType.refTypeExpr, rhsType.fpTypeExpr)
                val refFpExpr = internalResolveWithGuard(lhsRef, rhsFp, scope, refFpGuard)?.asExpr(resultSort)
                    ?: return null
                conjuncts += ExprWithTypeConstraint(
                    constraint = mkAnd(lhsType.refTypeExpr, rhsType.fpTypeExpr),
                    expr = refFpExpr
                )

                // fake(ref) + fake(ref)
                val refRefGuard = mkAnd(activeGuard, lhsType.refTypeExpr, rhsType.refTypeExpr)
                val refRefExpr = onRefWithGuard(lhsRef, rhsRef, scope, refRefGuard)?.asExpr(resultSort) ?: return null
                conjuncts += ExprWithTypeConstraint(
                    constraint = refRefGuard,
                    expr = refRefExpr
                )
            }

            lhs.isFakeObject() -> {
                val lhsType = lhs.getFakeType(scope)
                val lhsBool = lhs.extractBool(scope)
                val lhsFp = lhs.extractFp(scope)
                val lhsRef = lhs.extractRef(scope)

                when (rhs.sort) {
                    is UBoolSort -> {
                        // fake(bool) + bool
                        val rhsBool = rhs.asExpr<UBoolSort>(boolSort)
                        val boolBoolExpr = onBool(lhsBool, rhsBool, scope)?.asExpr(resultSort) ?: return null
                        conjuncts += ExprWithTypeConstraint(
                            constraint = lhsType.boolTypeExpr,
                            expr = boolBoolExpr
                        )

                        // fake(fp) + bool
                        val fpBoolExpr = internalResolve(lhsFp, rhsBool, scope)?.asExpr(resultSort) ?: return null
                        conjuncts += ExprWithTypeConstraint(
                            constraint = lhsType.fpTypeExpr,
                            expr = fpBoolExpr
                        )

                        // fake(ref) + bool
                        val refBoolGuard = mkAnd(activeGuard, lhsType.refTypeExpr)
                        val refBoolExpr = internalResolveWithGuard(lhsRef, rhsBool, scope, refBoolGuard)
                            ?.asExpr(resultSort)
                            ?: return null
                        conjuncts += ExprWithTypeConstraint(
                            constraint = lhsType.refTypeExpr,
                            expr = refBoolExpr
                        )
                    }

                    is KFp64Sort -> {
                        // fake(bool) + fp
                        val rhsFpExpr = rhs.asExpr(fp64Sort)
                        val boolFpExpr = internalResolve(lhsBool, rhsFpExpr, scope)?.asExpr(resultSort) ?: return null
                        conjuncts += ExprWithTypeConstraint(
                            constraint = lhsType.boolTypeExpr,
                            expr = boolFpExpr
                        )

                        // fake(fp) + fp
                        val fpFpExpr = onFp(lhsFp, rhsFpExpr, scope)?.asExpr(resultSort) ?: return null
                        conjuncts += ExprWithTypeConstraint(
                            constraint = lhsType.fpTypeExpr,
                            expr = fpFpExpr
                        )

                        // fake(ref) + fp
                        val refFpGuard = mkAnd(activeGuard, lhsType.refTypeExpr)
                        val refFpExpr = internalResolveWithGuard(lhsRef, rhsFpExpr, scope, refFpGuard)
                            ?.asExpr(resultSort)
                            ?: return null
                        conjuncts += ExprWithTypeConstraint(
                            constraint = lhsType.refTypeExpr,
                            expr = refFpExpr
                        )
                    }

                    is UAddressSort -> {
                        // fake(bool) + ref
                        val rhsRef = rhs.asExpr(addressSort)
                        val boolRefGuard = mkAnd(activeGuard, lhsType.boolTypeExpr)
                        val boolRefExpr = internalResolveWithGuard(lhsBool, rhsRef, scope, boolRefGuard)
                            ?.asExpr(resultSort)
                            ?: return null
                        conjuncts += ExprWithTypeConstraint(
                            constraint = lhsType.boolTypeExpr,
                            expr = boolRefExpr
                        )

                        // fake(fp) + ref
                        val fpRefGuard = mkAnd(activeGuard, lhsType.fpTypeExpr)
                        val fpRefExpr = internalResolveWithGuard(lhsFp, rhsRef, scope, fpRefGuard)
                            ?.asExpr(resultSort)
                            ?: return null
                        conjuncts += ExprWithTypeConstraint(
                            constraint = lhsType.fpTypeExpr,
                            expr = fpRefExpr
                        )

                        // fake(ref) + ref
                        val refRefExpr = onRefWithGuard(
                            lhsRef,
                            rhsRef,
                            scope,
                            mkAnd(activeGuard, lhsType.refTypeExpr),
                        )?.asExpr(resultSort) ?: return null
                        conjuncts += ExprWithTypeConstraint(
                            constraint = lhsType.refTypeExpr,
                            expr = refRefExpr
                        )
                    }

                    else -> {
                        error("Unsupported sort ${rhs.sort}")
                    }
                }
            }

            rhs.isFakeObject() -> {
                val rhsType = rhs.getFakeType(scope)
                val rhsBool = rhs.extractBool(scope)
                val rhsFp = rhs.extractFp(scope)
                val rhsRef = rhs.extractRef(scope)

                when (lhs.sort) {
                    is UBoolSort -> {
                        // bool + fake(bool)
                        val lhsBool = lhs.asExpr<UBoolSort>(boolSort)
                        val boolBoolExpr = onBool(lhsBool, rhsBool, scope)?.asExpr(resultSort) ?: return null
                        conjuncts += ExprWithTypeConstraint(
                            constraint = rhsType.boolTypeExpr,
                            expr = boolBoolExpr
                        )

                        // bool + fake(fp)
                        val boolFpExpr = internalResolve(lhsBool, rhsFp, scope)?.asExpr(resultSort) ?: return null
                        conjuncts += ExprWithTypeConstraint(
                            constraint = rhsType.fpTypeExpr,
                            expr = boolFpExpr
                        )

                        // bool + fake(ref)
                        val boolRefGuard = mkAnd(activeGuard, rhsType.refTypeExpr)
                        val boolRefExpr = internalResolveWithGuard(lhsBool, rhsRef, scope, boolRefGuard)
                            ?.asExpr(resultSort)
                            ?: return null
                        conjuncts += ExprWithTypeConstraint(
                            constraint = rhsType.refTypeExpr,
                            expr = boolRefExpr
                        )
                    }

                    is KFp64Sort -> {
                        // fp + fake(bool)
                        val lhsFp = lhs.asExpr(fp64Sort)
                        val fpBoolExpr = internalResolve(lhsFp, rhsBool, scope)?.asExpr(resultSort) ?: return null
                        conjuncts += ExprWithTypeConstraint(
                            constraint = rhsType.boolTypeExpr,
                            expr = fpBoolExpr
                        )

                        // fp + fake(fp)
                        val fpFpExpr = onFp(lhsFp, rhsFp, scope)?.asExpr(resultSort) ?: return null
                        conjuncts += ExprWithTypeConstraint(
                            constraint = rhsType.fpTypeExpr,
                            expr = fpFpExpr
                        )

                        // fp + fake(ref)
                        val fpRefGuard = mkAnd(activeGuard, rhsType.refTypeExpr)
                        val fpRefExpr = internalResolveWithGuard(lhsFp, rhsRef, scope, fpRefGuard)
                            ?.asExpr(resultSort)
                            ?: return null
                        conjuncts += ExprWithTypeConstraint(
                            constraint = rhsType.refTypeExpr,
                            expr = fpRefExpr
                        )
                    }

                    is UAddressSort -> {
                        // ref + fake(bool)
                        val lhsRef = lhs.asExpr(addressSort)
                        val refBoolGuard = mkAnd(activeGuard, rhsType.boolTypeExpr)
                        val refBoolExpr = internalResolveWithGuard(lhsRef, rhsBool, scope, refBoolGuard)
                            ?.asExpr(resultSort)
                            ?: return null
                        conjuncts += ExprWithTypeConstraint(
                            constraint = rhsType.boolTypeExpr,
                            expr = refBoolExpr
                        )

                        // ref + fake(fp)
                        val refFpGuard = mkAnd(activeGuard, rhsType.fpTypeExpr)
                        val refFpExpr = internalResolveWithGuard(lhsRef, rhsFp, scope, refFpGuard)
                            ?.asExpr(resultSort)
                            ?: return null
                        conjuncts += ExprWithTypeConstraint(
                            constraint = rhsType.fpTypeExpr,
                            expr = refFpExpr
                        )

                        // ref + fake(ref)
                        val refRefExpr = onRefWithGuard(
                            lhsRef,
                            rhsRef,
                            scope,
                            mkAnd(activeGuard, rhsType.refTypeExpr),
                        )?.asExpr(resultSort) ?: return null
                        conjuncts += ExprWithTypeConstraint(
                            constraint = rhsType.refTypeExpr,
                            expr = refRefExpr
                        )
                    }

                    else -> {
                        error("Unsupported sort ${lhs.sort}")
                    }
                }
            }
        }

        return reduce(conjuncts)
    }

    data object Eq : TsBinaryOperator {

        private fun TsContext.ensureReferencePairCoercionSupported(
            lhs: UHeapRef,
            rhs: UHeapRef,
            scope: TsStepScope,
            activeGuard: UBoolExpr,
        ): Unit? {
            if (lhs is UIteExpr<*>) {
                val trueGuard = mkAnd(activeGuard, lhs.condition)
                val falseGuard = mkAnd(activeGuard, mkNot(lhs.condition))
                ensureReferencePairCoercionSupported(lhs.trueBranch.asExpr(addressSort), rhs, scope, trueGuard)
                    ?: return null
                return ensureReferencePairCoercionSupported(lhs.falseBranch.asExpr(addressSort), rhs, scope, falseGuard)
            }

            if (rhs is UIteExpr<*>) {
                return ensureReferencePairCoercionSupported(rhs, lhs, scope, activeGuard)
            }

            val sameReference = mkHeapRefEq(lhs, rhs)
            val lhsNullish = mkIsNullOrUndefined(lhs)
            val rhsNullish = mkIsNullOrUndefined(rhs)
            val (lhsString, rhsString) = scope.calcOnState {
                memory.types.evalTypeEquals(lhs, EtsStringType) to memory.types.evalTypeEquals(rhs, EtsStringType)
            }
            val samePrimitiveStringKind = mkEq(lhsString, rhsString)
            val supported = mkOr(
                mkNot(activeGuard),
                sameReference,
                lhsNullish,
                rhsNullish,
                samePrimitiveStringKind,
            )
            scope.fork(supported, blockOnFalseState = {
                terminateAsUnsupported(
                    reason = "Loose equality needs a modeled ToPrimitive conversion for object/string pairs",
                )
            }) ?: return null

            return Unit
        }

        private fun TsContext.primitiveReferenceEquals(
            primitive: UExpr<KFp64Sort>,
            reference: UHeapRef,
            scope: TsStepScope,
            activeGuard: UBoolExpr,
        ): UBoolExpr? {
            val isNullish = mkIsNullOrUndefined(reference)
            val isString = scope.calcOnState { memory.types.evalTypeEquals(reference, EtsStringType) }
            val supportedType = mkOr(mkNot(activeGuard), isNullish, isString)
            scope.fork(supportedType, blockOnFalseState = {
                terminateAsUnsupported(reason = "Loose equality needs a modeled ToPrimitive conversion for objects")
            }) ?: return null

            val stringGuard = mkAnd(activeGuard, isString, mkNot(isNullish))
            val converted = mkNumericExprWithGuard(expr = reference, scope = scope, activeGuard = stringGuard)
            val equalValue = mkFpEqualExpr(primitive, converted)

            return mkAnd(isString, mkNot(isNullish), equalValue)
        }

        override fun TsContext.onBool(
            lhs: UBoolExpr,
            rhs: UBoolExpr,
            scope: TsStepScope,
        ): UBoolExpr {
            return mkEq(lhs, rhs)
        }

        override fun TsContext.onFp(
            lhs: UExpr<KFp64Sort>,
            rhs: UExpr<KFp64Sort>,
            scope: TsStepScope,
        ): UBoolExpr {
            return mkFpEqualExpr(lhs, rhs)
        }

        override fun TsContext.onRef(
            lhs: UHeapRef,
            rhs: UHeapRef,
            scope: TsStepScope,
        ): UBoolExpr? = onRefWithGuard(lhs, rhs, scope, trueExpr)

        override fun TsContext.onRefWithGuard(
            lhs: UHeapRef,
            rhs: UHeapRef,
            scope: TsStepScope,
            activeGuard: UBoolExpr,
        ): UBoolExpr? {
            // Note: in JavaScript, `null == undefined`
            val lhsIsNull = mkEq(lhs, mkTsNullValue())
            val rhsIsNull = mkEq(rhs, mkTsNullValue())
            val lhsIsUndefined = mkEq(lhs, mkUndefinedValue())
            val rhsIsUndefined = mkEq(rhs, mkUndefinedValue())
            ensureReferencePairCoercionSupported(lhs, rhs, scope, activeGuard) ?: return null

            val referenceEquality = referenceOrStringValueEquals(lhs, rhs, scope, activeGuard) ?: return null
            return mkOr(
                mkAnd(lhsIsUndefined, rhsIsNull),
                mkAnd(lhsIsNull, rhsIsUndefined),
                referenceEquality,
            )
        }

        override fun TsContext.resolveFakeObject(
            lhs: UExpr<*>,
            rhs: UExpr<*>,
            scope: TsStepScope,
        ): UBoolExpr? = resolveFakeObjectWithGuard(lhs, rhs, scope, trueExpr)

        override fun TsContext.resolveFakeObjectWithGuard(
            lhs: UExpr<*>,
            rhs: UExpr<*>,
            scope: TsStepScope,
            activeGuard: UBoolExpr,
        ): UBoolExpr? {
            return commonResolveFakeObject(
                lhs,
                rhs,
                scope,
                boolSort,
                activeGuard,
            ) { conjuncts -> mkAnd(conjuncts.map { (condition, value) -> mkImplies(condition, value) }) }
        }

        override fun TsContext.internalResolve(
            lhs: UExpr<*>,
            rhs: UExpr<*>,
            scope: TsStepScope,
        ): UBoolExpr? = internalResolveWithGuard(lhs, rhs, scope, trueExpr)

        override fun TsContext.internalResolveWithGuard(
            lhs: UExpr<*>,
            rhs: UExpr<*>,
            scope: TsStepScope,
            activeGuard: UBoolExpr,
        ): UBoolExpr? {
            check(!lhs.isFakeObject() && !rhs.isFakeObject())

            // bool == bool
            if (lhs.sort == boolSort && rhs.sort == boolSort) {
                val lhs = lhs.asExpr(boolSort)
                val rhs = rhs.asExpr(boolSort)
                return onBool(lhs, rhs, scope)
            }

            // fp == fp
            if (lhs.sort == fp64Sort && rhs.sort == fp64Sort) {
                val lhs = lhs.asExpr(fp64Sort)
                val rhs = rhs.asExpr(fp64Sort)
                return onFp(lhs, rhs, scope)
            }

            // bool == fp
            if (lhs.sort == boolSort && rhs.sort == fp64Sort) {
                val lhs = lhs.asExpr(boolSort)
                val rhs = rhs.asExpr(fp64Sort)
                return onFp(boolToFp(lhs), rhs, scope)
            }

            // fp == bool
            if (lhs.sort == fp64Sort && rhs.sort == boolSort) {
                val lhs = lhs.asExpr(fp64Sort)
                val rhs = rhs.asExpr(boolSort)
                return onFp(lhs, boolToFp(rhs), scope)
            }

            // ref == ref
            if (lhs.sort == addressSort && rhs.sort == addressSort) {
                val lhs = lhs.asExpr(addressSort)
                val rhs = rhs.asExpr(addressSort)
                return onRef(lhs, rhs, scope)
            }

            // bool == ref
            if (lhs.sort == boolSort && rhs.sort == addressSort) {
                val primitive = boolToFp(lhs.asExpr(boolSort))
                return primitiveReferenceEquals(primitive, rhs.asExpr(addressSort), scope, activeGuard)
            }

            // ref == bool
            if (lhs.sort == addressSort && rhs.sort == boolSort) {
                val primitive = boolToFp(rhs.asExpr(boolSort))
                return primitiveReferenceEquals(primitive, lhs.asExpr(addressSort), scope, activeGuard)
            }

            // fp == ref
            if (lhs.sort == fp64Sort && rhs.sort == addressSort) {
                return primitiveReferenceEquals(lhs.asExpr(fp64Sort), rhs.asExpr(addressSort), scope, activeGuard)
            }

            // ref == fp
            if (lhs.sort == addressSort && rhs.sort == fp64Sort) {
                return primitiveReferenceEquals(rhs.asExpr(fp64Sort), lhs.asExpr(addressSort), scope, activeGuard)
            }

            // TODO: support bigint
            // TODO: support general string and object coercion beyond the bounded string conversion above

            TODO("Support equality for sorts: ${lhs.sort} == ${rhs.sort}")
        }
    }

    data object Neq : TsBinaryOperator {
        override fun TsContext.onBool(
            lhs: UBoolExpr,
            rhs: UBoolExpr,
            scope: TsStepScope,
        ): UExpr<*> {
            return with(Eq) {
                onBool(lhs, rhs, scope).not()
            }
        }

        override fun TsContext.onFp(
            lhs: UExpr<KFp64Sort>,
            rhs: UExpr<KFp64Sort>,
            scope: TsStepScope,
        ): UExpr<*> {
            return with(Eq) {
                onFp(lhs, rhs, scope).not()
            }
        }

        override fun TsContext.onRef(
            lhs: UHeapRef,
            rhs: UHeapRef,
            scope: TsStepScope,
        ): UExpr<*>? {
            return with(Eq) {
                onRef(lhs, rhs, scope)?.not()
            }
        }

        override fun TsContext.onRefWithGuard(
            lhs: UHeapRef,
            rhs: UHeapRef,
            scope: TsStepScope,
            activeGuard: UBoolExpr,
        ): UExpr<*>? = with(Eq) {
            onRefWithGuard(lhs, rhs, scope, activeGuard)?.not()
        }

        override fun TsContext.resolveFakeObject(
            lhs: UExpr<*>,
            rhs: UExpr<*>,
            scope: TsStepScope,
        ): UExpr<*>? {
            return with(Eq) {
                resolveFakeObject(lhs, rhs, scope)?.not()
            }
        }

        override fun TsContext.resolveFakeObjectWithGuard(
            lhs: UExpr<*>,
            rhs: UExpr<*>,
            scope: TsStepScope,
            activeGuard: UBoolExpr,
        ): UExpr<*>? = with(Eq) {
            resolveFakeObjectWithGuard(lhs, rhs, scope, activeGuard)?.not()
        }

        override fun TsContext.internalResolve(
            lhs: UExpr<*>,
            rhs: UExpr<*>,
            scope: TsStepScope,
        ): UExpr<*>? = internalResolveWithGuard(lhs, rhs, scope, trueExpr)

        override fun TsContext.internalResolveWithGuard(
            lhs: UExpr<*>,
            rhs: UExpr<*>,
            scope: TsStepScope,
            activeGuard: UBoolExpr,
        ): UExpr<*>? {
            return with(Eq) {
                internalResolveWithGuard(lhs, rhs, scope, activeGuard)?.not()
            }
        }
    }

    data object StrictEq : TsBinaryOperator {
        override fun TsContext.onBool(
            lhs: UBoolExpr,
            rhs: UBoolExpr,
            scope: TsStepScope,
        ): UBoolExpr {
            return mkEq(lhs, rhs)
        }

        override fun TsContext.onFp(
            lhs: UExpr<KFp64Sort>,
            rhs: UExpr<KFp64Sort>,
            scope: TsStepScope,
        ): UBoolExpr {
            return mkFpEqualExpr(lhs, rhs)
        }

        override fun TsContext.onRef(
            lhs: UHeapRef,
            rhs: UHeapRef,
            scope: TsStepScope,
        ): UBoolExpr? = onRefWithGuard(lhs, rhs, scope, trueExpr)

        override fun TsContext.onRefWithGuard(
            lhs: UHeapRef,
            rhs: UHeapRef,
            scope: TsStepScope,
            activeGuard: UBoolExpr,
        ): UBoolExpr? = referenceOrStringValueEquals(lhs, rhs, scope, activeGuard)

        override fun TsContext.resolveFakeObject(
            lhs: UExpr<*>,
            rhs: UExpr<*>,
            scope: TsStepScope,
        ): UBoolExpr? = resolveFakeObjectWithGuard(lhs, rhs, scope, trueExpr)

        override fun TsContext.resolveFakeObjectWithGuard(
            lhs: UExpr<*>,
            rhs: UExpr<*>,
            scope: TsStepScope,
            activeGuard: UBoolExpr,
        ): UBoolExpr? {
            check(lhs.isFakeObject() || rhs.isFakeObject())

            if (lhs.isFakeObject() && rhs.isFakeObject()) {
                val leftType = lhs.getFakeType(scope)
                val rightType = rhs.getFakeType(scope)
                val boolGuard = mkAnd(leftType.boolTypeExpr, rightType.boolTypeExpr)
                val numberGuard = mkAnd(leftType.fpTypeExpr, rightType.fpTypeExpr)
                val refGuard = mkAnd(leftType.refTypeExpr, rightType.refTypeExpr)
                val referenceActive = mkAnd(activeGuard, refGuard)

                val boolEqual = onBool(lhs.extractBool(scope), rhs.extractBool(scope), scope)
                val numberEqual = onFp(lhs.extractFp(scope), rhs.extractFp(scope), scope)
                val refEqual = onRefWithGuard(lhs.extractRef(scope), rhs.extractRef(scope), scope, referenceActive)
                    ?: return null
                return mkOr(mkAnd(boolGuard, boolEqual), mkAnd(numberGuard, numberEqual), mkAnd(refGuard, refEqual))
            }

            val fake = if (lhs.isFakeObject()) lhs else rhs
            val ordinary = if (lhs.isFakeObject()) rhs else lhs
            check(fake.isFakeObject())
            val type = fake.getFakeType(scope)
            return when (ordinary.sort) {
                boolSort -> {
                    val equal = onBool(fake.extractBool(scope), ordinary.asExpr(boolSort), scope)
                    mkAnd(type.boolTypeExpr, equal)
                }
                fp64Sort -> {
                    val equal = onFp(fake.extractFp(scope), ordinary.asExpr(fp64Sort), scope)
                    mkAnd(type.fpTypeExpr, equal)
                }
                addressSort -> {
                    val referenceActive = mkAnd(activeGuard, type.refTypeExpr)
                    val fakeRef = fake.extractRef(scope)
                    val ordinaryRef = ordinary.asExpr(addressSort)
                    val equal = onRefWithGuard(fakeRef, ordinaryRef, scope, referenceActive) ?: return null
                    mkAnd(type.refTypeExpr, equal)
                }
                else -> error("Unsupported strict equality sort: ${ordinary.sort}")
            }
        }

        override fun TsContext.internalResolve(
            lhs: UExpr<*>,
            rhs: UExpr<*>,
            scope: TsStepScope,
        ): UBoolExpr? {
            // Strict equality checks that both sides are of the same type,
            // therefore they have to be processed in the other methods.
            // Otherwise, they would have the same sorts.
            return mkFalse()
        }
    }

    data object StrictNeq : TsBinaryOperator {
        override fun TsContext.onBool(
            lhs: UBoolExpr,
            rhs: UBoolExpr,
            scope: TsStepScope,
        ): UBoolExpr {
            return with(StrictEq) {
                onBool(lhs, rhs, scope).not()
            }
        }

        override fun TsContext.onFp(
            lhs: UExpr<KFp64Sort>,
            rhs: UExpr<KFp64Sort>,
            scope: TsStepScope,
        ): UBoolExpr {
            return with(StrictEq) {
                onFp(lhs, rhs, scope).not()
            }
        }

        override fun TsContext.onRef(
            lhs: UHeapRef,
            rhs: UHeapRef,
            scope: TsStepScope,
        ): UBoolExpr? {
            return with(StrictEq) {
                onRef(lhs, rhs, scope)?.not()
            }
        }

        override fun TsContext.onRefWithGuard(
            lhs: UHeapRef,
            rhs: UHeapRef,
            scope: TsStepScope,
            activeGuard: UBoolExpr,
        ): UBoolExpr? = with(StrictEq) {
            onRefWithGuard(lhs, rhs, scope, activeGuard)?.not()
        }

        override fun TsContext.resolveFakeObject(
            lhs: UExpr<*>,
            rhs: UExpr<*>,
            scope: TsStepScope,
        ): UBoolExpr? {
            return with(StrictEq) {
                resolveFakeObject(lhs, rhs, scope)?.not()
            }
        }

        override fun TsContext.resolveFakeObjectWithGuard(
            lhs: UExpr<*>,
            rhs: UExpr<*>,
            scope: TsStepScope,
            activeGuard: UBoolExpr,
        ): UBoolExpr? = with(StrictEq) {
            resolveFakeObjectWithGuard(lhs, rhs, scope, activeGuard)?.not()
        }

        override fun TsContext.internalResolve(
            lhs: UExpr<*>,
            rhs: UExpr<*>,
            scope: TsStepScope,
        ): UBoolExpr? {
            return with(StrictEq) {
                internalResolve(lhs, rhs, scope)?.not()
            }
        }
    }

    data object Add : TsBinaryOperator {
        override fun TsContext.resolve(
            lhs: UExpr<*>,
            rhs: UExpr<*>,
            scope: TsStepScope,
            activeGuard: UBoolExpr,
        ): UExpr<KFp64Sort> {
            val lhsIsString = primitiveStringKind(lhs, scope)
            val rhsIsString = primitiveStringKind(rhs, scope)
            val hasStringOperand = mkOr(lhsIsString, rhsIsString)
            val numericAlternative = mkOr(mkNot(activeGuard), mkNot(hasStringOperand))
            if (!numericAlternative.isTrue) {
                val unsupportedReason = "Dynamic string addition needs a modeled mixed-kind result"
                val currentNumericAlternative = scope.fork(numericAlternative, blockOnFalseState = {
                    terminateAsUnsupported(reason = unsupportedReason)
                })
                if (currentNumericAlternative == null) {
                    throw UnsupportedOperationException(unsupportedReason)
                }
            }

            val left = mkNumericExprWithGuard(expr = lhs, scope = scope, activeGuard = activeGuard)
            val right = mkNumericExprWithGuard(expr = rhs, scope = scope, activeGuard = activeGuard)

            return onFp(left, right, scope)
        }

        override fun TsContext.onRefWithGuard(
            lhs: UHeapRef,
            rhs: UHeapRef,
            scope: TsStepScope,
            activeGuard: UBoolExpr,
        ): UExpr<KFp64Sort> = resolve(lhs, rhs, scope, activeGuard)

        override fun TsContext.resolveFakeObjectWithGuard(
            lhs: UExpr<*>,
            rhs: UExpr<*>,
            scope: TsStepScope,
            activeGuard: UBoolExpr,
        ): UExpr<KFp64Sort> = resolve(lhs, rhs, scope, activeGuard)

        override fun TsContext.onBool(
            lhs: UBoolExpr,
            rhs: UBoolExpr,
            scope: TsStepScope,
        ): UExpr<KFp64Sort> {
            return mkFpAddExpr(
                fpRoundingModeSortDefaultValue(),
                boolToFp(lhs),
                boolToFp(rhs)
            )
        }

        override fun TsContext.onFp(
            lhs: UExpr<KFp64Sort>,
            rhs: UExpr<KFp64Sort>,
            scope: TsStepScope,
        ): UExpr<KFp64Sort> {
            return mkFpAddExpr(fpRoundingModeSortDefaultValue(), lhs, rhs)
        }

        override fun TsContext.onRef(
            lhs: UHeapRef,
            rhs: UHeapRef,
            scope: TsStepScope,
        ): UExpr<KFp64Sort> {
            return mkFpAddExpr(
                fpRoundingModeSortDefaultValue(),
                mkNumericExpr(lhs, scope),
                mkNumericExpr(rhs, scope)
            )
        }

        override fun TsContext.resolveFakeObject(
            lhs: UExpr<*>,
            rhs: UExpr<*>,
            scope: TsStepScope,
        ): UExpr<KFp64Sort> {
            return resolve(lhs, rhs, scope, activeGuard = trueExpr)
        }

        override fun TsContext.internalResolve(
            lhs: UExpr<*>,
            rhs: UExpr<*>,
            scope: TsStepScope,
        ): UExpr<KFp64Sort> {
            check(!lhs.isFakeObject() && !rhs.isFakeObject())

            // TODO support string concatenation
            // TODO support bigint

            return when {
                lhs.sort is UBoolSort && rhs.sort is KFp64Sort -> {
                    mkFpAddExpr(fpRoundingModeSortDefaultValue(), boolToFp(lhs.cast()), rhs.cast())
                }

                lhs.sort is UBoolSort && rhs.sort is UAddressSort -> {
                    mkFpAddExpr(fpRoundingModeSortDefaultValue(), boolToFp(lhs.cast()), mkNumericExpr(rhs, scope))
                }

                lhs.sort is KFp64Sort && rhs.sort is UBoolSort -> {
                    mkFpAddExpr(fpRoundingModeSortDefaultValue(), lhs.cast(), boolToFp(rhs.cast()))
                }

                lhs.sort is KFp64Sort && rhs.sort is UAddressSort -> {
                    mkFpAddExpr(fpRoundingModeSortDefaultValue(), lhs.cast(), mkNumericExpr(rhs, scope))
                }

                lhs.sort is UAddressSort && rhs.sort is KFp64Sort -> {
                    mkFpAddExpr(fpRoundingModeSortDefaultValue(), mkNumericExpr(lhs, scope), rhs.cast())
                }

                lhs.sort is UAddressSort && rhs.sort is UBoolSort -> {
                    mkFpAddExpr(fpRoundingModeSortDefaultValue(), mkNumericExpr(lhs, scope), boolToFp(rhs.cast()))
                }

                else -> TODO("Unsupported combination ${lhs.sort} and ${rhs.sort}")
            }
        }
    }

    data object Sub : TsArithmeticOperator {
        override fun TsContext.apply(
            lhs: UExpr<KFp64Sort>,
            rhs: UExpr<KFp64Sort>,
        ): UExpr<KFp64Sort> {
            return mkFpSubExpr(fpRoundingModeSortDefaultValue(), lhs, rhs)
        }
    }

    data object Mul : TsArithmeticOperator {
        override fun TsContext.apply(
            lhs: UExpr<KFp64Sort>,
            rhs: UExpr<KFp64Sort>,
        ): UExpr<KFp64Sort> {
            return mkFpMulExpr(fpRoundingModeSortDefaultValue(), lhs, rhs)
        }
    }

    data object Div : TsArithmeticOperator {
        override fun TsContext.apply(
            lhs: UExpr<KFp64Sort>,
            rhs: UExpr<KFp64Sort>,
        ): UExpr<KFp64Sort> {
            return mkFpDivExpr(fpRoundingModeSortDefaultValue(), lhs, rhs)
        }
    }

    data object Rem : TsArithmeticOperator {
        override fun TsContext.apply(
            lhs: UExpr<KFp64Sort>,
            rhs: UExpr<KFp64Sort>,
        ): UExpr<KFp64Sort> {
            val signedIntDividend = lhs as? KBvToFpExpr<*>
            val literalDivisor = (rhs as? KFp64Value)?.value
            val integerDivisor = literalDivisor?.toInt()
            val hasExactInt32Operands = signedIntDividend != null && signedIntDividend.signed &&
                signedIntDividend.value.sort == bv32Sort && integerDivisor != null && integerDivisor != 0 &&
                literalDivisor == integerDivisor.toDouble()
            if (hasExactInt32Operands) {
                // This conversion to Number is exact for every signed 32-bit integer.
                // Preserve JavaScript's negative zero for negative exact multiples.
                val dividend = requireNotNull(signedIntDividend).value.asExpr(bv32Sort)
                val divisor = mkBv(requireNotNull(integerDivisor))
                val remainder = mkBvSignedRemExpr(dividend, divisor)
                val zero = mkBv(0)
                val isNegativeZero = mkAnd(mkBvSignedLessExpr(dividend, zero), mkEq(remainder, zero))

                val negativeZero = mkFpZero(signBit = true, sort = fp64Sort)
                val floatingRemainder = mkBvToFpExpr(
                    sort = fp64Sort,
                    roundingMode = fpRoundingModeSortDefaultValue(),
                    value = remainder.asExpr(bv32Sort),
                    signed = true,
                )

                return mkIte(condition = isNegativeZero, trueBranch = negativeZero, falseBranch = floatingRemainder)
            }

            // IEEE remainder rounds the quotient to nearest; JavaScript truncates it toward zero.
            // Correct the nonzero IEEE result only when it has the opposite sign to the dividend.
            val remainder = mkFpRemExpr(lhs, rhs)
            val dividendIsNegative = mkFpIsNegativeExpr(lhs)
            val signsDiffer = mkNot(mkEq(dividendIsNegative, mkFpIsNegativeExpr(remainder)))
            val needsCorrection = mkAnd(mkNot(mkFpIsZeroExpr(remainder)), signsDiffer)
            val divisorMagnitude = mkFpAbsExpr(rhs)
            val correction = mkIte(dividendIsNegative, mkFpNegationExpr(divisorMagnitude), divisorMagnitude)
            val corrected = mkFpAddExpr(fpRoundingModeSortDefaultValue(), remainder, correction)

            return mkIte(needsCorrection, corrected, remainder)
        }
    }

    data object And : TsBinaryOperator {
        override fun TsContext.onBool(
            lhs: UBoolExpr,
            rhs: UBoolExpr,
            scope: TsStepScope,
        ): UExpr<*> {
            return mkAnd(lhs, rhs)
        }

        override fun TsContext.onFp(
            lhs: UExpr<KFp64Sort>,
            rhs: UExpr<KFp64Sort>,
            scope: TsStepScope,
        ): UExpr<*>? {
            return internalResolve(lhs, rhs, scope)
        }

        override fun TsContext.onRef(
            lhs: UHeapRef,
            rhs: UHeapRef,
            scope: TsStepScope,
        ): UExpr<*>? {
            return internalResolve(lhs, rhs, scope)
        }

        override fun TsContext.resolveFakeObject(
            lhs: UExpr<*>,
            rhs: UExpr<*>,
            scope: TsStepScope,
        ): UExpr<*>? {
            check(lhs.isFakeObject() || rhs.isFakeObject())

            scope.ensureTruthinessSupported(lhs) ?: return null
            val lhsTruthyExpr = mkTruthyExpr(lhs, scope)

            return scope.calcOnState {
                iteWriteIntoFakeObject(scope, lhsTruthyExpr, rhs, lhs)
            }
        }

        override fun TsContext.internalResolve(
            lhs: UExpr<*>,
            rhs: UExpr<*>,
            scope: TsStepScope,
        ): UExpr<*>? {
            check(!lhs.isFakeObject() && !rhs.isFakeObject())

            scope.ensureTruthinessSupported(lhs) ?: return null
            val lhsTruthyExpr = mkTruthyExpr(lhs, scope)

            return scope.calcOnState {
                iteWriteIntoFakeObject(scope, lhsTruthyExpr, rhs, lhs)
            }
        }
    }

    data object Or : TsBinaryOperator {
        override fun TsContext.onBool(
            lhs: UBoolExpr,
            rhs: UBoolExpr,
            scope: TsStepScope,
        ): UExpr<*> {
            return mkOr(lhs, rhs)
        }

        override fun TsContext.onFp(
            lhs: UExpr<KFp64Sort>,
            rhs: UExpr<KFp64Sort>,
            scope: TsStepScope,
        ): UExpr<*>? {
            return internalResolve(lhs, rhs, scope)
        }

        override fun TsContext.onRef(
            lhs: UHeapRef,
            rhs: UHeapRef,
            scope: TsStepScope,
        ): UExpr<*>? {
            return internalResolve(lhs, rhs, scope)
        }

        override fun TsContext.resolveFakeObject(
            lhs: UExpr<*>,
            rhs: UExpr<*>,
            scope: TsStepScope,
        ): UExpr<*>? {
            check(lhs.isFakeObject() || rhs.isFakeObject())

            scope.ensureTruthinessSupported(lhs) ?: return null
            val lhsTruthyExpr = mkTruthyExpr(lhs, scope)

            return iteWriteIntoFakeObject(scope, lhsTruthyExpr, lhs, rhs)
        }

        override fun TsContext.internalResolve(
            lhs: UExpr<*>,
            rhs: UExpr<*>,
            scope: TsStepScope,
        ): UExpr<*>? {
            check(!lhs.isFakeObject() && !rhs.isFakeObject())

            scope.ensureTruthinessSupported(lhs) ?: return null
            val lhsTruthyExpr = mkTruthyExpr(lhs, scope)

            return iteWriteIntoFakeObject(scope, lhsTruthyExpr, lhs, rhs)
        }
    }

    /** TypeScript relational operators for numeric values and primitive UTF-16 strings. */
    sealed interface Relational : TsBinaryOperator {
        enum class Comparison { LT, GT, LTE, GTE }

        val comparison: Comparison

        override fun TsContext.resolve(
            lhs: UExpr<*>,
            rhs: UExpr<*>,
            scope: TsStepScope,
            activeGuard: UBoolExpr,
        ): UBoolExpr {
            return relationalComparison(lhs, rhs, scope, activeGuard, comparison)
        }

        override fun TsContext.onRefWithGuard(
            lhs: UHeapRef,
            rhs: UHeapRef,
            scope: TsStepScope,
            activeGuard: UBoolExpr,
        ): UBoolExpr = resolve(lhs, rhs, scope, activeGuard)

        override fun TsContext.resolveFakeObjectWithGuard(
            lhs: UExpr<*>,
            rhs: UExpr<*>,
            scope: TsStepScope,
            activeGuard: UBoolExpr,
        ): UBoolExpr = resolve(lhs, rhs, scope, activeGuard)

        override fun TsContext.onBool(
            lhs: UBoolExpr,
            rhs: UBoolExpr,
            scope: TsStepScope,
        ): UBoolExpr {
            return onFp(boolToFp(lhs), boolToFp(rhs), scope)
        }

        override fun TsContext.onFp(
            lhs: UExpr<KFp64Sort>,
            rhs: UExpr<KFp64Sort>,
            scope: TsStepScope,
        ): UBoolExpr {
            return when (comparison) {
                Comparison.LT -> mkFpLessExpr(lhs, rhs)
                Comparison.GT -> mkFpGreaterExpr(lhs, rhs)
                Comparison.LTE -> mkFpLessOrEqualExpr(lhs, rhs)
                Comparison.GTE -> mkFpGreaterOrEqualExpr(lhs, rhs)
            }
        }

        override fun TsContext.onRef(
            lhs: UHeapRef,
            rhs: UHeapRef,
            scope: TsStepScope,
        ): UBoolExpr {
            return resolve(lhs, rhs, scope, activeGuard = trueExpr)
        }

        override fun TsContext.resolveFakeObject(
            lhs: UExpr<*>,
            rhs: UExpr<*>,
            scope: TsStepScope,
        ): UBoolExpr {
            return resolve(lhs, rhs, scope, activeGuard = trueExpr)
        }

        override fun TsContext.internalResolve(
            lhs: UExpr<*>,
            rhs: UExpr<*>,
            scope: TsStepScope,
        ): UBoolExpr {
            return resolve(lhs, rhs, scope, activeGuard = trueExpr)
        }
    }

    /** TypeScript less-than operator. */
    data object Lt : Relational {
        override val comparison = Relational.Comparison.LT
    }

    /** TypeScript greater-than operator. */
    data object Gt : Relational {
        override val comparison = Relational.Comparison.GT
    }

    /** TypeScript less-than-or-equal operator. */
    data object LtEq : Relational {
        override val comparison = Relational.Comparison.LTE
    }

    /** TypeScript greater-than-or-equal operator. */
    data object GtEq : Relational {
        override val comparison = Relational.Comparison.GTE
    }

    sealed interface TsArithmeticOperator : TsBinaryOperator {
        fun TsContext.apply(
            lhs: UExpr<KFp64Sort>,
            rhs: UExpr<KFp64Sort>,
        ): UExpr<KFp64Sort>

        override fun TsContext.resolve(
            lhs: UExpr<*>,
            rhs: UExpr<*>,
            scope: TsStepScope,
            activeGuard: UBoolExpr,
        ): UExpr<KFp64Sort> {
            val left = mkNumericExprWithGuard(expr = lhs, scope = scope, activeGuard = activeGuard)
            val right = mkNumericExprWithGuard(expr = rhs, scope = scope, activeGuard = activeGuard)

            return apply(left, right)
        }

        override fun TsContext.onRefWithGuard(
            lhs: UHeapRef,
            rhs: UHeapRef,
            scope: TsStepScope,
            activeGuard: UBoolExpr,
        ): UExpr<KFp64Sort> = resolve(lhs, rhs, scope, activeGuard)

        override fun TsContext.resolveFakeObjectWithGuard(
            lhs: UExpr<*>,
            rhs: UExpr<*>,
            scope: TsStepScope,
            activeGuard: UBoolExpr,
        ): UExpr<KFp64Sort> = resolve(lhs, rhs, scope, activeGuard)

        override fun TsContext.onBool(
            lhs: UBoolExpr,
            rhs: UBoolExpr,
            scope: TsStepScope,
        ): UExpr<KFp64Sort> {
            val left = mkNumericExpr(lhs, scope)
            val right = mkNumericExpr(rhs, scope)
            return apply(left, right)
        }

        override fun TsContext.onFp(
            lhs: UExpr<KFp64Sort>,
            rhs: UExpr<KFp64Sort>,
            scope: TsStepScope,
        ): UExpr<KFp64Sort> {
            return apply(lhs, rhs)
        }

        override fun TsContext.onRef(
            lhs: UHeapRef,
            rhs: UHeapRef,
            scope: TsStepScope,
        ): UExpr<KFp64Sort> {
            val left = mkNumericExpr(lhs, scope)
            val right = mkNumericExpr(rhs, scope)
            return apply(left, right)
        }

        override fun TsContext.resolveFakeObject(
            lhs: UExpr<*>,
            rhs: UExpr<*>,
            scope: TsStepScope,
        ): UExpr<KFp64Sort> {
            val left = mkNumericExpr(lhs, scope)
            val right = mkNumericExpr(rhs, scope)
            return apply(left, right)
        }

        override fun TsContext.internalResolve(
            lhs: UExpr<*>,
            rhs: UExpr<*>,
            scope: TsStepScope,
        ): UExpr<KFp64Sort> {
            val left = mkNumericExpr(lhs, scope)
            val right = mkNumericExpr(rhs, scope)
            return apply(left, right)
        }
    }
}
