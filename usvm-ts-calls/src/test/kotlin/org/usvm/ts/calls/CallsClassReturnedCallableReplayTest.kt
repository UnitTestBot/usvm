package org.usvm.ts.calls

import org.junit.jupiter.api.io.TempDir
import org.usvm.ts.pbt.model.JsConcreteValue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CallsClassReturnedCallableReplayTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `native caller preserves aliases and the exact exported argument prototype`() {
        val case = sourceCase(
            """
                export class Input {
                    constructor(public score: number) {}
                    get adjusted() { return this.score + 2; }
                }

                export class Target {
                    constructor(private readonly bias: number) {}

                    make(input: Input) {
                        input.score++;
                        const bias = this.bias;
                        return function(this: undefined, other: Input) {
                            if (this !== undefined || other !== input || !(other instanceof Input)) {
                                throw new Error('Receiver or caller heap identity changed');
                            }
                            return bias + other.adjusted;
                        };
                    }
                }
            """.trimIndent(),
        )
        val handle = CallsConcreteHeapValue(objectId = 0)
        val heap = CallsConcreteHeap(
            receiver = null,
            arguments = listOf(number(7.0), handle, handle),
            objects = listOf(
                CallsConcreteHeapObject(
                    id = 0,
                    classSignature = "@fixture/Target.ts: Input",
                    classSourceFile = "Target.ts",
                    className = "Input",
                    fields = mapOf("score" to number(11.0)),
                ),
            ),
        )
        val candidate = candidate(
            heap,
            isStatic = false,
            predicted = number(21.0),
        )

        val replay = replayReturnedCallable(case, directory, candidate, timeoutMillis = 10_000)

        assertEquals(CallsReturnedCallableReplayPhase.CALLABLE, replay.phase)
        assertEquals(CallsCoverageCompletion.RETURNED, replay.completion)
        assertEquals(JsConcreteValue.number(21.0), replay.returnedValue)
        assertEquals(true, replay.returnValueMatches)
        assertTrue(replay.nativeReplayValidated)
    }

    @Test
    fun `native closure exception is retained as a callable mismatch`() {
        val case = sourceCase(
            """
                export class Target {
                    static make(base: number) {
                        return (arg: number): number => {
                            throw new TypeError('missing adapter ' + (base + arg));
                        };
                    }
                }
            """.trimIndent(),
        )
        val heap = CallsConcreteHeap(
            receiver = null,
            arguments = listOf(number(1.0), number(2.0)),
            objects = emptyList(),
        )
        val candidate = candidate(heap, isStatic = true, predicted = number(3.0))

        val replay = replayReturnedCallable(case, directory, candidate, timeoutMillis = 10_000)

        assertEquals(CallsReturnedCallableReplayPhase.CALLABLE, replay.phase)
        assertEquals(CallsCoverageCompletion.THREW, replay.completion)
        assertEquals(expected = false, actual = replay.completionMatches)
        assertEquals("TypeError: missing adapter 3", replay.diagnostic)
        assertNull(replay.returnedValue)
        assertFalse(replay.nativeReplayValidated)
    }

    @Test
    fun `generated methods preserve aliases and require the whole ordered transcript`() {
        val case = sourceCase(
            """
                export class Target {
                    static make(adapter: { deserialize(input: object): object; serialize(input: object): number }) {
                        return (input: object): number => {
                            const result = adapter.deserialize(input);
                            if (result !== input) throw new Error('Restored argument alias changed');
                            return adapter.serialize(result);
                        };
                    }
                }
            """.trimIndent(),
        )
        val input = CallsConcreteHeapValue(objectId = 1)
        val heap = CallsConcreteHeap(
            receiver = null,
            arguments = listOf(CallsConcreteHeapValue(objectId = 0), input),
            objects = listOf(
                CallsConcreteHeapObject(id = 0, fields = emptyMap()),
                CallsConcreteHeapObject(id = 1, fields = emptyMap()),
            ),
        )
        val calls = listOf(
            CallsConcreteInputMethodCall(
                receiverObjectId = 0,
                methodName = "deserialize",
                arguments = listOf(input),
                returnedValue = input,
            ),
            CallsConcreteInputMethodCall(
                receiverObjectId = 0,
                methodName = "serialize",
                arguments = listOf(input),
                returnedValue = number(17.0),
            ),
        )
        val base = candidate(heap, isStatic = true, predicted = number(17.0))
        val scenario = requireNotNull(base.returnedCallableScenario).copy(freshResidualCallCount = calls.size)
        val candidate = base.copy(returnedCallableScenario = scenario, inputMethodCalls = calls)

        val plain = replayReturnedCallable(case, directory, candidate, timeoutMillis = 10_000)
        val replay = replayReturnedCallable(
            case = case,
            sourceRoot = directory,
            candidate = candidate,
            timeoutMillis = 10_000,
            generatedInputDouble = true,
        )
        val reordered = replayReturnedCallable(
            case = case,
            sourceRoot = directory,
            candidate = candidate.copy(inputMethodCalls = calls.reversed()),
            timeoutMillis = 10_000,
            generatedInputDouble = true,
        )
        val extended = candidate.copy(
            returnedCallableScenario = scenario.copy(freshResidualCallCount = calls.size + 1),
            inputMethodCalls = calls + calls.last(),
        )
        val unconsumed = replayReturnedCallable(
            case = case,
            sourceRoot = directory,
            candidate = extended,
            timeoutMillis = 10_000,
            generatedInputDouble = true,
        )

        assertEquals(CallsCoverageCompletion.THREW, plain.completion)
        assertFalse(plain.nativeReplayValidated)
        assertEquals(JsConcreteValue.number(17.0), replay.returnedValue)
        assertEquals(calls.size, replay.consumedInputMethodCalls)
        assertEquals(true, replay.inputTranscriptMatched)
        assertTrue(replay.generatedInputDoubleValidated)
        assertFalse(replay.nativeReplayValidated)
        assertEquals(false, reordered.inputTranscriptMatched)
        assertFalse(reordered.generatedInputDoubleValidated)
        assertEquals(JsConcreteValue.number(17.0), unconsumed.returnedValue)
        assertEquals(false, unconsumed.inputTranscriptMatched)
        assertFalse(unconsumed.generatedInputDoubleValidated)

        val receiverWithMethod = heap.objects.first().copy(fields = mapOf("deserialize" to number(0.0)))
        val hasOwnMethod = candidate.copy(inputs = heap.copy(objects = listOf(receiverWithMethod, heap.objects.last())))

        val rejection = assertFailsWith<IllegalArgumentException> {
            replayReturnedCallable(case, directory, hasOwnMethod, timeoutMillis = 10_000, generatedInputDouble = true)
        }
        assertTrue(requireNotNull(rejection.message).contains("cannot replace an own input member"))
    }

    private fun sourceCase(contents: String): CallsClassStartCase {
        Files.writeString(directory.resolve("Target.ts"), contents)
        return CallsClassStartCase(
            classId = "target",
            identity = "fixture@Target",
            projectRevision = "a".repeat(40),
            sourceRoot = directory.toString(),
            sourceFile = "Target.ts",
            className = "Target",
            inputSha256 = startupIrFiles(directory),
        )
    }

    private fun candidate(
        inputs: CallsConcreteHeap,
        isStatic: Boolean,
        predicted: CallsConcreteHeapValue,
    ): CallsClassInputCandidate = CallsClassInputCandidate(
        stateId = "1",
        entryMethod = "%Lifecycle\$Target::return.make",
        currentMethod = "%Lifecycle\$Target::return.make",
        statementIndex = 0,
        className = "%Lifecycle\$Target",
        methodName = "return.make",
        invocationKind = CallsClassInvocationKind.STATIC_METHOD,
        outcome = "RETURNED",
        profile = CallsExperimentProfile.EMPTY_STOP,
        origin = CallsCoverageCandidateOrigin.TERMINATED,
        completion = CallsCoverageCompletion.RETURNED,
        suspensionReason = null,
        suspendedAtMachineStop = false,
        emittedAtMillis = 0,
        inputs = inputs,
        environmentComplete = true,
        environmentLimitations = emptyList(),
        returnedCallableScenario = CallsReturnedCallableScenario(
            sourceFile = "Target.ts",
            className = "Target",
            factoryMethod = "make",
            factorySignature = "Target::make",
            factoryIsStatic = isStatic,
            constructorArgumentCount = if (isStatic) 0 else 1,
            factoryArgumentCount = 1,
            callableArgumentCount = 1,
            invocationReached = true,
            callableTargetMethod = "Target::callback",
            freshResidualCallCount = 0,
        ),
        predictedReturn = CallsConcreteReturnedValue(value = predicted, objects = emptyList()),
    )

    private fun number(value: Double) = CallsConcreteHeapValue(primitive = JsConcreteValue.number(value))
}
