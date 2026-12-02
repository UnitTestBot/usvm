package org.usvm.machine

import org.jacodb.ets.model.EtsAliasType
import org.jacodb.ets.model.EtsClass
import org.jacodb.ets.model.EtsClassCategory
import org.jacodb.ets.model.EtsClassImpl
import org.jacodb.ets.model.EtsClassSignature
import org.jacodb.ets.model.EtsClassValueRef
import org.jacodb.ets.model.EtsField
import org.jacodb.ets.model.EtsFieldSignature
import org.jacodb.ets.model.EtsFile
import org.jacodb.ets.model.EtsFunctionType
import org.jacodb.ets.model.EtsGenericType
import org.jacodb.ets.model.EtsInstanceFieldRef
import org.jacodb.ets.model.EtsLexicalEnvType
import org.jacodb.ets.model.EtsLocal
import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsMethodParameter
import org.jacodb.ets.model.EtsPtrCallExpr
import org.jacodb.ets.model.EtsReturnStmt
import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.model.EtsStaticCallExpr
import org.jacodb.ets.model.EtsType
import org.jacodb.ets.model.EtsUnionType
import org.jacodb.ets.model.EtsUnknownType
import org.jacodb.ets.model.EtsVoidType
import org.jacodb.ets.utils.CONSTRUCTOR_NAME
import org.jacodb.ets.utils.callExpr
import org.usvm.machine.lifecycle.TsLifecycleInput
import org.usvm.machine.lifecycle.TsLifecycleInputPlanner
import org.usvm.machine.lifecycle.TsLifecycleMethodBuilder
import org.usvm.machine.lifecycle.TsLifecycleMethodEvidence
import org.usvm.machine.lifecycle.materialize
import org.usvm.machine.types.initialInputType
import org.usvm.util.canonicalizeExecutableOverloads

/** Extra entry methods to pass to the same analysis as the original class entry points. */
data class TsLifecycleScenarios(
    val scene: EtsScene,
    val methods: List<EtsMethod>,
    val returnedCallableScenarios: Map<EtsMethod, TsReturnedCallableScenario> = emptyMap(),
    val stateSequenceEntries: Set<EtsMethod> = emptySet(),
)

