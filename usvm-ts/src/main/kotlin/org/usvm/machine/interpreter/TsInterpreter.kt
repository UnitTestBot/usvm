package org.usvm.machine.interpreter

import io.ksmt.utils.asExpr
import mu.KotlinLogging
import org.jacodb.ets.model.EtsAnyType
import org.jacodb.ets.model.EtsArrayAccess
import org.jacodb.ets.model.EtsArrayType
import org.jacodb.ets.model.EtsAssignStmt
import org.jacodb.ets.model.EtsCallStmt
import org.jacodb.ets.model.EtsClass
import org.jacodb.ets.model.EtsClassType
import org.jacodb.ets.model.EtsClosureFieldRef
import org.jacodb.ets.model.EtsCopyDataPropertiesStmt
import org.jacodb.ets.model.EtsDefineAccessorStmt
import org.jacodb.ets.model.EtsDefineDataPropertyStmt
import org.jacodb.ets.model.EtsIfStmt
import org.jacodb.ets.model.EtsInstanceFieldRef
import org.jacodb.ets.model.EtsLValue
import org.jacodb.ets.model.EtsLocal
import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsNopStmt
import org.jacodb.ets.model.EtsPropertyRef
import org.jacodb.ets.model.EtsRawStmt
import org.jacodb.ets.model.EtsRefType
import org.jacodb.ets.model.EtsReturnStmt
import org.jacodb.ets.model.EtsStaticFieldRef
import org.jacodb.ets.model.EtsStmt
import org.jacodb.ets.model.EtsThrowStmt
import org.jacodb.ets.model.EtsType
import org.jacodb.ets.model.EtsUnknownType
import org.jacodb.ets.model.EtsWellKnownSymbol
import org.jacodb.ets.utils.CONSTRUCTOR_NAME
import org.jacodb.ets.utils.DEFAULT_ARK_CLASS_NAME
import org.jacodb.ets.utils.DEFAULT_ARK_METHOD_NAME
import org.jacodb.ets.utils.INSTANCE_INIT_METHOD_NAME
import org.jacodb.ets.utils.callExpr
import org.usvm.StepResult
import org.usvm.StepScope
import org.usvm.UExpr
import org.usvm.UHeapRef
import org.usvm.UInterpreter
import org.usvm.api.initializeArray
import org.usvm.api.targets.TsTarget
import org.usvm.api.typeStreamOf
import org.usvm.forkblacklists.UForkBlackList
import org.usvm.isAllocatedConcreteHeapRef
import org.usvm.machine.TsConcreteMethodCallStmt
import org.usvm.machine.TsContext
import org.usvm.machine.TsEntryPointGuardResultStmt
import org.usvm.machine.TsGraph
import org.usvm.machine.TsInterpreterObserver
import org.usvm.machine.TsOptions
import org.usvm.machine.TsRuntimeFeatureLimitationEvent
import org.usvm.machine.TsRuntimeFeatureLimitationReason
import org.usvm.machine.TsVirtualMethodCallStmt
import org.usvm.machine.call.TsUnknownCallDispatcher
import org.usvm.machine.call.TsUnknownCallFailureReason
import org.usvm.machine.call.dispatch
import org.usvm.machine.expr.TsExprApproximationResult
import org.usvm.machine.expr.TsExprResolver
import org.usvm.machine.expr.assignToInstanceField
import org.usvm.machine.expr.checkUndefinedOrNullPropertyRead
import org.usvm.machine.expr.ensureTruthinessSupported
import org.usvm.machine.expr.handleAssignToArrayIndex
import org.usvm.machine.expr.handleAssignToClosureField
import org.usvm.machine.expr.handleAssignToInstanceField
import org.usvm.machine.expr.handleAssignToLocal
import org.usvm.machine.expr.handleAssignToProperty
import org.usvm.machine.expr.handleAssignToStaticField
import org.usvm.machine.expr.handleDefineDataProperty
import org.usvm.machine.expr.mkTruthyExpr
import org.usvm.machine.expr.normalizeThrownValue
import org.usvm.machine.expr.readGlobal
import org.usvm.machine.expr.thrownValueType
import org.usvm.machine.expr.tryApproximateInstanceCall
import org.usvm.machine.expr.writeGlobal
import org.usvm.machine.onRuntimeFeatureLimitationSafely
import org.usvm.machine.state.TsMethodResult
import org.usvm.machine.state.TsState
import org.usvm.machine.state.lastStmt
import org.usvm.machine.state.localsCount
import org.usvm.machine.state.newStmt
import org.usvm.machine.state.prepareRefinedStringBackings
import org.usvm.machine.state.returnValue
import org.usvm.sizeSort
import org.usvm.types.TypesResult
import org.usvm.types.single
import org.usvm.types.singleOrNull
import org.usvm.util.executableOverloadImplementation
import org.usvm.util.hasConstructorAllocation
import org.usvm.util.isResolved
import org.usvm.util.mkFieldLValue
import org.usvm.util.resolveDeclaredInitialization
import org.usvm.util.resolveEtsMethods
import org.usvm.util.type

