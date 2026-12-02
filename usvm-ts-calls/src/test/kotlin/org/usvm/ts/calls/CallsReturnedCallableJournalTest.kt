package org.usvm.ts.calls

import org.junit.jupiter.api.io.TempDir
import org.usvm.ts.pbt.model.JsConcreteValue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CallsReturnedCallableJournalTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `generated input partitions replay the factory capture and detached call exactly`() {
        val source = """
            export class JournalFactory {
                constructor(private readonly seed: number) {}

                create(delta: number) {
                    if (this.seed !== 7 || delta !== 5) return undefined;
                    return (input: number) => {
                        if (input !== 11) throw input;
                        return { answer: this.seed + delta + input };
                    };
                }
            }
        """.trimIndent()
        val probe = probe(source, factoryMethod = "create")

        val candidates = probe.candidates
        val beforeCall = candidates.filter { it.returnedCallableScenario?.invocationReached == false }
        assertTrue(beforeCall.isNotEmpty())
        val beforeCallHasNoEvidence = beforeCall.all {
            it.predictedReturn == null && it.returnedCallableScenario?.callableTargetMethod == null
        }
        assertTrue(beforeCallHasNoEvidence)

        val candidate = candidates.single {
            it.completion == CallsCoverageCompletion.RETURNED && it.returnedCallableScenario?.invocationReached == true
        }
        val scenario = assertNotNull(candidate.returnedCallableScenario)
        assertEquals("JournalFactory.ts", scenario.sourceFile)
        assertEquals("JournalFactory", scenario.className)
        assertFalse(scenario.factoryIsStatic)
        assertEquals(expected = 1, actual = scenario.constructorArgumentCount)
        assertEquals(expected = 1, actual = scenario.factoryArgumentCount)
        assertEquals(expected = 1, actual = scenario.callableArgumentCount)
        assertNotNull(scenario.callableTargetMethod)
        assertEquals(expected = 0, actual = scenario.freshResidualCallCount)
        val arguments = candidate.inputs.arguments.map { it.primitive }
        val expectedArguments = listOf(7.0, 5.0, 11.0).map { JsConcreteValue.number(it) }
        assertEquals(expectedArguments, arguments)
        assertNull(candidate.returnExtractionLimitation)

        val replay = probe.replay(candidate)

        assertEquals(CallsReturnedCallableReplayPhase.CALLABLE, replay.phase)
        assertEquals(CallsCoverageCompletion.RETURNED, replay.completion)
        val expected = JsConcreteValue.Object(mapOf("answer" to JsConcreteValue.number(23.0)))
        assertEquals(expected, replay.predictedValue)
        assertEquals(expected, replay.returnedValue)
        assertEquals(expected = true, actual = replay.returnValueMatches)
    }

    @Test
    fun `generated input method transcript drives the original detached callable`() {
        val source = """
            export class JournalFactory {
                static create(adapter: any): (input: number) => { answer: number } {
                    return (input: number) => {
                        if (input !== 11) throw input;
                        const first = adapter.choose(input);
                        if (first !== 7) throw first;
                        const second = adapter.choose(first);
                        if (second !== 5) throw second;
                        return { answer: input + first + second };
                    };
                }
            }
        """.trimIndent()
        val probe = probe(source, factoryMethod = "create")

        val completed = probe.candidates.filter {
            it.completion == CallsCoverageCompletion.RETURNED && it.returnedCallableScenario?.invocationReached == true
        }
        val candidate = assertNotNull(
            completed.firstOrNull { it.inputMethodCalls.size == 2 },
            message = "No complete two-call transcript: ${completed.map { it.inputMethodExtractionLimitation }}",
        )
        val scenario = assertNotNull(candidate.returnedCallableScenario)
        assertEquals(expected = 2, actual = scenario.freshResidualCallCount)
        assertNull(candidate.inputMethodExtractionLimitation)
        val adapter = candidate.inputs.arguments.first()
        val receiver = assertNotNull(adapter.objectId)
        assertEquals(listOf(receiver, receiver), candidate.inputMethodCalls.map { it.receiverObjectId })
        assertEquals(listOf("choose", "choose"), candidate.inputMethodCalls.map { it.methodName })
        val expectedArguments = listOf(11.0, 7.0).map { JsConcreteValue.number(it) }
        assertEquals(expectedArguments, candidate.inputMethodCalls.map { it.arguments.single().primitive })
        val expectedReturns = listOf(7.0, 5.0).map { JsConcreteValue.number(it) }
        assertEquals(expectedReturns, candidate.inputMethodCalls.map { it.returnedValue.primitive })

        val plain = probe.replay(candidate)
        val withDouble = probe.replay(candidate, generatedInputDouble = true)

        assertEquals(CallsReturnedCallableReplayPhase.CALLABLE, plain.phase)
        assertEquals(CallsCoverageCompletion.THREW, plain.completion)
        assertFalse(plain.nativeReplayValidated)
        assertEquals(CallsReturnedCallableReplayPhase.CALLABLE, withDouble.phase)
        assertEquals(CallsCoverageCompletion.RETURNED, withDouble.completion)
        val expected = JsConcreteValue.Object(mapOf("answer" to JsConcreteValue.number(23.0)))
        assertEquals(expected, withDouble.predictedValue)
        assertEquals(expected, withDouble.returnedValue)
        assertEquals(expected = 2, actual = withDouble.consumedInputMethodCalls)
        assertEquals(expected = true, actual = withDouble.inputTranscriptMatched)
        assertTrue(withDouble.generatedInputDoubleValidated)
        assertFalse(withDouble.nativeReplayValidated)
    }

    private fun probe(source: String, factoryMethod: String): LifecycleProbe {
        val inputs = Files.createDirectory(directory.resolve("inputs"))
        Files.writeString(inputs.resolve("JournalFactory.ts"), source)
        val case = CallsClassStartCase(
            classId = "journal-factory",
            identity = "fixture@JournalFactory",
            projectRevision = "a".repeat(40),
            sourceRoot = inputs.toString(),
            sourceFile = "JournalFactory.ts",
            className = "JournalFactory",
            inputSha256 = startupIrFiles(inputs),
        )
        val manifest = CallsClassStartManifest(
            toolRevision = CallsBuildIdentity.toolRevision,
            nativeFrontendRevision = CallsBuildIdentity.nativeFrontendRevision,
            ledgerSha256 = "b".repeat(64),
            expectedClassCount = 1,
            budgetMillis = 30_000L,
            collectedStatesLimit = null,
            profile = CallsExperimentProfile.EMPTY_FRESH,
            classes = listOf(case),
            automaticLifecycles = true,
        )
        val manifestPath = directory.resolve("manifest.json")
        Files.writeString(manifestPath, encodeClassStartManifest(manifest))
        val probeDirectory = directory.resolve("probe")

        runClassSymbolicProbe(listOf(manifestPath.toString(), case.classId, probeDirectory.toString()))

        val json = CallsExperimentJson.json
        val resultPath = probeDirectory.resolve("result.json")
        val result = json.decodeFromString<CallsClassStartResult>(Files.readString(resultPath))
        assertFalse(result.engineFailed)
        val journal = assertNotNull(result.rawAnalysis?.inputCandidates)
        val candidates = Files.newBufferedReader(probeDirectory.resolve(journal.path)).useLines { lines ->
            lines.map { json.decodeFromString<CallsClassInputCandidate>(it) }
                .filter { it.returnedCallableScenario?.factoryMethod == factoryMethod }
                .toList()
        }
        return LifecycleProbe(manifestPath, case.classId, probeDirectory, candidates)
    }

    private data class LifecycleProbe(
        val manifestPath: Path,
        val classId: String,
        val probeDirectory: Path,
        val candidates: List<CallsClassInputCandidate>,
    ) {
        fun replay(
            candidate: CallsClassInputCandidate,
            generatedInputDouble: Boolean = false,
        ): CallsReturnedCallableReplayResult =
            replayReturnedCallableCandidate(
                manifestPath = manifestPath,
                classId = classId,
                probeDirectory = probeDirectory,
                stateId = candidate.stateId,
                generatedInputDouble = generatedInputDouble,
            )
    }
}