/** Plans finite source-independent call sequences. Synthetic bodies have no source spans. */
@JvmOverloads
fun buildTsLifecycleScenarios(
    scene: EtsScene,
    target: EtsClass,
    statefulMethodSequences: Boolean = true,
    materializeArrayInputs: Boolean = true,
): TsLifecycleScenarios {
    if (target.category != EtsClassCategory.CLASS || target.isDeclare) {
        return TsLifecycleScenarios(scene = scene, methods = emptyList())
    }

    val file = target.signature.file
    val driverFile = file.copy(fileName = "${file.fileName}.usvm-lifecycle")
    val owner = EtsClassSignature(name = "%Lifecycle\$${target.name}", file = driverFile)
    val constructors = target.methods.filter { it.name == CONSTRUCTOR_NAME }.canonicalizeExecutableOverloads()
    val constructor = constructors.singleOrNull()?.takeIf { !target.isAbstract && it.isExternalEntry() }
    val methods = target.methods.filter { it.name != CONSTRUCTOR_NAME && it.isExternalEntry() }
        .canonicalizeExecutableOverloads()
        .groupBy { it.name }
        .values
        .mapNotNull { it.singleOrNull() }
    val constructorTypes = constructor?.inputTypes().orEmpty()
    val plans = mutableListOf<LifecyclePlan>()
    var legacySequence: Pair<EtsMethod, EtsMethod>? = null

    val factories = methods.mapNotNull { method ->
        if (!method.isStatic && constructor == null) return@mapNotNull null
        val type = method.returnedFunctionType() ?: return@mapNotNull null
        val factoryInputs = method.inputTypes()
        val receiverInputs = if (method.isStatic) emptyList() else constructorTypes
        val callableInputs = type.inputTypes()
        val factoryEnd = receiverInputs.size + factoryInputs.size
        val factoryCall = ReturnedFactoryCall(
            factory = method,
            constructorArgumentCount = receiverInputs.size,
            factoryArgumentCount = factoryInputs.size,
            callableArgumentCount = callableInputs.size,
        )
        LifecyclePlan(
            name = "return.${method.name}",
            types = receiverInputs + factoryInputs + callableInputs,
            returnedFactoryCall = factoryCall,
        ) { args ->
            val receiver = if (method.isStatic) {
                null
            } else {
                construct(requireNotNull(constructor), args.slice(to = receiverInputs.size))
            }
            val pointer = callMethod(method, receiver, resultType = EtsUnknownType) {
                args.slice(from = receiverInputs.size, to = factoryEnd)
            }
            ensureKnownCallable(pointer)
            callPointer(pointer, type, args.slice(from = factoryEnd))
        }
    }
    plans += factories.take(MAX_RETURNED_FUNCTIONS)

    if (constructor != null) {
        val fields = target.fields.mapNotNull { field -> field.callableFieldType()?.let { field to it } }
        for ((field, type) in fields.take(MAX_CALLABLE_FIELDS)) {
            plans += LifecyclePlan(name = "field.${field.name}", types = constructorTypes + type.inputTypes()) { args ->
                val receiver = construct(constructor, args.slice(to = constructorTypes.size))
                val pointer = newLocal(field.type)
                assign(target = pointer, value = EtsInstanceFieldRef(receiver, field.signature, field.type))
                ensureKnownCallable(pointer)
                callPointer(pointer, type, args.slice(from = constructorTypes.size), receiver, field)
            }
        }

        val initializedMethods = methods.filter { !it.isStatic && it.returnedFunctionType() == null }
        for (method in initializedMethods.take(MAX_INITIALIZED_METHODS)) {
            plans += directMethodPlan(name = "instance.${method.name}", method, constructor, constructorTypes)
        }

        val first = initializedMethods.firstOrNull { it.returnType == EtsVoidType }
        val second = initializedMethods.firstOrNull { it != first }
        if (first != null && second != null) {
            legacySequence = first to second
            plans += sequencePlan(name = "sequence.${first.name}.${second.name}", constructor, first, second)
        }
    }

    val planner = TsLifecycleInputPlanner(scene)
    val calledMethods = methods.filter { it.returnedFunctionType() == null }.mapNotNull { method ->
        if (!method.isStatic && constructor == null) return@mapNotNull null
        directMethodPlan(name = method.name, method, constructor, constructorTypes)
    }
    val callablePlans = plans.filter { it.name.startsWith("return.") || it.name.startsWith("field.") }
    val witnessCandidates = callablePlans + calledMethods
    val witnessPlans = witnessCandidates.filter { it.types.size <= MAX_ARGUMENTS }.mapNotNull { plan ->
        val witness = preferredWitness(plan.types, planner) ?: return@mapNotNull null
        plan.copy(name = "witness.${plan.name}", witness = witness)
    }.sortedByDescending { it.witness?.second is TsLifecycleInput.Callback }
    val selectedWitnesses = witnessPlans.take(MAX_WITNESS_METHODS)
    plans += selectedWitnesses
    val comparisonWitness = selectedWitnesses.firstNotNullOfOrNull { it.comparisonAlternative(planner) }
    if (comparisonWitness != null) plans += comparisonWitness
    val predicateWitness = selectedWitnesses.firstNotNullOfOrNull { it.booleanAlternative(planner) }
    if (predicateWitness != null) plans += predicateWitness

    val statePlans = if (constructor != null && statefulMethodSequences) {
        val instanceMethods = methods.filterNot { it.isStatic }
        statefulSequencePlans(scene, constructor, instanceMethods, planner, legacySequence)
    } else {
        emptyList()
    }
    plans += statePlans

    if (materializeArrayInputs) plans += arrayInputPlans(statePlans, calledMethods, planner)

    return materializeLifecyclePlans(scene = scene, owner = owner, plans = plans)
}

