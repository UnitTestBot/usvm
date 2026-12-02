package org.usvm.ts.calls

import kotlinx.serialization.Serializable
import org.jacodb.ets.model.EtsClassCategory
import org.jacodb.ets.model.EtsFileSignature
import org.jacodb.ets.model.EtsMethod
import org.usvm.UExpr
import org.usvm.api.TsTestValue
import org.usvm.machine.TsReturnedCallableScenario
import org.usvm.machine.state.TsState
import org.usvm.machine.state.lastStmt
import org.usvm.util.TsTestResolver
import org.usvm.util.TsUnsupportedEnvironmentWitnessException
import org.usvm.util.mkRegisterStackLValue
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.IdentityHashMap
import kotlin.time.TimeSource

@Serializable
internal enum class CallsClassInvocationKind { CONSTRUCTOR, STATIC_METHOD, INSTANCE_METHOD }

/** Concrete original inputs, without a predicted output for suspended paths or a symbolic restart image. */
@Serializable
internal data class CallsClassInputCandidate(
    val stateId: String,
    val entryMethod: String,
    val currentMethod: String,
    val statementIndex: Int,
    val className: String,
    val methodName: String,
    val invocationKind: CallsClassInvocationKind,
    val outcome: String,
    val profile: CallsExperimentProfile,
    val origin: CallsCoverageCandidateOrigin,
    val completion: CallsCoverageCompletion?,
    val suspensionReason: String?,
    val suspendedAtMachineStop: Boolean,
    val emittedAtMillis: Long,
    val inputs: CallsConcreteHeap,
    val environmentComplete: Boolean,
    val environmentLimitations: List<String>,
    val nativeReplayValidated: Boolean = false,
    val returnedCallableScenario: CallsReturnedCallableScenario? = null,
    val stateSequenceFreshResidualCalls: Int? = null,
    val predictedReturn: CallsConcreteReturnedValue? = null,
    val returnExtractionLimitation: String? = null,
    val inputMethodCalls: List<CallsConcreteInputMethodCall> = emptyList(),
    val inputMethodExtractionLimitation: String? = null,
)

/** Replays the factory and its detached result using three consecutive slices of the input heap roots. */
@Serializable
internal data class CallsReturnedCallableScenario(
    val sourceFile: String,
    val className: String,
    val factoryMethod: String,
    val factorySignature: String,
    val factoryIsStatic: Boolean,
    val constructorArgumentCount: Int,
    val factoryArgumentCount: Int,
    val callableArgumentCount: Int,
    val invocationReached: Boolean,
    val callableTargetMethod: String? = null,
    val freshResidualCallCount: Int,
)

@Serializable
internal data class CallsClassInputExtractionFailure(
    val stateId: String,
    val entryMethod: String,
    val outcome: String,
    val diagnostic: String,
    val environmentOnly: Boolean = false,
    val originalEngineFailureReason: String? = null,
    val currentMethod: String? = null,
    val currentSourceFile: String? = null,
    val statementIndex: Int? = null,
)

@Serializable
internal data class CallsClassInputJournalMetadata(
    val path: String,
    val records: Long,
    val bytes: Long,
    val sha256: String,
    val complete: Boolean,
    val schemaVersion: Int = 1,
    val format: String = "JSONL",
)

