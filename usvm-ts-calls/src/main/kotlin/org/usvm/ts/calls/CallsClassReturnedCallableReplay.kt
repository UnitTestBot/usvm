package org.usvm.ts.calls

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.usvm.ts.pbt.fastcheck.FastCheckRuntime
import org.usvm.ts.pbt.model.ConstantDomain
import org.usvm.ts.pbt.model.JsConcreteValue
import org.usvm.ts.pbt.model.PropertyInput
import org.usvm.ts.pbt.model.TypeScriptEntryPoint
import org.usvm.ts.pbt.model.encodeToUtf8SafeString
import java.nio.file.Files
import java.nio.file.Path
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat

@Serializable
internal enum class CallsReturnedCallableReplayPhase { CONSTRUCTOR, FACTORY, CALLABLE }

@Serializable
internal data class CallsReturnedCallableReplayResult(
    val classId: String,
    val stateId: String,
    val entryMethod: String,
    val scenario: CallsReturnedCallableScenario,
    val phase: CallsReturnedCallableReplayPhase,
    val completion: CallsCoverageCompletion,
    val symbolicCompletion: CallsCoverageCompletion?,
    val completionMatches: Boolean?,
    val returnedValue: JsConcreteValue?,
    val predictedValue: JsConcreteValue?,
    val returnValueMatches: Boolean?,
    /** A returned callable ran under Node and its representable result matched the symbolic prediction. */
    val nativeReplayValidated: Boolean,
    val generatedInputDouble: Boolean,
    val generatedInputDoubleValidated: Boolean,
    val recordedInputMethodCalls: Int,
    val consumedInputMethodCalls: Int,
    val inputTranscriptMatched: Boolean?,
    val inputTranscriptDiagnostic: String?,
    val inputMethodExtractionLimitation: String?,
    val returnExtractionLimitation: String?,
    val diagnostic: String?,
    val replayElapsedMillis: Long,
)

internal data class CallsClassGeneratedReplayEntry(
    val originalSourceFile: String,
    val source: String,
    val frozenInputs: Map<String, String>,
    val prototypeFiles: Set<String>,
    val observationFields: Set<String>,
)

@Serializable
private data class CallsReturnedCallableReplayInput(
    val heap: CallsConcreteHeap,
    val methodCalls: List<CallsConcreteInputMethodCall>,
)

internal fun replayClassLifecycle(args: List<String>) {
    val usesDouble = args.size == REQUIRED_REPLAY_ARGUMENTS + 1 && args.last() == "--generated-input-double"
    require(args.size == REQUIRED_REPLAY_ARGUMENTS || usesDouble) {
        "class-replay-lifecycle requires <manifest.json> <class-id> <probe-directory> <state-id> " +
            "[--generated-input-double]"
    }
    val result = replayReturnedCallableCandidate(
        manifestPath = Path.of(args[0]).toRealPath(),
        classId = args[1],
        probeDirectory = Path.of(args[2]).toRealPath(),
        stateId = args[3],
        generatedInputDouble = usesDouble,
    )
    System.out.appendLine(CallsExperimentJson.json.encodeToUtf8SafeString(result))
}

internal fun replayReturnedCallableCandidate(
    manifestPath: Path,
    classId: String,
    probeDirectory: Path,
    stateId: String,
    generatedInputDouble: Boolean = false,
): CallsReturnedCallableReplayResult {
    val json = CallsExperimentJson.json
    val manifestBytes = Files.readAllBytes(manifestPath)
    val manifest = json.decodeFromString<CallsClassStartManifest>(manifestBytes.toString(Charsets.UTF_8))
    val case = manifest.classes.single { it.classId == classId }
    val probe = json.decodeFromString<CallsClassStartResult>(Files.readString(probeDirectory.resolve("result.json")))
    val matchesProbe = probe.classId == classId && probe.identity == case.identity &&
        probe.manifestSha256 == callsArtifactSha256(manifestBytes)
    require(matchesProbe) { "Lifecycle probe identity differs from the frozen manifest" }
    val raw = requireNotNull(probe.rawAnalysis) { "Missing lifecycle probe analysis" }
    require(raw.profile == manifest.profile && raw.seed == manifest.seed) {
        "Lifecycle probe profile or seed differs from the frozen manifest"
    }
    val journal = requireNotNull(raw.inputCandidates) { "Missing lifecycle input journal" }
    val candidate = readLifecycleCandidate(directory = probeDirectory, journal = journal, stateId = stateId)
    require(candidate.entryMethod in probe.automaticEntryPoints && candidate.profile == manifest.profile) {
        "Selected candidate is outside the frozen automatic entries or profile"
    }
    case.verifyStartupAcquisition(manifestDirectory = manifestPath.toAbsolutePath().parent)
    val root = case.verifyInputs()

    return replayReturnedCallable(
        case = case,
        sourceRoot = root,
        candidate = candidate,
        timeoutMillis = manifest.budgetMillis,
        generatedInputDouble = generatedInputDouble,
    )
}