private fun arrayInputPlans(
    statePlans: List<LifecyclePlan>,
    calledMethods: List<LifecyclePlan>,
    planner: TsLifecycleInputPlanner,
): List<LifecyclePlan> {
    val arraySequences = statePlans.asSequence()
        .mapNotNull { it.withArrayInput(name = "array.${it.name}", planner) }
        .take(MAX_ARRAY_SEQUENCES)
        .toList()
    val arrayCalls = calledMethods.asSequence()
        .filter { it.types.size <= MAX_ARGUMENTS }
        .mapNotNull { it.withArrayInput(name = "array.call.${it.name.stateNamePart()}", planner) }
        .take(MAX_ARRAY_INPUTS - arraySequences.size)

    return arraySequences + arrayCalls
}

private fun materializeLifecyclePlans(
    scene: EtsScene,
    owner: EtsClassSignature,
    plans: List<LifecyclePlan>,
): TsLifecycleScenarios {
    val driverFile = owner.file
    val returnedCallableScenarios = linkedMapOf<EtsMethod, TsReturnedCallableScenario>()
    val stateSequenceEntries = linkedSetOf<EtsMethod>()
    val structuralClasses = mutableListOf<EtsClass>()
    val entries = plans.filter { it.types.size <= MAX_ARGUMENTS }.map { plan ->
        val builder = TsLifecycleMethodBuilder(owner, plan.name)
        val witnesses = plan.sequenceWitnesses + listOfNotNull(plan.witness).toMap()
        val args = LifecycleArguments(builder, plan.types, witnesses)
        val result = plan.execute(builder, args)
        val generated = builder.finish(result)
        structuralClasses += builder.structuralClasses
        val entry = generated.first()
        if (plan.stateSequence) stateSequenceEntries += entry

        val factoryCall = plan.returnedFactoryCall
        if (factoryCall != null && plan.witness == null) {
            returnedCallableScenarios[entry] = factoryCall.describe(entry)
        }
        generated
    }
    if (entries.isEmpty()) return TsLifecycleScenarios(scene = scene, methods = emptyList())

    val driverExists = scene.projectFiles.any { it.signature == driverFile }
    check(!driverExists) { "Lifecycle driver file already exists: $driverFile" }
    val driver = EtsClassImpl(signature = owner, fields = emptyList(), methods = entries.flatten())
    val generated = EtsFile(
        signature = driverFile,
        classes = listOf(driver) + structuralClasses,
        namespaces = emptyList(),
    )
    val extended = EtsScene(scene.projectFiles + generated, scene.sdkFiles, scene.projectName)
    return TsLifecycleScenarios(
        scene = extended,
        methods = entries.map { it.first() },
        returnedCallableScenarios = returnedCallableScenarios,
        stateSequenceEntries = stateSequenceEntries,
    )
}