/** Reuses the normal before-test resolver; materialization failures remain explicit journal records. */
internal class CallsClassInputCandidates(
    output: Path,
    private val profile: CallsExperimentProfile,
    private val returnedCallableScenarios: Map<EtsMethod, TsReturnedCallableScenario> = emptyMap(),
    private val stateSequenceEntries: Set<EtsMethod> = emptySet(),
) {
    private val candidates = InputJournal(path = output.resolve("input-candidates.jsonl"))
    private val failures = InputJournal(path = output.resolve("input-extraction-failures.jsonl"))
    private val bindings = IdentityHashMap<EtsMethod, Result<EntryBindings>>()
    private var ioFailed = false

    var extractionElapsedNanos: Long = 0
        private set

    var writeElapsedNanos: Long = 0
        private set

    fun registerInitialState(method: EtsMethod, state: TsState) {
        bindings[method] = runCatching {
            val receiver = state.memory.read(mkRegisterStackLValue(state.ctx.addressSort, idx = 0))
            val parameters = method.parameters.mapIndexed { index, _ ->
                val slot = index + 1
                val storageSort = checkNotNull(state.getSortForLocal(slot)) { "Entry input has no initialized sort" }
                state.memory.read(mkRegisterStackLValue(storageSort, idx = slot))
            }
            EntryBindings(receiver = receiver, parameters = parameters)
        }
    }

    fun append(state: TsState, outcome: String, emittedAtMillis: Long, stopped: Boolean) {
        val started = TimeSource.Monotonic.markNow()
        val location = state.lastStmt.location
        val currentMethod = location.method.signature
        val currentSourceFile = currentMethod.enclosingClass.file.toString()
        val extracted = runCatching {
            resolveCandidate(state = state, outcome = outcome, emittedAtMillis = emittedAtMillis, stopped = stopped)
        }
        extractionElapsedNanos += started.elapsedNow().inWholeNanoseconds

        val writeStarted = TimeSource.Monotonic.markNow()
        try {
            extracted.fold(
                onSuccess = { result ->
                    candidates.append(encodeCallsArtifact(result))
                    for (environmentFailure in result.environmentLimitations) {
                        val diagnostic = CallsClassInputExtractionFailure(
                            stateId = state.id.toString(),
                            entryMethod = state.entrypoint.signature.toString(),
                            outcome = outcome,
                            diagnostic = environmentFailure,
                            environmentOnly = true,
                            originalEngineFailureReason = state.engineFailureReason,
                            currentMethod = currentMethod.toString(),
                            currentSourceFile = currentSourceFile,
                            statementIndex = location.index,
                        )
                        failures.append(encodeCallsArtifact(diagnostic))
                    }
                },
                onFailure = { failure ->
                    val diagnostic = CallsClassInputExtractionFailure(
                        stateId = state.id.toString(),
                        entryMethod = state.entrypoint.signature.toString(),
                        outcome = outcome,
                        diagnostic = "${failure::class.java.name}: ${failure.message}",
                        originalEngineFailureReason = state.engineFailureReason,
                        currentMethod = currentMethod.toString(),
                        currentSourceFile = currentSourceFile,
                        statementIndex = location.index,
                    )
                    failures.append(encodeCallsArtifact(diagnostic))
                },
            )
        } catch (failure: IOException) {
            ioFailed = true
            throw failure
        } finally {
            writeElapsedNanos += writeStarted.elapsedNow().inWholeNanoseconds
        }
    }

    private fun resolveCandidate(
        state: TsState,
        outcome: String,
        emittedAtMillis: Long,
        stopped: Boolean,
    ): CallsClassInputCandidate {
        val location = state.lastStmt.location
        val currentMethod = location.method.signature
        val method = state.entrypoint
        val returnedCallablePlan = returnedCallableScenarios[method]
        val enteredCallable = returnedCallablePlan?.enteredCallable(state)
        val resolveMethodCalls = enteredCallable != null && state.freshResidualCallCount > 0
        val environment = resolveOriginalEnvironment(state = state, resolveMethodCalls = resolveMethodCalls)
        val inputs = environment.inputs
        val suspended = outcome != "RETURNED" && outcome != "THREW"
        val reason = if (suspended) state.engineFailureReason ?: state.unsupportedReason ?: outcome else null
        val returnedCallable = returnedCallablePlan?.let { scenario ->
            describeReturnedCallable(scenario, enteredCallable, state, inputHeap = inputs.heap)
        }
        val stateSequence = method in stateSequenceEntries
        val observesReturn = enteredCallable != null || stateSequence
        val predictedReturn = if (outcome == "RETURNED" && observesReturn) {
            runCatching { resolveReturnedValue(state) }
        } else {
            null
        }
        val resultFailure = predictedReturn?.exceptionOrNull()
        val methodCallFailure = inputs.methodCalls?.exceptionOrNull()
        return CallsClassInputCandidate(
            stateId = state.id.toString(),
            entryMethod = method.signature.toString(),
            currentMethod = currentMethod.toString(),
            statementIndex = location.index,
            className = method.signature.enclosingClass.name,
            methodName = method.name,
            invocationKind = when {
                method.name == "constructor" -> CallsClassInvocationKind.CONSTRUCTOR
                method.isStatic -> CallsClassInvocationKind.STATIC_METHOD
                else -> CallsClassInvocationKind.INSTANCE_METHOD
            },
            outcome = outcome,
            profile = profile,
            origin = if (suspended) {
                CallsCoverageCandidateOrigin.SUSPENDED
            } else {
                CallsCoverageCandidateOrigin.TERMINATED
            },
            completion = when (outcome) {
                "RETURNED" -> CallsCoverageCompletion.RETURNED
                "THREW" -> CallsCoverageCompletion.THREW
                else -> null
            },
            suspensionReason = reason,
            suspendedAtMachineStop = suspended && stopped,
            emittedAtMillis = emittedAtMillis,
            inputs = inputs.heap,
            environmentComplete = environment.limitation == null,
            environmentLimitations = listOfNotNull(environment.limitation),
            returnedCallableScenario = returnedCallable,
            stateSequenceFreshResidualCalls = if (stateSequence) state.freshResidualCallCount else null,
            predictedReturn = predictedReturn?.getOrNull(),
            returnExtractionLimitation = resultFailure?.let { "${it::class.java.name}: ${it.message}" },
            inputMethodCalls = inputs.methodCalls?.getOrNull().orEmpty(),
            inputMethodExtractionLimitation = methodCallFailure?.let { "${it::class.java.name}: ${it.message}" },
        )
    }

    private fun describeReturnedCallable(
        scenario: TsReturnedCallableScenario,
        enteredCallable: EtsMethod?,
        state: TsState,
        inputHeap: CallsConcreteHeap,
    ): CallsReturnedCallableScenario {
        val argumentCount = scenario.constructorArgumentCount + scenario.factoryArgumentCount +
            scenario.callableArgumentCount
        check(inputHeap.receiver == null && inputHeap.arguments.size == argumentCount) {
            "The returned-callable inputs do not match the generated wrapper's argument groups"
        }

        val factory = scenario.factory
        val owner = factory.signature.enclosingClass
        return CallsReturnedCallableScenario(
            sourceFile = owner.file.fileName,
            className = owner.name,
            factoryMethod = factory.name,
            factorySignature = factory.signature.toString(),
            factoryIsStatic = factory.isStatic,
            constructorArgumentCount = scenario.constructorArgumentCount,
            factoryArgumentCount = scenario.factoryArgumentCount,
            callableArgumentCount = scenario.callableArgumentCount,
            invocationReached = enteredCallable != null,
            callableTargetMethod = enteredCallable?.signature?.toString(),
            freshResidualCallCount = state.freshResidualCallCount,
        )
    }

    private fun resolveReturnedValue(state: TsState): CallsConcreteReturnedValue {
        val prototypes = IdentityHashMap<TsTestValue.TsClass, CallsConcretePrototype>()
        val result = createResolver(prototypes).resolveReturnedValue(state)
        return concreteCallsReturnedValue(value = result, prototypes = prototypes)
    }

    private fun resolveOriginalEnvironment(state: TsState, resolveMethodCalls: Boolean): ResolvedEnvironment {
        val method = state.entrypoint
        val binding = checkNotNull(bindings[method]) { "Missing original entry bindings" }
        val initial = binding.getOrThrow()
        val prototypes = IdentityHashMap<TsTestValue.TsClass, CallsConcretePrototype>()
        val resolver = createResolver(prototypes)

        fun resolve(includeEnvironment: Boolean): CallsConcreteInputs {
            if (resolveMethodCalls) {
                val resolved = resolver.resolveInputsWithResidualCalls(
                    state = state,
                    inputValues = initial.parameters,
                    receiverValue = initial.receiver,
                    resolveEnvironment = includeEnvironment,
                )
                return concreteCallsInputs(
                    inputs = resolved.inputs,
                    prototypes = prototypes,
                    methodCalls = resolved.calls,
                )
            }

            val inputs = resolver.resolveInputs(
                method = method,
                state = state,
                inputValues = initial.parameters,
                receiverValue = initial.receiver,
                resolveEnvironment = includeEnvironment,
            )
            return concreteCallsInputs(inputs, prototypes)
        }

        return try {
            ResolvedEnvironment(inputs = resolve(includeEnvironment = true), limitation = null)
        } catch (failure: TsUnsupportedEnvironmentWitnessException) {
            ResolvedEnvironment(
                inputs = resolve(includeEnvironment = false),
                limitation = "${failure::class.java.name}: ${failure.message}",
            )
        }
    }

    private fun createResolver(prototypes: MutableMap<TsTestValue.TsClass, CallsConcretePrototype>): TsTestResolver =
        TsTestResolver(onClassResolved = { value, owner ->
            val builtinObject = owner.name == "Object" && owner.signature.file == EtsFileSignature.UNKNOWN
            prototypes[value] = CallsConcretePrototype(
                signature = owner.signature,
                ordinaryObject = owner.category == EtsClassCategory.OBJECT || builtinObject,
            )
        })

    fun checkpoint() {
        candidates.flush()
        failures.flush()
    }

    fun finish(): Pair<CallsClassInputJournalMetadata, CallsClassInputJournalMetadata> {
        val saved = runCatching { candidates.finish(complete = !ioFailed) }
        val rejected = runCatching { failures.finish(complete = !ioFailed) }
        return saved.getOrThrow() to rejected.getOrThrow()
    }

    private data class EntryBindings(val receiver: UExpr<*>, val parameters: List<UExpr<*>>)

    private data class ResolvedEnvironment(val inputs: CallsConcreteInputs, val limitation: String?)
}

private class InputJournal(private val path: Path) {
    private val writer = Files.newBufferedWriter(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
    private var records = 0L

    fun append(record: String) {
        writer.appendLine(record)
        records++
    }

    fun flush() = writer.flush()

    fun finish(complete: Boolean): CallsClassInputJournalMetadata {
        writer.close()
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        val sha256 = formatCallsDigest(digest.digest())
        return CallsClassInputJournalMetadata(
            path = path.fileName.toString(),
            records = records,
            bytes = Files.size(path),
            sha256 = sha256,
            complete = complete,
        )
    }
}
