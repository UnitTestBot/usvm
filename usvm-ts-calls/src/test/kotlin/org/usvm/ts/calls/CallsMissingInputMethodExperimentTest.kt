package org.usvm.ts.calls

import org.jacodb.ets.model.EtsClassSignature
import org.jacodb.ets.model.EtsFileSignature
import org.junit.jupiter.api.io.TempDir
import org.usvm.ts.pbt.model.JsConcreteValue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class CallsMissingInputMethodExperimentTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `separates the original TypeError from an alternative return`() {
        val fixture = fixture("invoke")
        val expectedError = CallsExperimentJson.json.decodeFromString<CallsMissingInputMethodObservation>(
            """{"fields":["service","missing"],"errorMessage":"this.service.missing is not a function"}""",
        )

        val experiment = replayMissingInputMethod(expectedError) { execution ->
            replay(fixture, execution)
        }
        val ordinary = replay(fixture)

        assertEquals(CallsMissingInputMethodVerdict.RETURNED, experiment.verdict, experiment.toString())
        assertEquals("THREW", experiment.original.text("completion"))
        assertEquals(false, experiment.original.trace?.atCompletion?.installed)
        assertEquals(0, experiment.original.trace?.atCompletion?.calls)
        assertEquals("TypeError: this.service.missing is not a function", experiment.original.text("diagnostic"))
        val alternative = assertNotNull(experiment.alternative)
        val trace = assertNotNull(alternative.trace)
        assertEquals("RETURNED", alternative.text("completion"))
        val returned = CallsExperimentJson.json.decodeFromString<JsConcreteValue>(
            requireNotNull(alternative.text("returnValue")),
        )
        assertEquals(JsConcreteValue.number(7.0), returned)
        assertEquals(1, trace.atCompletion.ownerId)
        assertEquals(1, trace.atCompletion.ownerCalls)
        assertFalse(alternative.replay.nativeReplayValidated)
        assertFalse(alternative.replay.nativeCoverageAvailable)
        val originalReplay = experiment.original.replay
        val originalValues = assertNotNull(ordinary.observation).observation.values
        assertEquals(originalValues, originalReplay.observation?.observation?.values)
    }

    @Test
    fun `keeps the alternative absent when the observed error differs`() {
        val fixture = fixture("invoke")
        val executions = mutableListOf<CallsMissingInputMethodExecution>()

        val result = replayMissingInputMethod(observation("other")) { execution ->
            executions += execution
            replay(fixture, execution)
        }

        assertEquals(CallsMissingInputMethodVerdict.NO_MATCHING_ORIGINAL_ERROR, result.verdict)
        assertNull(result.alternative)
        assertEquals(listOf(CallsMissingInputMethodExecution(listOf("service", "other"), install = false)), executions)
    }

    @Test
    fun `records unhandled rejections after an alternative returns`() {
        val fixture = fixture("invokeWithRejection")

        val result = replayMissingInputMethod(observation("missing")) { execution ->
            replay(fixture, execution)
        }

        assertEquals(
            CallsMissingInputMethodVerdict.RETURNED_WITH_UNHANDLED_REJECTION,
            result.verdict,
            result.toString(),
        )
        val trace = assertNotNull(result.alternative?.trace)
        assertEquals(1, trace.atCompletion.ownerCalls)
        assertEquals(
            listOf(CallsMissingInputMethodRejection("Error", "later", handledWithinWindow = false)),
            trace.unhandledRejections,
        )
    }

    private fun observation(method: String) = CallsMissingInputMethodObservation(
        fields = listOf("service", method),
        errorMessage = "this.service.$method is not a function",
    )

    private fun replay(candidate: CallsClassInputCandidate, execution: CallsMissingInputMethodExecution? = null) =
        replayCallsSavedInput(
            sourceRoot = directory,
            sourceFile = sourceFile,
            targetSignature = signature,
            candidate = candidate,
            timeoutMillis = 15_000,
            missingMethod = execution,
        )

    private fun fixture(method: String): CallsClassInputCandidate {
        val source = """
            export class Fixture {
                service: any;
                alias: any;
                values: any[];
                invoke(): number {
                    if (this.service !== this.alias || 0 in this.values || !(1 in this.values)) throw Error("changed heap");
                    const result = this.service.missing();
                    return result === undefined ? 7 : -1;
                }
                invokeWithRejection(): number {
                    this.service.missing();
                    Promise.reject(new Error("later"));
                    return 7;
                }
            }
        """.trimIndent()
        Files.writeString(directory.resolve(sourceFile), source)
        val methodSignature = "Fixture::$method(): number"
        val service = CallsConcreteHeapValue(objectId = 1)
        val receiver = CallsConcreteHeapObject(
            id = 0,
            classSignature = signature,
            classSourceFile = sourceFile,
            className = "Fixture",
            fields = mapOf("service" to service, "alias" to service, "values" to CallsConcreteHeapValue(objectId = 2)),
        )
        val array = CallsConcreteHeapObject(
            id = 2,
            elements = listOf(null, CallsConcreteHeapValue(primitive = JsConcreteValue.Undefined)),
        )
        val heap = CallsConcreteHeap(
            receiver = CallsConcreteHeapValue(objectId = 0),
            arguments = emptyList(),
            objects = listOf(receiver, CallsConcreteHeapObject(id = 1, fields = emptyMap()), array),
        )
        return CallsClassInputCandidate(
            stateId = "fixture",
            entryMethod = methodSignature,
            currentMethod = methodSignature,
            statementIndex = 0,
            className = "Fixture",
            methodName = method,
            invocationKind = CallsClassInvocationKind.INSTANCE_METHOD,
            outcome = "RETURNED",
            profile = CallsExperimentProfile.EMPTY_FRESH,
            origin = CallsCoverageCandidateOrigin.TERMINATED,
            completion = CallsCoverageCompletion.RETURNED,
            suspensionReason = null,
            suspendedAtMachineStop = false,
            emittedAtMillis = 0,
            inputs = heap,
            environmentComplete = true,
            environmentLimitations = emptyList(),
        )
    }

    private companion object {
        const val sourceFile = "Fixture.ts"
        val signature = EtsClassSignature(
            name = "Fixture",
            file = EtsFileSignature(projectName = "missing-method", fileName = sourceFile),
        ).toString()
    }
}