private data class LifecyclePlan(
    val name: String,
    val types: List<EtsType>,
    val witness: Pair<Int, TsLifecycleInput>? = null,
    val directMethod: EtsMethod? = null,
    val returnedFactoryCall: ReturnedFactoryCall? = null,
    val sequenceWitnesses: Map<Int, TsLifecycleInput> = emptyMap(),
    val stateSequence: Boolean = false,
    val execute: TsLifecycleMethodBuilder.(LifecycleArguments) -> EtsLocal,
) {
    fun withArrayInput(name: String, planner: TsLifecycleInputPlanner): LifecyclePlan? {
        for ((index, type) in types.withIndex()) {
            if (index in sequenceWitnesses) continue
            val array = planner.singletonArray(type) ?: continue
            val arrayWitnesses = sequenceWitnesses + (index to array)
            val otherWitness = if (sequenceWitnesses.isEmpty()) preferredWitness(types, planner) else witness
            return copy(name = name, witness = otherWitness, sequenceWitnesses = arrayWitnesses)
        }
        return null
    }

    fun booleanAlternative(planner: TsLifecycleInputPlanner): LifecyclePlan? {
        val (argumentIndex, input) = witness ?: return null
        val callback = input as? TsLifecycleInput.Callback ?: return null
        val alternative = planner.booleanAlternative(callback) ?: return null

        return copy(name = "$name.true", witness = argumentIndex to alternative)
    }

    fun comparisonAlternative(planner: TsLifecycleInputPlanner): LifecyclePlan? {
        val method = directMethod ?: return null
        val (argumentIndex, input) = witness ?: return null
        val constructed = input as? TsLifecycleInput.Constructed ?: return null
        val receiverArgumentCount = types.size - method.inputTypes().size
        val parameter = method.parameters.getOrNull(argumentIndex - receiverArgumentCount) ?: return null

        val alternative = planner.comparisonAlternative(constructed, method, parameter.index) ?: return null
        return copy(name = "$name.comparison", witness = argumentIndex to alternative)
    }
}

private data class ReturnedFactoryCall(
    val factory: EtsMethod,
    val constructorArgumentCount: Int,
    val factoryArgumentCount: Int,
    val callableArgumentCount: Int,
) {
    fun describe(entry: EtsMethod): TsReturnedCallableScenario {
        val invocationSite = entry.cfg.stmts.single { statement ->
            val call = statement.callExpr as? EtsPtrCallExpr
            call != null && call.receiver == null
        }
        return TsReturnedCallableScenario(
            factory = factory,
            constructorArgumentCount = constructorArgumentCount,
            factoryArgumentCount = factoryArgumentCount,
            callableArgumentCount = callableArgumentCount,
            invocationSite = invocationSite,
        )
    }
}

private class LifecycleArguments(
    private val builder: TsLifecycleMethodBuilder,
    types: List<EtsType>,
    private val witnesses: Map<Int, TsLifecycleInput>,
) {
    private val locals = types.mapIndexed { index, type ->
        if (index in witnesses) null else builder.argument(type)
    }.toMutableList()

    // Witness constructors can have effects. Emit them at the relevant call site after receiver selection.
    fun slice(from: Int = 0, to: Int = locals.size): List<EtsLocal> = (from until to).map { index ->
        val local = locals[index]
        if (local != null) {
            local
        } else {
            builder.materialize(witnesses.getValue(index)).also { locals[index] = it }
        }
    }
}

private fun EtsMethod.isExternalEntry(): Boolean =
    !isPrivate && !isProtected && !isAbstract && !isAccessor && !isDeclare &&
        !name.startsWith('%') && !name.startsWith('#') && cfg.stmts.isNotEmpty()

private fun EtsMethod.returnedFunctionType(): EtsFunctionType? =
    cfg.stmts.asSequence().filterIsInstance<EtsReturnStmt>()
        .firstNotNullOfOrNull { it.returnValue?.type?.functionType() }
        ?: returnType.functionType()

private fun EtsField.callableFieldType(): EtsFunctionType? {
    val inaccessible = isPrivate || isProtected || isStatic || isAccessor || name.startsWith('#')
    if (inaccessible) return null

    return type.functionType()
}

private fun EtsType.functionType(): EtsFunctionType? = when (this) {
    is EtsFunctionType -> this
    is EtsAliasType -> originalType.functionType()
    is EtsUnionType -> types.firstNotNullOfOrNull { it.functionType() }
    else -> null
}

private fun EtsMethod.inputTypes(): List<EtsType> = inputTypes(parameters, typeParameters)

private fun EtsFunctionType.inputTypes(): List<EtsType> = inputTypes(signature.parameters, typeParameters)

private fun List<EtsMethodParameter>.lifecycleParameters(): List<EtsMethodParameter> =
    filterNot { it.type is EtsLexicalEnvType }.dropLastWhile { it.isOptional || it.isRest }