private val logger = KotlinLogging.logger {}
private typealias Reason = TsUnknownCallFailureReason

typealias TsStepScope = StepScope<TsState, EtsType, EtsStmt, TsContext>

@Suppress("UNUSED_PARAMETER")
class TsInterpreter(
    private val ctx: TsContext,
    private val graph: TsGraph,
    private val options: TsOptions,
    private val observer: TsInterpreterObserver? = null,
    private val unknownCallDispatcher: TsUnknownCallDispatcher,
    private val throwExceptionOnStepFailure: Boolean = false,
) : UInterpreter<TsState>() {

    private val forkBlackList: UForkBlackList<TsState, EtsStmt> = UForkBlackList.createDefault()
    internal var stepFailed: Boolean = false
        private set

    internal fun resetStepFailure() {
        stepFailed = false
    }

    override fun step(state: TsState): StepResult<TsState> {
        val stmt = state.lastStmt
        val scope = StepScope(state, forkBlackList)

        val result = state.methodResult
        val isEntryPointGuardResult = stmt is TsEntryPointGuardResultStmt
        if (result is TsMethodResult.TsException && !isEntryPointGuardResult) {
            val catcher = stmt.location.method.cfg
                .catchers(stmt)
                .singleOrNull()
            if (catcher != null) {
                scope.doWithState {
                    caughtException = result.value
                    methodResult = TsMethodResult.NoCall
                    newStmt(catcher)
                }
                return scope.stepResult()
            }

            val throwingMethod = state.callStack.lastMethod()
            val rejectedPromise = if (throwingMethod.isAsync) {
                ctx.createSettledPromise(
                    scope = scope,
                    value = result.value,
                    settlement = PromiseState.REJECTED,
                )
            } else {
                null
            }
            scope.doWithState {
                failStaticsInitialization(throwingMethod, result)
                leaveUnknownCallModelIfReturning()
                val returnSite = callStack.pop()
                if (callStack.isNotEmpty()) {
                    memory.stack.pop()
                    popLocalToSortStack()
                }

                if (rejectedPromise != null) {
                    methodResult = TsMethodResult.Success.RegularCall(rejectedPromise, throwingMethod)
                }

                if (returnSite != null) {
                    newStmt(returnSite)
                }
            }

            return scope.stepResult()
        }

        // TODO: rewrite the main loop (step) as follows:
        //  check methodResult
        //  if success, reset the call (NoCall), return the result
        //  if exception, see above
        //  if no call, visit

        try {
            scope.prepareRefinedStringBackings() ?: return scope.stepResult()

            observer?.onStatementEntered(stmt, scope)

            when (stmt) {
                is TsVirtualMethodCallStmt -> visitVirtualMethodCall(scope, stmt)
                is TsConcreteMethodCallStmt -> visitConcreteMethodCall(scope, stmt)
                is TsEntryPointGuardResultStmt -> ctx.visitEntryPointGuardResult(scope, stmt)
                is EtsIfStmt -> visitIfStmt(scope, stmt)
                is EtsReturnStmt -> visitReturnStmt(scope, stmt)
                is EtsAssignStmt -> visitAssignStmt(scope, stmt)
                is EtsDefineDataPropertyStmt -> visitDefineDataProperty(scope, stmt)
                is EtsDefineAccessorStmt, is EtsCopyDataPropertiesStmt -> {
                    throw UnsupportedOperationException("Unsupported frontend statement: $stmt")
                }
                is EtsCallStmt -> visitCallStmt(scope, stmt)
                is EtsThrowStmt -> visitThrowStmt(scope, stmt)
                is EtsNopStmt -> visitNopStmt(scope, stmt)
                is EtsRawStmt -> {
                    throw UnsupportedOperationException("Unsupported frontend statement: $stmt")
                }
                else -> {
                    logger.error { "Unknown stmt: $stmt" }
                    scope.doWithState {
                        newStmt(graph.successors(stmt).single())
                    }
                }
            }
        } catch (e: UnsupportedOperationException) {
            if (throwExceptionOnStepFailure) {
                throw e
            }

            val reason = e.message?.takeIf(String::isNotBlank) ?: "Unsupported TypeScript operation"
            state.terminateAsUnsupported(reason)

            return StepResult(
                forkedStates = scope.stepResult().forkedStates,
                originalStateAlive = true,
            )
        } catch (e: Exception) {
            stepFailed = true
            if (throwExceptionOnStepFailure) {
                throw e
            }

            logger.error {
                "Exception: $e\n${e.stackTrace.take(5).joinToString("\n") { "    $it" }}"
            }

            // Preserve the failed prefix and any forks whose callbacks already completed.
            // The machine stops this state separately from unsupported or returned paths.
            state.engineFailureReason = "${e::class.java.name}: ${e.message}"
            return scope.stepResult()
        }

        return scope.stepResult()
    }

    private fun visitVirtualMethodCall(scope: TsStepScope, stmt: TsVirtualMethodCallStmt) = with(ctx) {

        val instance = stmt.instance
        val callee = stmt.call.callee
        if (callee.wellKnownSymbol != null) {
            throw UnsupportedOperationException("Symbol-keyed method dispatch is not supported")
        }

        fun selectedMethod(receiverClass: EtsClass): EtsMethod? = if (stmt.call.isSuperCall) {
            graph.hierarchy.explicitSuperMethod(receiverClass, callee)
        } else {
            graph.hierarchy.nearestInstanceMethod(receiverClass, callee.name)
        }

        if (instance.sort == addressSort) {
            checkUndefinedOrNullPropertyRead(scope, instance.asExpr(addressSort), callee.name) ?: return
        }

        val resolver = exprResolverWithScope(scope)
        when (val result = resolver.tryApproximateInstanceCall(stmt)) {
            is TsExprApproximationResult.SuccessfulApproximation -> {
                scope.doWithState {
                    methodResult = TsMethodResult.Success.MockedCall(result.expr, callee)
                    newStmt(stmt.returnSite)
                }
                return
            }

            TsExprApproximationResult.ResolveFailure -> return
            TsExprApproximationResult.NoApproximation -> {}
        }

        if (stmt.call.wellKnownSymbol == EtsWellKnownSymbol.ITERATOR) {
            if (instance.sort == addressSort) {
                visitProjectIterator(scope, stmt, receiver = instance.asExpr(addressSort))
            } else {
                resolver.stopRuntimeFeatureLimitation(
                    reason = TsRuntimeFeatureLimitationReason.ARRAY_ITERATOR_UNSUPPORTED,
                    detail = "No modeled iterator for this receiver",
                )
            }
            return
        }

        if (stmt.call.wellKnownSymbol != null) {
            throw UnsupportedOperationException("Symbol-keyed method dispatch requires a supported intrinsic receiver")
        }

        if (instance.sort != addressSort) {
            unknownCallDispatcher.dispatch(scope, stmt, Reason.NON_REFERENCE_RECEIVER, instance)
            return
        }
        val receiver = instance.asExpr(addressSort)

        val isInitialization = callee.name == CONSTRUCTOR_NAME || callee.name == INSTANCE_INIT_METHOD_NAME
        val usesDeclaredInitialization = !stmt.targetCaptured && isInitialization
        if (usesDeclaredInitialization) {
            // Construction and field initialization retain their lexical owner for symbolic entry receivers.
            // Virtual lookup would select the derived initializer or recursively select its constructor.
            val isNewAllocation = stmt.hasConstructorAllocation(graph)
            val allocatedType = if (isNewAllocation) {
                // Dynamic new already selected its constructor before argument evaluation and allocation.
                scope.calcOnState { memory.typeStreamOf(receiver).singleOrNull() } as? EtsClassType
            } else {
                null
            }
            val initializer = stmt.resolveDeclaredInitialization(graph.hierarchy, allocatedType)
            if (initializer == null) {
                val ownerType = allocatedType ?: EtsClassType(callee.enclosingClass)
                val ownerIsMissing = graph.hierarchy.classesForType(ownerType).isEmpty()
                val reason = if (ownerIsMissing) Reason.RECEIVER_CLASS_NOT_FOUND else Reason.VIRTUAL_METHOD_NOT_FOUND
                unknownCallDispatcher.dispatch(scope, stmt, reason, receiver)
                return
            }

            scope.doWithState { newStmt(stmt.toConcrete(initializer)) }
            return
        }

        val concreteMethods: MutableList<EtsMethod> = mutableListOf()

        if (isAllocatedConcreteHeapRef(receiver)) {
            val field = mkFieldLValue(addressSort, receiver, callee.name)
            val functionRef = if (stmt.targetCaptured || stmt.call.isSuperCall) {
                null
            } else {
                scope.calcOnState { memory.read(field) }
            }
            val function = if (functionRef != null && isAllocatedConcreteHeapRef(functionRef)) {
                scope.calcOnState { associatedFunction[functionRef] }
            } else {
                null
            }

            if (function != null) {
                val resolvedArgs = buildList {
                    function.closure?.let(::add)
                    addAll(stmt.args)
                }
                val concreteCall = TsConcreteMethodCallStmt(
                    callee = function.method,
                    call = stmt.originalCall,
                    resolvedReceiver = functionRef,
                    instance = function.thisInstance ?: receiver,
                    args = resolvedArgs,
                    returnSite = stmt.returnSite,
                )

                scope.doWithState { newStmt(concreteCall) }
                return
            }

            val type = scope.calcOnState { memory.typeStreamOf(receiver) }.single()
            if (type is EtsClassType) {
                val classes = graph.hierarchy.classesForType(type)
                if (classes.isEmpty()) {
                    logger.warn { "Could not resolve class: ${type.typeName}" }
                    unknownCallDispatcher.dispatch(scope, stmt, Reason.RECEIVER_CLASS_NOT_FOUND, receiver)
                    return
                }
                if (classes.size > 1) {
                    logger.warn { "Multiple (${classes.size}) classes with name '${type.typeName}'" }
                    // scope.assert(falseExpr)
                    // return
                }
                concreteMethods += classes.mapNotNull(::selectedMethod)
            } else {
                logger.warn {
                    "Could not resolve method: $callee on type: $type"
                }
                unknownCallDispatcher.dispatch(scope, stmt, Reason.UNSUPPORTED_RECEIVER_TYPE, receiver)
                return
            }
        } else {
            val methods = if (stmt.call.isSuperCall) {
                graph.hierarchy.classesForType(EtsClassType(callee.enclosingClass))
                    .mapNotNull { graph.hierarchy.nearestInstanceMethod(it, callee.name) }
            } else {
                resolveEtsMethods(callee).filterNot { it.isStatic }
            }
            if (methods.isEmpty()) {
                if (callee.name !in listOf("then")) {
                    logger.warn { "Could not resolve method: $callee" }
                }
                unknownCallDispatcher.dispatch(scope, stmt, Reason.VIRTUAL_METHOD_NOT_FOUND, receiver)
                return
            }
            concreteMethods += methods
        }

        val possibleTypes = scope.calcOnState {
            // The type stream also contains the default Object type when no SDK Object is in the scene.
            memory.typeStreamOf(receiver).take(scene.projectAndSdkClasses.size + 1)
        }

        if (possibleTypes !is TypesResult.SuccessfulTypesResult) {
            unknownCallDispatcher.dispatch(scope, stmt, Reason.RECEIVER_TYPE_STREAM_UNAVAILABLE, receiver)
            return
        }

        val possibleTypesSet = possibleTypes.types.toSet()

        if (possibleTypesSet.singleOrNull() == EtsAnyType) {
            unknownCallDispatcher.dispatch(scope, stmt, Reason.ANY_RECEIVER, receiver)
            return
        }

        val filteredPossibleTypesSet = possibleTypesSet - EtsAnyType

        val methodsDeclaringClasses = concreteMethods.mapNotNull { it.enclosingClass } // is it right?
        val typeSystem = typeSystem<EtsType>()

        // take only possible classes with a corresponding method
        val intersectedTypes = filteredPossibleTypesSet.filter { possibleType ->
            methodsDeclaringClasses.any { typeSystem.isSupertype(it.type, possibleType) }
        }

        //
        val chosenMethods = intersectedTypes.flatMap { clazz ->
            graph.hierarchy.classesForType(clazz as EtsRefType).mapNotNull { candidate ->
                selectedMethod(candidate)?.let { clazz to it }
            }
        }.take(10) // TODO check it

        // logger.info {
        // "Preparing to fork on ${limitedConcreteMethods.size} methods out of ${concreteMethods.size}: ${
        //     limitedConcreteMethods.map { "${it.signature.enclosingClass.name}::${it.name}" }
        // }"
        // }

        val conditionsWithBlocks = chosenMethods.map { (clazz, method) ->
            val concreteCall = stmt.toConcrete(method)
            val block = { state: TsState -> state.newStmt(concreteCall) }

            val constraint = scope.calcOnState {
                // Select one runtime class even when the chosen method is declared by an ancestor.
                mkAnd(
                    memory.types.evalIsSubtype(receiver, clazz),
                    memory.types.evalIsSupertype(receiver, clazz),
                )
            }
            constraint to block
        }

        if (conditionsWithBlocks.isEmpty()) {
            logger.warn {
                "No suitable methods found for call: $callee with instance: $receiver"
            }
            unknownCallDispatcher.dispatch(scope, stmt, Reason.NO_SUITABLE_VIRTUAL_TARGET, receiver)
            return
        }

        scope.forkMulti(conditionsWithBlocks)
    }

    private fun visitProjectIterator(
        scope: TsStepScope,
        stmt: TsVirtualMethodCallStmt,
        receiver: UHeapRef,
    ) = with(ctx) {
        val types = scope.calcOnState { memory.typeStreamOf(receiver).take(scene.projectAndSdkClasses.size + 1) }
        val projectTypes = if (types is TypesResult.SuccessfulTypesResult) {
            types.types.filterIsInstance<EtsClassType>().distinct()
        } else {
            emptyList()
        }

        val declaredType = stmt.call.instance.type as? EtsClassType
        val declaredOwners = if (declaredType?.isResolved() == true) {
            graph.hierarchy.classesForType(declaredType)
        } else {
            emptyList()
        }
        val exactRuntimeType = if (types is TypesResult.SuccessfulTypesResult) {
            types.types.singleOrNull() as? EtsClassType
        } else {
            null
        }

        val targets = projectTypes.mapNotNull { type ->
            val owner = graph.hierarchy.classesForType(type).singleOrNull() ?: return@mapNotNull null
            val hasOwnerEvidence = type == exactRuntimeType ||
                declaredOwners.any { it in graph.hierarchy.getAncestors(owner) }
            if (!hasOwnerEvidence) return@mapNotNull null

            val method = graph.hierarchy.instanceSymbolMethod(owner, EtsWellKnownSymbol.ITERATOR)
                ?: return@mapNotNull null
            if (method.enclosingClass !in scene.projectClasses) return@mapNotNull null

            val matchesType = scope.calcOnState {
                mkAnd(memory.types.evalIsSubtype(receiver, type), memory.types.evalIsSupertype(receiver, type))
            }
            val enter: (TsState) -> Unit = { state -> state.newStmt(stmt.toConcrete(method)) }
            matchesType to enter
        }

        val reason = TsRuntimeFeatureLimitationReason.ARRAY_ITERATOR_UNSUPPORTED
        val detail = "No modeled or declared Symbol.iterator method for this receiver"
        if (targets.isEmpty()) {
            exprResolverWithScope(scope).stopRuntimeFeatureLimitation(reason = reason, detail = detail)
            return
        }

        val unmatched = mkNot(mkOr(targets.map { it.first }))
        val unsupported: (TsState) -> Unit = { state ->
            observer?.onRuntimeFeatureLimitationSafely(
                TsRuntimeFeatureLimitationEvent(statement = state.lastStmt, reason = reason, detail = detail),
            )
            state.terminateAsUnsupported(reason = "$reason: $detail")
        }
        scope.forkMulti(targets + (unmatched to unsupported))
    }

    private fun visitConcreteMethodCall(scope: TsStepScope, stmt: TsConcreteMethodCallStmt) {

        // NOTE: USE '.callee' INSTEAD OF '.method' !!!

        // TODO: observer

        val callee = stmt.callee.executableOverloadImplementation()

        if (ctx.isSourceModelClass(callee.signature.enclosingClass)) {
            val hasOwningModelFrame = scope.calcOnState {
                isUnknownCallModelFileActive(callee.signature.enclosingClass)
            }
            val callerIsSourceModel = ctx.isSourceModelClass(stmt.location.method.signature.enclosingClass)
            check(hasOwningModelFrame && callerIsSourceModel) {
                "Source model ${callee.signature} entered without its dispatcher-owned model frame"
            }
        }

        if (callee.signature.enclosingClass.name == "Log") {
            unknownCallDispatcher.dispatch(scope, stmt, Reason.LOGGING_CALL, callee.signature)
            return
        }

        val entryPoint = graph.entryPoints(callee).singleOrNull()
        if (entryPoint == null) {
            // logger.warn { "No entry point for method: $callee, mocking the call" }
            // If the method doesn't have entry points,
            // we go through it, we just mock the call
            unknownCallDispatcher.dispatch(scope, stmt, Reason.METHOD_BODY_UNAVAILABLE, callee.signature)
            return
        }

        scope.doWithState {
            registerCallee(stmt.returnSite, callee.cfg)

            val args = mutableListOf<UExpr<*>>()
            val numActual = stmt.args.size
            val numFormal = callee.parameters.size

            args += stmt.instance

            // vararg call:
            // function f(x: any, ...args: any[]) {}
            //   f(1, 2, 3) -> f(1, [2, 3])
            //   f(1, 2) -> f(1, [2])
            //   f(1) -> f(1, [])
            //   f() -> f(undefined, [])

            // normal call:
            // function g(x: any, y: any) {}
            //   g(1, 2) -> g(1, 2)
            //   g(1) -> g(1, undefined)
            //   g() -> g(undefined, undefined)
            //   g(1, 2, 3) -> g(1, 2)

            if (callee.parameters.isNotEmpty() && callee.parameters.last().isRest) {
                // vararg call

                // first n-1 args are normal
                val numNormal = numFormal - 1
                args += stmt.args.take(numNormal)

                // fill missing normal args with undefined
                repeat(numNormal - numActual) {
                    args += ctx.mkUndefinedValue()
                }

                // wrap rest args in array
                val content = stmt.args.drop(numNormal).map {
                    with(ctx) { it.toFakeObject(scope) }
                }
                val array = scope.calcOnState {
                    // In a common case we cannot determine the type of the array
                    val type = EtsArrayType(EtsUnknownType, dimensions = 1)
                    val descriptor = ctx.arrayDescriptorOf(type)

                    val address = memory.allocConcrete(descriptor)
                    memory.initializeArray(
                        arrayHeapRef = address,
                        type = descriptor,
                        sort = ctx.addressSort,
                        sizeSort = ctx.sizeSort,
                        contents = content.asSequence(),
                    )
                    address
                }
                args += array
            } else {
                // normal call

                // ignore extra args
                args += stmt.args.take(numFormal)

                // fill missing args with undefined
                repeat(numFormal - numActual) {
                    args += ctx.mkUndefinedValue()
                }
            }

            check(args.size - 1 == numFormal) {
                "Expected $numFormal arguments, got ${args.size - 1} (not counting 'this')"
            }

            // TODO: re-check push sorts for arguments
            pushSortsForActualArguments(args)
            callStack.push(callee, stmt.returnSite)
            memory.stack.push(args.toTypedArray(), callee.localsCount)
            newStmt(entryPoint)
        }
    }

    private fun visitIfStmt(scope: TsStepScope, stmt: EtsIfStmt) {
        val exprResolver = exprResolverWithScope(scope)

        val simpleValueResolver = exprResolver.simpleValueResolver
        observer?.onIfStatement(simpleValueResolver, stmt, scope)

        val expr = exprResolver.resolve(stmt.condition) ?: return

        scope.ensureTruthinessSupported(expr) ?: return

        val boolExpr = if (expr.sort == ctx.boolSort) {
            expr.asExpr(ctx.boolSort)
        } else {
            ctx.mkTruthyExpr(expr, scope)
        }

        observer?.onIfStatementWithResolvedCondition(simpleValueResolver, stmt, boolExpr, scope)

        val successors = graph.successors(stmt).take(2).toList()

        // We treat situations when if stmt doesn't have exactly two successors as a bug.
        // Kill the state with such error.
        if (successors.size != 2) {
            logger.error {
                "Incorrect CFG, an If stmt has only ${successors.size} successors, but 2 were expected"
            }
            scope.assert(ctx.falseExpr)
            return
        }

        val (posStmt, negStmt) = graph.successors(stmt).take(2).toList()

        scope.forkWithBlackList(
            boolExpr,
            posStmt,
            negStmt,
            blockOnTrueState = { newStmt(posStmt) },
            blockOnFalseState = { newStmt(negStmt) },
        )
    }

    private fun visitReturnStmt(scope: TsStepScope, stmt: EtsReturnStmt) {
        val exprResolver = exprResolverWithScope(scope)

        observer?.onReturnStatement(exprResolver.simpleValueResolver, stmt, scope)

        val valueToReturn = stmt.returnValue
            ?.let { exprResolver.resolve(it) ?: return }
            ?: ctx.mkUndefinedValue()

        returnFromMethod(scope, valueToReturn)
    }

    private fun returnFromMethod(scope: TsStepScope, value: UExpr<*>) {
        val method = scope.calcOnState { callStack.lastMethod() }
        val returnedValue = if (method.isAsync) {
            val existingPromise = ctx.existingPromiseOrEnsureNonThenable(
                scope = scope,
                value = value,
                hierarchy = graph.hierarchy,
                operation = "Async return",
            )
            if (existingPromise != null) {
                throw UnsupportedOperationException("Async return requires unmodeled Promise adoption")
            }

            ctx.createSettledPromise(
                scope = scope,
                value = value,
                settlement = PromiseState.FULFILLED,
            )
        } else {
            value
        }

        scope.doWithState { returnValue(returnedValue) }
    }

    private fun assignTo(
        scope: TsStepScope,
        lhv: EtsLValue,
        expr: UExpr<*>,
    ): Unit? {
        val exprResolver = exprResolverWithScope(scope)
        return when (lhv) {
            is EtsLocal -> exprResolver.handleAssignToLocal(lhv, expr)

            is EtsArrayAccess -> exprResolver.handleAssignToArrayIndex(lhv, expr)

            is EtsPropertyRef -> exprResolver.handleAssignToProperty(lhv, expr)

            is EtsClosureFieldRef -> exprResolver.handleAssignToClosureField(lhv, expr)

            is EtsInstanceFieldRef -> exprResolver.handleAssignToInstanceField(lhv, expr)

            is EtsStaticFieldRef -> exprResolver.handleAssignToStaticField(lhv, expr)

            else -> TODO("Not yet implemented")
        }
    }

    private fun assignToInDfltDflt(
        scope: TsStepScope,
        lhv: EtsLValue,
        expr: UExpr<*>,
    ): Unit? = with(ctx) {
        val exprResolver = exprResolverWithScope(scope)
        val file = scope.calcOnState { lastEnteredMethod.enclosingClass!!.declaringFile!! }

        fun isDfltLocalName(name: String): Boolean =
            name.startsWith("%") || name.startsWith("_tmp") || name == "this"

        when (lhv) {
            is EtsPropertyRef -> {
                exprResolver.handleAssignToProperty(lhv, expr)
            }

            is EtsClosureFieldRef -> {
                exprResolver.handleAssignToClosureField(lhv, expr)
            }

            is EtsLocal -> {
                val name = lhv.name
                if (isDfltLocalName(name)) {
                    // Normal local variable
                    exprResolver.handleAssignToLocal(lhv, expr)
                } else {
                    // Global variable
                    logger.info {
                        "Assigning to a global variable in %dflt: $name in $file"
                    }
                    writeGlobal(scope, file, name, expr)
                }
            }

            is EtsArrayAccess -> {
                val name = lhv.array.name
                if (isDfltLocalName(name)) {
                    // Normal local array variable
                    exprResolver.handleAssignToArrayIndex(lhv, expr)
                } else {
                    // Global array variable
                    logger.info {
                        "Assigning to an element of a global array variable in dflt: $name[${lhv.index}] in $file"
                    }
                    val array = readGlobal(scope, file, name) ?: return null
                    check(array.sort == addressSort) {
                        "Expected address sort for the array, got: ${array.sort}"
                    }
                    val arrayRef = array.asExpr(addressSort)

                    exprResolver.handleAssignToArrayIndex(lhv, expr, arrayRef)
                }
            }

            is EtsInstanceFieldRef -> {
                val name = lhv.instance.name
                if (isDfltLocalName(name)) {
                    // Normal local instance variable
                    exprResolver.handleAssignToInstanceField(lhv, expr)
                } else {
                    // Global instance variable
                    logger.info {
                        "Assigning to a field of a global variable in dflt: $name.${lhv.field.name} in $file"
                    }
                    val instance = readGlobal(scope, file, name) ?: return null
                    check(instance.sort == addressSort) {
                        "Expected address sort for the instance, got: ${instance.sort}"
                    }
                    val instanceRef = instance.asExpr(addressSort)
                    checkUndefinedOrNullPropertyRead(scope, instanceRef, propertyName = lhv.field.name) ?: return null

                    assignToInstanceField(
                        scope = scope,
                        instanceLocal = lhv.instance,
                        instance = instanceRef,
                        field = lhv.field,
                        expr = expr,
                        hierarchy = exprResolver.hierarchy,
                    )
                }
            }

            is EtsStaticFieldRef -> {
                exprResolver.handleAssignToStaticField(lhv, expr)
            }

            else -> {
                error("LHV of type ${lhv::class.java} is not supported in %dflt::%dflt: $lhv")
            }
        }
    }

    private fun visitDefineDataProperty(scope: TsStepScope, stmt: EtsDefineDataPropertyStmt) {
        exprResolverWithScope(scope).handleDefineDataProperty(stmt) ?: return
        val nextStmt = stmt.nextStmt ?: return
        scope.doWithState { newStmt(nextStmt) }
    }

    private fun visitAssignStmt(scope: TsStepScope, stmt: EtsAssignStmt) = with(ctx) {
        val exprResolver = exprResolverWithScope(scope)

        val callExpr = stmt.callExpr
        if (callExpr == null) {
            observer?.onAssignStatement(exprResolver.simpleValueResolver, stmt, scope)
        } else {
            val methodResult = scope.calcOnState { methodResult }

            when (methodResult) {
                is TsMethodResult.NoCall -> {
                    observer?.onCallWithUnresolvedArguments(exprResolver.simpleValueResolver, callExpr, scope)
                }

                is TsMethodResult.Success -> {
                    observer?.onAssignStatement(exprResolver.simpleValueResolver, stmt, scope)
                }

                is TsMethodResult.TsException -> {
                    error("Exceptions must be processed earlier")
                }
            }

            if (!options.interproceduralAnalysis && methodResult == TsMethodResult.NoCall) {
                unknownCallDispatcher.dispatch(scope, callExpr, stmt, Reason.INTERPROCEDURAL_ANALYSIS_DISABLED)
                return
            }
        }

        val expr = exprResolver.resolve(stmt.rhv) ?: return

        check(expr.sort != unresolvedSort) {
            "A value of the unresolved sort should never be returned from `resolve` function"
        }

        // Assignments in %dflt::%dflt are *special*...
        val isDflt = stmt.location.method.name == DEFAULT_ARK_METHOD_NAME &&
            stmt.location.method.enclosingClass?.name == DEFAULT_ARK_CLASS_NAME
        if (isDflt) {
            assignToInDfltDflt(scope, stmt.lhv, expr) ?: return
        } else {
            assignTo(scope, stmt.lhv, expr) ?: return
        }

        observer?.onAssignmentCompleted(exprResolver.simpleValueResolver, stmt, scope)

        val nextStmt = stmt.nextStmt ?: return
        scope.doWithState { newStmt(nextStmt) }
    }

    private fun visitCallStmt(scope: TsStepScope, stmt: EtsCallStmt) {
        if (scope.calcOnState { methodResult } is TsMethodResult.Success) {
            scope.doWithState { methodResult = TsMethodResult.NoCall }
            val nextStmt = stmt.nextStmt ?: return
            scope.doWithState { newStmt(nextStmt) }
            return
        }

        val exprResolver = exprResolverWithScope(scope)
        observer?.onCallStatement(exprResolver.simpleValueResolver, stmt, scope)

        if (options.interproceduralAnalysis) {
            exprResolver.resolve(stmt.expr) ?: return
            val nextStmt = stmt.nextStmt ?: return
            scope.doWithState { newStmt(nextStmt) }
            return
        }

        // intraprocedural analysis
        unknownCallDispatcher.dispatch(scope, stmt.expr, stmt, Reason.INTERPROCEDURAL_ANALYSIS_DISABLED)
    }

    private fun visitThrowStmt(scope: TsStepScope, stmt: EtsThrowStmt) {
        val exprResolver = exprResolverWithScope(scope)

        observer?.onThrowStatement(exprResolver.simpleValueResolver, stmt, scope)

        val resolvedException = exprResolver.resolve(stmt.exception) ?: return
        val exception = ctx.normalizeThrownValue(scope, resolvedException) ?: return
        val exceptionType = ctx.thrownValueType(scope, exception)

        scope.doWithState {
            methodResult = TsMethodResult.TsException(exception, exceptionType)
        }
    }

    private fun visitNopStmt(scope: TsStepScope, stmt: EtsNopStmt) {
        val successors = graph.successors(stmt).toList()
        when (successors.size) {
            0 -> returnFromMethod(scope, ctx.mkUndefinedValue())
            1 -> scope.doWithState { newStmt(successors.single()) }
            else -> error("A NOP statement must not have multiple successors")
        }
    }

    private fun exprResolverWithScope(scope: TsStepScope): TsExprResolver =
        TsExprResolver(
            ctx = ctx,
            scope = scope,
            options = options,
            hierarchy = graph.hierarchy,
            unknownCallDispatcher = unknownCallDispatcher,
            observer = observer,
        )

    fun getInitialState(
        method: EtsMethod,
        targets: List<TsTarget>,
        configureState: TsState.() -> Unit = {},
    ): TsState {
        val initialState = getInitialStateOrNull(method, targets, configureState)
        return checkNotNull(initialState) {
            "Initial constraints are infeasible for ${method.signature}"
        }
    }

    internal fun getInitialStateOrNull(
        method: EtsMethod,
        targets: List<TsTarget>,
        configureState: TsState.() -> Unit = {},
    ): TsState? = createInitialStateOrNull(ctx, graph, options, method, targets, configureState)

    // TODO: expand with interpreter implementation
    private val EtsStmt.nextStmt: EtsStmt?
        get() = graph.successors(this).firstOrNull()
}
