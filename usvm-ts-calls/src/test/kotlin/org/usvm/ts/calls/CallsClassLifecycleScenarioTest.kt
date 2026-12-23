package org.usvm.ts.calls

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CallsClassLifecycleScenarioTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `scenario calls a returned closure and a field on the constructed receiver`() {
        val source = """
            export class Target {
                static make(base: number) {
                    return function(this: undefined, input: number): number {
                        if (this !== undefined) throw 901;
                        return base + input;
                    };
                }

                constructor(public offset: number) {}

                field = function(this: Target, value: number): number {
                    return this.offset + value;
                };
            }
        """.trimIndent()
        val sourceBytes = source.toByteArray()
        val config = """
            {
                // The driver must be added without widening these roots.
                "compilerOptions": { "target": "ES2022", "types": [] },
                "files": ["Target.ts"],
            }
        """.trimIndent()
        val inputs = Files.createDirectory(directory.resolve("inputs"))
        Files.write(inputs.resolve("Target.ts"), sourceBytes)
        Files.writeString(inputs.resolve("tsconfig.json"), config)
        val original = CallsClassStartCase(
            classId = "target",
            identity = "fixture@Target",
            projectRevision = "a".repeat(40),
            sourceRoot = inputs.toString(),
            sourceFile = "Target.ts",
            className = "Target",
            inputSha256 = startupIrFiles(inputs),
        )
        val scenario = CallsClassLifecycleScenario(
            source = """
                import { Target } from './Target';

                export function exercise(): number {
                    const callback = Target.make(7);
                    const captured = callback(5);
                    if (captured !== 12) throw 902;

                    const target = new Target(11);
                    const value = target.field(captured);
                    if (value !== 23) throw 903;
                    return value;
                }
            """.trimIndent(),
            entryFunction = "exercise",
        )
        val changedDriver = scenario.copy(source = scenario.source.replace("make(7)", "make(8)"))
        assertNotEquals(
            startupIrFingerprint(original.copy(scenario = scenario)),
            startupIrFingerprint(original.copy(scenario = changedDriver)),
        )
        val baselineOutput = directory.resolve("baseline")
        val scenarioOutput = directory.resolve("with-scenario")

        val baseline = runProbe(case = original, output = baselineOutput)
        val exercised = runProbe(case = original.copy(scenario = scenario), output = scenarioOutput)

        assertNull(baseline.failureLog, baseline.diagnostic)
        assertNull(exercised.failureLog, exercised.diagnostic)
        assertFalse(baseline.engineFailed)
        assertFalse(exercised.engineFailed)
        assertContentEquals(sourceBytes, Files.readAllBytes(inputs.resolve("Target.ts")))
        assertContentEquals(sourceBytes, Files.readAllBytes(scenarioOutput.resolve("source/Target.ts")))
        assertEquals(config, Files.readString(inputs.resolve("tsconfig.json")))
        assertNull(baseline.scenarioEntryPoint)
        val entry = assertNotNull(exercised.scenarioEntryPoint)
        assertEquals(baseline.generatedInitialMethodCount + 1, exercised.generatedInitialMethodCount)

        val baselineRaw = assertNotNull(baseline.rawAnalysis)
        val exercisedRaw = assertNotNull(exercised.rawAnalysis)
        assertEquals(expected = 30_000L, actual = exercisedRaw.budgetMillis)
        assertEquals(baselineRaw.sourceMappedIrUniverse, exercisedRaw.sourceMappedIrUniverse)
        val added = exercisedRaw.sourceMappedIrEntered.toSet() - baselineRaw.sourceMappedIrEntered.toSet()
        val addedReturns = added.filter { it.nodeKind == "ReturnStatement" }
            .map { source.substring(it.startOffset, it.endOffset) }
        assertTrue("return base + input;" in addedReturns, addedReturns.toString())
        assertTrue("return this.offset + value;" in addedReturns, addedReturns.toString())

        val journal = assertNotNull(exercisedRaw.stateSnapshots)
        val snapshots = GZIPInputStream(Files.newInputStream(scenarioOutput.resolve(journal.path))).bufferedReader()
            .useLines { lines ->
                lines.map { CallsExperimentJson.json.decodeFromString<CallsClassRawStateSnapshot>(it) }
                    .filter { it.entryMethod == entry }
                    .toList()
            }
        assertEquals(expected = listOf("RETURNED"), actual = snapshots.map { it.outcome }, snapshots.toString())
    }

    @Test
    fun `driver cannot replace an existing application file`() {
        val existing = directory.resolve("__usvm_lifecycle_scenario.ts")
        val original = "export const applicationValue = 12"
        Files.writeString(existing, original)
        val scenario = CallsClassLifecycleScenario(
            source = "export function exercise() { return 2 }",
            entryFunction = "exercise",
        )

        assertFailsWith<java.nio.file.FileAlreadyExistsException> {
            prepareClassLifecycleScenario(scope = directory, scenario = scenario)
        }
        assertEquals(original, Files.readString(existing))
    }

    private fun runProbe(case: CallsClassStartCase, output: Path): CallsClassStartResult {
        val manifest = CallsClassStartManifest(
            toolRevision = CallsBuildIdentity.toolRevision,
            nativeFrontendRevision = CallsBuildIdentity.nativeFrontendRevision,
            ledgerSha256 = "b".repeat(64),
            expectedClassCount = 1,
            budgetMillis = 30_000,
            collectedStatesLimit = null,
            profile = CallsExperimentProfile.EMPTY_STOP,
            classes = listOf(case),
        )
        val path = directory.resolve("${output.fileName}.json")
        Files.writeString(path, encodeClassStartManifest(manifest))

        runClassSymbolicProbe(listOf(path.toString(), case.classId, output.toString()))

        return CallsExperimentJson.json.decodeFromString(Files.readString(output.resolve("result.json")))
    }
}