private fun readLifecycleCandidate(
    directory: Path,
    journal: CallsClassInputJournalMetadata,
    stateId: String,
): CallsClassInputCandidate {
    val supportedJournal = journal.complete && journal.path == "input-candidates.jsonl" &&
        journal.schemaVersion == 1 && journal.format == "JSONL"
    require(supportedJournal) { "Replay requires a complete input-candidates JSONL journal" }
    val path = directory.resolve(journal.path).toRealPath()
    require(path.parent == directory.toRealPath() && Files.size(path) == journal.bytes) {
        "Input journal path or size differs from its receipt"
    }
    val digest = MessageDigest.getInstance("SHA-256")
    val json = CallsExperimentJson.json
    var selected: CallsClassInputCandidate? = null
    var records = 0L
    DigestInputStream(Files.newInputStream(path), digest).bufferedReader().useLines { lines ->
        for (line in lines) {
            records++
            val row = json.parseToJsonElement(line).jsonObject
            if (row["stateId"]?.jsonPrimitive?.content != stateId) continue

            require(selected == null) { "More than one candidate for state $stateId" }
            selected = json.decodeFromString<CallsClassInputCandidate>(line)
        }
    }
    require(records == journal.records && HexFormat.of().formatHex(digest.digest()) == journal.sha256) {
        "Input journal content differs from its receipt"
    }
    return requireNotNull(selected) { "No input candidate for state $stateId" }
}

internal fun replayReturnedCallable(
    case: CallsClassStartCase,
    sourceRoot: Path,
    candidate: CallsClassInputCandidate,
    timeoutMillis: Long,
    generatedInputDouble: Boolean = false,
): CallsReturnedCallableReplayResult {
    val scenario = requireNotNull(candidate.returnedCallableScenario) {
        "Candidate has no returned-callable scenario identity"
    }
    require(scenario.invocationReached) { "Symbolic scenario did not enter the returned callable" }
    require(scenario.sourceFile == case.sourceFile && scenario.className == case.className) {
        "Factory owner differs from the frozen target class"
    }
    val replayInput = prepareReplayInput(candidate, scenario, generatedInputDouble)
    val replay = runReturnedCallableReplay(
        case = case,
        sourceRoot = sourceRoot,
        scenario = scenario,
        replayInput = replayInput,
        timeoutMillis = timeoutMillis,
    )
    return observeReturnedCallableReplay(
        classId = case.classId,
        candidate = candidate,
        scenario = scenario,
        replay = replay,
        generatedInputDouble = generatedInputDouble,
        methodCallCount = replayInput.methodCalls.size,
    )
}

private fun prepareReplayInput(
    candidate: CallsClassInputCandidate,
    scenario: CallsReturnedCallableScenario,
    generatedInputDouble: Boolean,
): CallsReturnedCallableReplayInput {
    val heap = candidate.inputs
    val hasUnrestoredBindings = !candidate.environmentComplete || heap.environmentFields.isNotEmpty()
    require(!hasUnrestoredBindings) { "Lifecycle replay cannot restore recorded static or module bindings" }
    val constructorCount = scenario.constructorArgumentCount
    val factoryCount = scenario.factoryArgumentCount
    val callableCount = scenario.callableArgumentCount
    val matchesPartitions = heap.receiver == null && constructorCount >= 0 && factoryCount >= 0 &&
        callableCount >= 0 && (!scenario.factoryIsStatic || constructorCount == 0) &&
        constructorCount.toLong() + factoryCount + callableCount == heap.arguments.size.toLong()
    require(matchesPartitions) { "Lifecycle argument partitions differ from the recorded caller heap" }
    val methodCalls = if (generatedInputDouble) {
        val nonemptyTrace = candidate.inputMethodCalls.isNotEmpty()
        val completeTrace = candidate.inputMethodExtractionLimitation == null && nonemptyTrace &&
            candidate.inputMethodCalls.size == scenario.freshResidualCallCount
        require(completeTrace) {
            candidate.inputMethodExtractionLimitation ?: "Generated input double needs a complete method transcript"
        }
        verifyInputMethodCalls(heap, candidate.inputMethodCalls)
        candidate.inputMethodCalls
    } else {
        emptyList()
    }

    return CallsReturnedCallableReplayInput(heap = heap, methodCalls = methodCalls)
}