private fun inputTypes(parameters: List<EtsMethodParameter>, typeParameters: List<EtsType>): List<EtsType> {
    val generics = typeParameters.filterIsInstance<EtsGenericType>().associateBy { it.typeName }
    return parameters.lifecycleParameters().map { it.type.initialInputType(generics) }
}

private fun preferredWitness(types: List<EtsType>, planner: TsLifecycleInputPlanner): Pair<Int, TsLifecycleInput>? {
    val candidates = types.mapIndexedNotNull { index, type ->
        when (val input = planner.plan(type)) {
            is TsLifecycleInput.Callback, is TsLifecycleInput.Constructed -> index to input
            is TsLifecycleInput.Literal -> if (input.value is EtsClassValueRef) index to input else null
            is TsLifecycleInput.Structural, is TsLifecycleInput.SingletonArray, null -> null
        }
    }
    return candidates.firstOrNull { it.second is TsLifecycleInput.Callback }
        ?: candidates.firstOrNull()
}

private fun directMethodPlan(
    name: String,
    method: EtsMethod,
    constructor: EtsMethod?,
    constructorTypes: List<EtsType>,
): LifecyclePlan {
    val receiverTypes = if (method.isStatic) emptyList() else constructorTypes
    return LifecyclePlan(name = name, types = receiverTypes + method.inputTypes(), directMethod = method) { args ->
        val receiver = if (method.isStatic) {
            null
        } else {
            construct(requireNotNull(constructor), args.slice(to = receiverTypes.size))
        }
        callMethod(method, receiver) { args.slice(from = receiverTypes.size) }
    }
}

private fun statefulSequencePlans(
    scene: EtsScene,
    constructor: EtsMethod,
    methods: List<EtsMethod>,
    planner: TsLifecycleInputPlanner,
    legacySequence: Pair<EtsMethod, EtsMethod>?,
): List<LifecyclePlan> {
    val sdkClasses = scene.sdkClasses.mapTo(mutableSetOf()) { it.signature }
    val projectClassNames = scene.projectClasses.mapTo(mutableSetOf()) { it.name }
    val evidence = methods.associateWith(::TsLifecycleMethodEvidence)
    val effects = evidence.mapValues { (_, body) -> body.receiverEffects(sdkClasses, projectClassNames) }
    val readers = linkedMapOf<String, MutableList<EtsMethod>>()
    for ((method, effect) in effects) {
        for (field in effect.reads) readers.getOrPut(field, ::mutableListOf).add(method)
    }

    return sequence {
        // Prefer pure observations of a changed field. Give each writer a turn before returning to it.
        for (observing in listOf(true, false)) {
            val candidates = effects.filterValues { it.writes.isNotEmpty() }.map { (writer, effect) ->
                effect.writes.asSequence()
                    .flatMap { readers[it].orEmpty() }
                    .distinct()
                    .filter { reader ->
                        val readerEffect = effects.getValue(reader)
                        val observesChangedField = effect.writes.any { field ->
                            field in readerEffect.reads && field !in readerEffect.writes
                        }
                        writer != reader && observing == observesChangedField
                    }
                    .map { reader -> writer to reader }
                    .iterator()
            }
            val pending = ArrayDeque(candidates)
            while (pending.isNotEmpty()) {
                val writerCandidates = pending.removeFirst()
                if (!writerCandidates.hasNext()) continue
                yield(writerCandidates.next())
                pending.addLast(writerCandidates)
            }
        }
    }.mapNotNull { (writer, reader) ->
        val writerEnd = constructor.inputTypes().size + writer.inputTypes().size
        val plan = sequencePlan(
            name = "state.${writer.name.stateNamePart()}.${reader.name.stateNamePart()}",
            constructor = constructor,
            first = writer,
            second = reader,
            stateSequence = true,
        )
        if (plan.types.size > MAX_ARGUMENTS) return@mapNotNull null

        val remainingFields = minOf(MAX_STRUCTURAL_FIELDS, MAX_ARGUMENTS - plan.types.size + 1)
        val witnesses = mutableMapOf<Int, TsLifecycleInput>()
        val conventional = preferredWitness(plan.types, planner)
        if (conventional != null) witnesses += conventional

        val readerEvidence = evidence.getValue(reader)
        for ((offset, parameter) in reader.parameters.lifecycleParameters().withIndex()) {
            val index = writerEnd + offset
            val structural = readerEvidence.structuralWitness(plan.types[index], parameter.index, remainingFields)
            if (structural == null) continue
            witnesses[index] = structural
            break
        }
        val duplicatesLegacySequence = witnesses.isEmpty() && legacySequence == (writer to reader)
        if (duplicatesLegacySequence) return@mapNotNull null

        plan.copy(sequenceWitnesses = witnesses)
    }.take(MAX_STATE_SEQUENCES).toList()
}

