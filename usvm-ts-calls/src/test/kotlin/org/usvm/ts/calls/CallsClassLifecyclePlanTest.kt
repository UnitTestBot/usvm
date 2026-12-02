package org.usvm.ts.calls

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir
import org.usvm.ts.pbt.model.JsConcreteValue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CallsClassLifecyclePlanTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `plan applies generation controls before running the symbolic search`() {
        val original = manifest()
        val enabled = directory.resolve("enabled")
        val disabled = directory.resolve("disabled")
        val noStateOrArray = original.copy(statefulMethodSequences = false, materializeArrayInputs = false)

        runClassLifecyclePlan(arguments(manifest = original, output = enabled))
        runClassLifecyclePlan(arguments(manifest = noStateOrArray, output = disabled))

        val enabledEntries = entryPoints(enabled)
        val disabledEntries = entryPoints(disabled)
        val added = enabledEntries - disabledEntries
        assertTrue(added.any { "::state.record.inspect(" in it }, added.toString())
        assertTrue(added.any { "::array.call.peek(" in it }, added.toString())
        assertTrue(enabledEntries.containsAll(disabledEntries))
        assertFalse(Files.exists(enabled.resolve("result.json")))
    }

    @Test
    fun `state sequence records use of a fresh opaque result`() {
        val manifest = manifest()
        val output = directory.resolve("probe")

        runClassSymbolicProbe(arguments(manifest = manifest, output = output))

        val journal = output.resolve("input-candidates.jsonl")
        val rows = Files.readAllLines(journal).map {
            CallsExperimentJson.json.decodeFromString<CallsClassInputCandidate>(it)
        }
        val sequence = rows.filter { "::state.record.inspect(" in it.entryMethod }
        val expected = JsConcreteValue.number(7.0)
        val candidate = assertNotNull(sequence.firstOrNull { it.predictedReturn?.value?.primitive == expected })
        assertEquals(expected = 1, actual = candidate.stateSequenceFreshResidualCalls)
    }

    private fun entryPoints(output: Path): Set<String> {
        val plan = CallsExperimentJson.json.parseToJsonElement(Files.readString(output.resolve("plan.json"))).jsonObject
        return plan.getValue("automaticEntryPoints").jsonArray.mapTo(mutableSetOf()) { it.jsonPrimitive.content }
    }

    private fun arguments(manifest: CallsClassStartManifest, output: Path): List<String> {
        val path = directory.resolve("${output.fileName}.json")
        Files.writeString(path, encodeClassStartManifest(manifest))
        return listOf(path.toString(), manifest.classes.single().classId, output.toString())
    }

    private fun manifest(): CallsClassStartManifest {
        val inputs = Files.createDirectory(directory.resolve("source"))
        val source = """
            declare class External { static opaque(): number; }
            export class Target {
                private value = 0;

                record(value: number): void { this.value = value; }
                version(): number { return 1; }
                inspect(): number {
                    const value = this.value;
                    if (value !== 7) return -1;
                    return External.opaque() === 19 ? value : -2;
                }
                peek(items: number[]): number { return items[0] ?? 0; }
            }
        """.trimIndent()
        Files.writeString(inputs.resolve("Target.ts"), source)
        val case = CallsClassStartCase(
            classId = "target",
            identity = "fixture@Target",
            projectRevision = "a".repeat(40),
            sourceRoot = inputs.toString(),
            sourceFile = "Target.ts",
            className = "Target",
            inputSha256 = startupIrFiles(inputs),
        )
        return CallsClassStartManifest(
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
    }
}