private fun runReturnedCallableReplay(
    case: CallsClassStartCase,
    sourceRoot: Path,
    scenario: CallsReturnedCallableScenario,
    replayInput: CallsReturnedCallableReplayInput,
    timeoutMillis: Long,
): CallsClassReplayObservation {
    val modules = mutableMapOf(scenario.sourceFile to "targetModule")
    val prototypes = linkedMapOf<String, String>()
    for (node in replayInput.heap.objects) {
        val signature = node.classSignature
        if (signature == null) {
            require(node.classSourceFile == null && node.className == null) { "Incomplete prototype identity" }
            continue
        }

        val sourceFile = requireNotNull(node.classSourceFile) { "Concrete prototype has no source file" }
        val className = requireNotNull(node.className) { "Concrete prototype has no class name" }
        require(sourceFile in case.inputSha256) { "Concrete prototype source is not frozen: $sourceFile" }
        val module = modules.getOrPut(sourceFile) { "prototypeModule${modules.size}" }
        val reference = "requireClass($module, ${replayLiteral(className)}).prototype"
        val previous = prototypes.putIfAbsent(signature, reference)
        require(previous == null || previous == reference) { "Conflicting prototype for $signature" }
    }
    val encodedInput = JsConcreteValue.String(value = encodeCallsArtifact(replayInput))
    val input = PropertyInput(name = "encodedInput", domain = ConstantDomain(encodedInput))
    val function = CallsFunctionCase(
        functionId = "returned-callable-replay",
        sourceFile = RETURNED_CALLABLE_REPLAY_FILE,
        entryPoint = TypeScriptEntryPoint(
            module = RETURNED_CALLABLE_REPLAY_FILE,
            exportName = "replayReturnedCallable",
        ),
        inputs = listOf(input),
        targets = emptyList(),
    )
    val driver = CallsClassGeneratedReplayEntry(
        originalSourceFile = scenario.sourceFile,
        source = returnedCallableDriver(scenario = scenario, modules = modules, prototypes = prototypes),
        frozenInputs = case.inputSha256,
        prototypeFiles = modules.keys - scenario.sourceFile,
        observationFields = setOf(
            "phase",
            "completion",
            "returnPayload",
            "diagnostic",
            "consumedInputMethodCalls",
            "inputTranscriptMatched",
            "inputTranscriptDiagnostic",
        ),
    )

    return OriginalTypeScriptClassReplayer(
        sourceRoot = sourceRoot,
        function = function,
        observationFields = emptyMap(),
        generatedEntry = driver,
    ).use { it.replay(inputs = listOf(encodedInput), timeoutMillis = timeoutMillis) }
}

