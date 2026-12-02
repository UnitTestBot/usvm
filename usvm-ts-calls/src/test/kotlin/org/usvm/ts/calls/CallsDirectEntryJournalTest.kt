package org.usvm.ts.calls

import org.jacodb.ets.utils.INSTANCE_INIT_METHOD_NAME
import org.jacodb.ets.utils.STATIC_INIT_METHOD_NAME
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

class CallsDirectEntryJournalTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `direct entries record original input calls and successful return only when enabled`() {
        val inputs = Files.createDirectory(directory.resolve("inputs"))
        val source = """
            export class DirectEntry {
                value = 7;

                static chooseTwice(adapter: any): number {
                    const first = adapter.choose(11);
                    if (first !== 7) throw first;

                    const second = adapter.choose(first);
                    if (second !== 5) throw second;
                    return 23;
                }

                static localReceiver(): number {
                    const local: any = {};
                    return local.choose(11);
                }
            }
        """.trimIndent()
        Files.writeString(inputs.resolve("DirectEntry.ts"), source)
        val case = CallsClassStartCase(
            classId = "direct-entry",
            identity = "fixture@DirectEntry",
            projectRevision = "a".repeat(40),
            sourceRoot = inputs.toString(),
            sourceFile = "DirectEntry.ts",
            className = "DirectEntry",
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
        )

        val ordinary = probe(manifest)
        val recorded = probe(manifest.copy(recordDirectEntryCalls = true))

        val defaultReturns = ordinary.filter { it.methodName == "chooseTwice" }
        assertTrue(defaultReturns.any { it.completion == CallsCoverageCompletion.RETURNED })
        val recordingDisabled = ordinary.all {
            it.directEntryFreshResidualCalls == null && it.predictedReturn == null && it.inputMethodCalls.isEmpty()
        }
        assertTrue(recordingDisabled)

        val initializerNames = setOf(INSTANCE_INIT_METHOD_NAME, STATIC_INIT_METHOD_NAME)
        val initializers = recorded.filter { it.methodName in initializerNames }
        assertTrue(initializers.isNotEmpty())
        assertTrue(initializers.all { it.directEntryFreshResidualCalls == null && it.predictedReturn == null })

        val choices = recorded.filter { it.methodName == "chooseTwice" }
        val completed = choices.filter {
            it.completion == CallsCoverageCompletion.RETURNED && it.inputMethodExtractionLimitation == null
        }
        assertTrue(completed.isNotEmpty())
        for (success in completed) {
            val receiver = assertNotNull(success.inputs.arguments.single().objectId)
            assertEquals(expected = 2, actual = success.directEntryFreshResidualCalls)
            assertEquals(listOf(receiver, receiver), success.inputMethodCalls.map { it.receiverObjectId })
            assertEquals(listOf("choose", "choose"), success.inputMethodCalls.map { it.methodName })
            val arguments = success.inputMethodCalls.map { it.arguments.single().primitive }
            val returns = success.inputMethodCalls.map { it.returnedValue.primitive }
            assertEquals(listOf(11.0, 7.0).map(JsConcreteValue::number), arguments)
            assertEquals(listOf(7.0, 5.0).map(JsConcreteValue::number), returns)
            assertEquals(JsConcreteValue.number(23.0), success.predictedReturn?.value?.primitive)
            assertNull(success.inputMethodExtractionLimitation)
            assertFalse(success.nativeReplayValidated)
        }

        val throws = choices.filter { it.completion == CallsCoverageCompletion.THREW }
        assertTrue(throws.isNotEmpty())
        assertTrue(throws.all { it.predictedReturn == null })

        val localReturns = recorded.filter {
            it.methodName == "localReceiver" && it.completion == CallsCoverageCompletion.RETURNED
        }
        assertTrue(localReturns.isNotEmpty())
        for (local in localReturns) {
            assertEquals(expected = 1, actual = local.directEntryFreshResidualCalls)
            assertTrue(local.inputMethodCalls.isEmpty())
            assertNotNull(local.inputMethodExtractionLimitation)
        }
    }

    private fun probe(manifest: CallsClassStartManifest): List<CallsClassInputCandidate> {
        val root = Files.createTempDirectory(directory, "probe-")
        val manifestPath = root.resolve("manifest.json")
        val output = root.resolve("output")
        Files.writeString(manifestPath, encodeClassStartManifest(manifest))

        runClassSymbolicProbe(listOf(manifestPath.toString(), manifest.classes.single().classId, output.toString()))

        val json = CallsExperimentJson.json
        val result = json.decodeFromString<CallsClassStartResult>(Files.readString(output.resolve("result.json")))
        assertFalse(result.engineFailed)
        val journal = assertNotNull(result.rawAnalysis?.inputCandidates)
        return Files.newBufferedReader(output.resolve(journal.path)).useLines { lines ->
            lines.map { json.decodeFromString<CallsClassInputCandidate>(it) }.toList()
        }
    }
}