private fun String.stateNamePart(): String = replace("%", "%25").replace(".", "%2E")

private fun sequencePlan(
    name: String,
    constructor: EtsMethod,
    first: EtsMethod,
    second: EtsMethod,
    stateSequence: Boolean = false,
): LifecyclePlan {
    val constructorTypes = constructor.inputTypes()
    val firstTypes = first.inputTypes()
    val firstEnd = constructorTypes.size + firstTypes.size

    return LifecyclePlan(
        name = name,
        types = constructorTypes + firstTypes + second.inputTypes(),
        stateSequence = stateSequence,
    ) { args ->
        val receiver = construct(constructor, args.slice(to = constructorTypes.size))
        callMethod(first, receiver) { args.slice(from = constructorTypes.size, to = firstEnd) }
        callMethod(second, receiver) { args.slice(from = firstEnd) }
    }
}

private fun TsLifecycleMethodBuilder.callMethod(
    method: EtsMethod,
    receiver: EtsLocal?,
    resultType: EtsType = method.returnType,
    arguments: () -> List<EtsLocal>,
): EtsLocal {
    val call = if (receiver == null) {
        EtsStaticCallExpr(callee = method.signature, args = arguments(), type = resultType)
    } else {
        val type = EtsFunctionType(method.signature)
        val field = EtsFieldSignature(method.signature.enclosingClass, method.name, type)
        val pointer = newLocal(type)
        assign(target = pointer, value = EtsInstanceFieldRef(receiver, field, type))
        EtsPtrCallExpr(
            ptr = pointer,
            callee = method.signature,
            args = arguments(),
            type = resultType,
            receiver = receiver,
        )
    }
    val result = newLocal(resultType)
    assign(target = result, value = call)
    return result
}

private fun TsLifecycleMethodBuilder.callPointer(
    pointer: EtsLocal,
    type: EtsFunctionType,
    args: List<EtsLocal>,
    receiver: EtsLocal? = null,
    field: EtsField? = null,
): EtsLocal {
    val signature = type.signature.copy(
        enclosingClass = field?.signature?.enclosingClass ?: EtsClassSignature.UNKNOWN,
        name = field?.name ?: pointer.name,
        parameters = type.signature.parameters.filterNot { it.type is EtsLexicalEnvType },
    )
    val call = EtsPtrCallExpr(
        ptr = pointer,
        callee = signature,
        args = args,
        type = signature.returnType,
        receiver = receiver,
    )
    val result = newLocal(signature.returnType)
    assign(target = result, value = call)
    return result
}

private const val MAX_RETURNED_FUNCTIONS = 8
private const val MAX_CALLABLE_FIELDS = 8
private const val MAX_INITIALIZED_METHODS = 4
private const val MAX_WITNESS_METHODS = 4
private const val MAX_STATE_SEQUENCES = 8
private const val MAX_ARRAY_INPUTS = 8
private const val MAX_ARRAY_SEQUENCES = 4
private const val MAX_STRUCTURAL_FIELDS = 3
private const val MAX_ARGUMENTS = 12