private fun observeReturnedCallableReplay(
    classId: String,
    candidate: CallsClassInputCandidate,
    scenario: CallsReturnedCallableScenario,
    replay: CallsClassReplayObservation,
    generatedInputDouble: Boolean,
    methodCallCount: Int,
): CallsReturnedCallableReplayResult {
    val predictedValue = candidate.predictedReturn?.asReplayPrediction()
    val observation = replay.observation
    check(observation.representable && observation.completion == CallsCoverageCompletion.RETURNED) {
        observation.diagnostic ?: "Native lifecycle replay produced no phase evidence"
    }
    val phase = CallsReturnedCallableReplayPhase.valueOf(observation.requiredText("phase"))
    val completion = CallsCoverageCompletion.valueOf(observation.requiredText("completion"))
    val returnPayload = observation.optionalText("returnPayload")
    val returnedValue = returnPayload?.let { CallsExperimentJson.json.decodeFromString<JsConcreteValue>(it) }
    val consumedCalls = observation.requiredText("consumedInputMethodCalls").toInt()
    val transcriptMatched = observation.optionalText("inputTranscriptMatched")?.toBooleanStrict()
    val transcriptDiagnostic = observation.optionalText("inputTranscriptDiagnostic")
    val symbolicCompletion = candidate.completion
    val replayedAllResiduals = if (generatedInputDouble) {
        transcriptMatched == true && consumedCalls == methodCallCount
    } else {
        scenario.freshResidualCallCount == 0
    }
    val completionMatches = symbolicCompletion?.let {
        phase == CallsReturnedCallableReplayPhase.CALLABLE && it == completion
    }
    val comparesReturnValue = replayedAllResiduals && completionMatches == true &&
        completion == CallsCoverageCompletion.RETURNED
    val returnValueMatches = when {
        !comparesReturnValue -> null
        returnedValue != null && predictedValue != null -> returnedValue == predictedValue
        else -> null
    }
    return CallsReturnedCallableReplayResult(
        classId = classId,
        stateId = candidate.stateId,
        entryMethod = candidate.entryMethod,
        scenario = scenario,
        phase = phase,
        completion = completion,
        symbolicCompletion = symbolicCompletion,
        completionMatches = completionMatches,
        returnedValue = returnedValue,
        predictedValue = predictedValue,
        returnValueMatches = returnValueMatches,
        nativeReplayValidated = !generatedInputDouble && returnValueMatches == true,
        generatedInputDouble = generatedInputDouble,
        generatedInputDoubleValidated = generatedInputDouble && returnValueMatches == true,
        recordedInputMethodCalls = candidate.inputMethodCalls.size,
        consumedInputMethodCalls = consumedCalls,
        inputTranscriptMatched = transcriptMatched,
        inputTranscriptDiagnostic = transcriptDiagnostic,
        inputMethodExtractionLimitation = candidate.inputMethodExtractionLimitation,
        returnExtractionLimitation = candidate.returnExtractionLimitation,
        diagnostic = observation.optionalText("diagnostic"),
        replayElapsedMillis = replay.replayElapsedMillis,
    )
}

private fun verifyInputMethodCalls(heap: CallsConcreteHeap, calls: List<CallsConcreteInputMethodCall>) {
    val nodes = heap.objects.associateBy { it.id }
    require(nodes.size == heap.objects.size) { "Duplicate input heap object ID" }
    val reachable = mutableSetOf<Int>()
    val pending = ArrayDeque(heap.arguments.mapNotNull { it.objectId })
    while (pending.isNotEmpty()) {
        val id = pending.removeFirst()
        if (!reachable.add(id)) continue

        val node = requireNotNull(nodes[id]) { "Missing input heap object $id" }
        val values = node.elements ?: node.fields.orEmpty().values
        values.mapNotNullTo(pending) { it.objectId }
    }
    for (call in calls) {
        val receiver = nodes[call.receiverObjectId]
        val isReachablePlainObject = receiver?.fields != null && receiver.classSignature == null &&
            call.receiverObjectId in reachable
        require(isReachablePlainObject) { "Generated input double receiver is not a reachable plain input object" }
        val name = call.methodName
        require(name.isNotBlank() && name !in setOf("__proto__", "constructor", "prototype")) {
            "Generated input double cannot install an unsafe method name"
        }
        require(name !in requireNotNull(receiver?.fields)) {
            "Generated input double cannot replace an own input member: $name"
        }
        val references = (call.arguments + call.returnedValue).mapNotNull { it.objectId }
        require(references.all { it in reachable }) { "Input method transcript refers outside the original heap" }
    }
}

private fun CallsClassObservation.requiredText(name: String): String =
    requireNotNull(optionalText(name)) { "Missing native replay value $name" }

private fun CallsClassObservation.optionalText(name: String): String? = when (val field = values.getValue(name)) {
    JsConcreteValue.Undefined -> null
    is JsConcreteValue.String -> field.value
    else -> error("Invalid native replay value $name")
}

private fun CallsConcreteReturnedValue.asReplayPrediction(): JsConcreteValue? {
    val nodes = objects.associateBy { it.id }
    if (nodes.size != objects.size) return null

    val seen = mutableSetOf<Int>()
    fun resolve(slot: CallsConcreteHeapValue): JsConcreteValue? {
        val primitive = slot.primitive
        if (primitive != null) return primitive

        val id = slot.objectId ?: return null
        val node = nodes[id] ?: return null
        if (!seen.add(node.id) || node.classSignature != null) return null

        val elements = node.elements
        if (elements != null) {
            val values = elements.map { resolve(it) ?: return null }
            return JsConcreteValue.Array(values)
        }
        val fields = linkedMapOf<String, JsConcreteValue>()
        for ((name, field) in node.fields.orEmpty()) {
            if (name in setOf("__proto__", "constructor", "prototype")) return null

            fields[name] = resolve(field) ?: return null
        }
        return JsConcreteValue.Object(fields)
    }

    val result = resolve(value) ?: return null
    return result.takeIf { seen.size == nodes.size }
}

private fun returnedCallableDriver(
    scenario: CallsReturnedCallableScenario,
    modules: Map<String, String>,
    prototypes: Map<String, String>,
): String {
    val imports = modules.entries.joinToString("\n") { (path, name) ->
        "import * as $name from ${replayLiteral("./$path")};"
    }
    val valueCodec = replayLiteral(FastCheckRuntime.concreteValueModule().toUri().toString())
    val protocolJson = replayLiteral(FastCheckRuntime.protocolJsonModule().toUri().toString())
    val classKey = replayLiteral(scenario.className)
    val factoryKey = replayLiteral(scenario.factoryMethod)
    val factoryStart = scenario.constructorArgumentCount
    val callableStart = factoryStart + scenario.factoryArgumentCount
    val prototypeEntries = prototypes.entries.joinToString { (key, expression) ->
        "[${replayLiteral(key)}, $expression]"
    }
    val ownerPreparation = if (scenario.factoryIsStatic) {
        "const owner = target;"
    } else {
        """
        let owner: any;
        try {
          owner = Reflect.construct(target, args.slice(0, $factoryStart));
        } catch (error) {
          return observed(threw('CONSTRUCTOR', error));
        }
        """.trimIndent()
    }

    return """
        $imports
        import { decodeJsValue, encodeJsValue } from $valueCodec;
        import { stringifyProtocolJson } from $protocolJson;

        ${callsConcreteHeapRestoreSource()}
        ${callsInputMethodDoubleSource()}

        function requireClass(module: any, name: string): any {
          const value = module[name];
          const prototype = typeof value === 'function' && Object.getOwnPropertyDescriptor(value, 'prototype');
          if (!prototype || typeof prototype.value !== 'object' || prototype.value === null || value.name !== name) {
            throw new Error('Original class export is unavailable: ' + name);
          }
          return value;
        }

        function threw(phase: string, error: unknown) {
          const diagnostic = error instanceof Error ? error.name + ': ' + error.message : 'Thrown ' + typeof error;
          return { phase, completion: 'THREW', returnPayload: undefined, diagnostic };
        }

        export function replayReturnedCallable(encodedInput: string) {
          const target = requireClass(targetModule, $classKey);
          const prototypes = new Map<string, object>([$prototypeEntries]);
          const input = JSON.parse(encodedInput);
          const restored = restoreCallsConcreteHeap(input.heap, prototypes, decodeJsValue);
          const args = restored.arguments;
          const transcript = input.methodCalls.length === 0 ? undefined :
            installCallsInputMethodDouble(input.methodCalls, restored);
          function observed(result: object) {
            const evidence = transcript?.();
            return { ...result,
              consumedInputMethodCalls: String(evidence?.consumedInputMethodCalls ?? 0),
              inputTranscriptMatched: evidence === undefined ? undefined : String(evidence.inputTranscriptMatched),
              inputTranscriptDiagnostic: evidence?.inputTranscriptDiagnostic };
          }
          $ownerPreparation

          let callback: unknown;
          try {
            callback = Reflect.apply(owner[$factoryKey], owner, args.slice($factoryStart, $callableStart));
          } catch (error) {
            return observed(threw('FACTORY', error));
          }
          if (typeof callback !== 'function') {
            return observed({ phase: 'FACTORY', completion: 'RETURNED', returnPayload: undefined,
                              diagnostic: 'Factory did not return a callable' });
          }

          let value: unknown;
          try {
            value = Reflect.apply(callback, undefined, args.slice($callableStart));
          } catch (error) {
            return observed(threw('CALLABLE', error));
          }

          let returnPayload: string | undefined;
          try {
            returnPayload = stringifyProtocolJson(encodeJsValue(value));
          } catch {
            // The observation protocol cannot encode every JavaScript value.
          }
          const diagnostic = returnPayload !== undefined ? undefined : 'Unrepresentable return value';
          return observed({ phase: 'CALLABLE', completion: 'RETURNED', returnPayload, diagnostic });
        }
    """.trimIndent() + "\n"
}

private fun replayLiteral(value: String): String = CallsExperimentJson.json.encodeToUtf8SafeString(value)

private const val RETURNED_CALLABLE_REPLAY_FILE = ".usvm-returned-callable-replay.ts"

private const val REQUIRED_REPLAY_ARGUMENTS = 4
