package org.usvm.ts.pbt.cli

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.usvm.ts.pbt.backend.PropertyRunConfiguration
import org.usvm.ts.pbt.backend.WitnessReplayStatus
import org.usvm.ts.pbt.campaign.PropertyCampaignArtifact
import org.usvm.ts.pbt.campaign.PropertyCampaignMode
import org.usvm.ts.pbt.inference.ScalarObservationPair
import org.usvm.ts.pbt.manifest.PropertyManifestJson
import org.usvm.ts.pbt.model.IntegerDomain
import org.usvm.ts.pbt.model.PropertyAssertion
import org.usvm.ts.pbt.model.PropertyDefinition
import org.usvm.ts.pbt.model.PropertyId
import org.usvm.ts.pbt.model.PropertyInput
import org.usvm.ts.pbt.model.PropertyOperand
import org.usvm.ts.pbt.model.PropertySourcePoint
import org.usvm.ts.pbt.model.TypeScriptEntryPoint
import org.usvm.ts.pbt.model.encodeToUtf8SafeString
import org.usvm.ts.pbt.observation.ObservationPointKind
import org.usvm.ts.pbt.observation.PropertyObservationPoint
import org.usvm.ts.pbt.testResourcesRoot
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CampaignFileCliTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `frozen file invokes the public symbolic campaign without a registry`() {
        val request = request(mode = PropertyCampaignMode.SYMBOLIC_ONLY).copy(completedInputLimit = 3)
        val path = directory.resolve("request.json")
        val destination = directory.resolve("artifact.json")
        Files.writeString(path, PropertyManifestJson.json.encodeToUtf8SafeString(request))
        val output = StringBuilder()
        val errors = StringBuilder()

        val exit = runCampaignFile(arrayOf(path.toString(), destination.toString()), output, errors)
        val artifact = PropertyCampaignArtifact.read(destination)

        assertEquals(0, exit)
        assertEquals("", errors.toString())
        assertEquals(Files.readString(destination), output.toString().trim())
        assertEquals(37, artifact.configuration.seed)
        assertEquals(PropertyCampaignMode.SYMBOLIC_ONLY, artifact.result.mode)
        assertFalse(artifact.shrinkWitness)
        assertTrue(artifact.result.symbolicInputReplays.isNotEmpty())
    }

    @Test
    fun `file controls reject invalid capture before running or creating an artifact`() {
        val request = request(mode = PropertyCampaignMode.PBT_ONLY).copy(completedInputLimit = 1)
        val path = directory.resolve("request.json")
        val destination = directory.resolve("artifact.json")
        Files.writeString(path, PropertyManifestJson.json.encodeToUtf8SafeString(request))
        val output = StringBuilder()
        val errors = StringBuilder()

        val exit = runCampaignFile(arrayOf(path.toString(), destination.toString()), output, errors)

        assertEquals(2, exit)
        assertEquals("", output.toString())
        assertTrue(errors.contains("symbolic campaign"))
        assertFalse(Files.exists(destination))
    }

    @Test
    fun `file entry relation captures original inputs and confirms a refutation`() {
        val request = entryRelationRequest()
        val path = directory.resolve("request.json")
        val destination = directory.resolve("artifact.json")
        Files.writeString(path, PropertyManifestJson.json.encodeToUtf8SafeString(request))
        val errors = StringBuilder()

        val exit = runCampaignFile(arrayOf(path.toString(), destination.toString()), StringBuilder(), errors)
        val artifact = PropertyCampaignArtifact.read(destination)

        assertEquals(0, exit)
        assertEquals("", errors.toString())
        val trace = assertNotNull(artifact.result.relationGuidance)
        assertTrue(trace.attempts.any { it.confirmation?.status == WitnessReplayStatus.CONFIRMED_HYPOTHESIS_REFUTATION })
        val controls = assertNotNull(artifact.relationGuidanceControls)
        assertEquals(assertNotNull(request.entryRelationGuidance).pairs, controls.pairs)
        assertFalse(controls.compilerRetained)
    }

    @Test
    fun `file entry relations reject non-entry and undeclared points before running`() {
        val request = entryRelationRequest()
        val guidance = assertNotNull(request.entryRelationGuidance)
        val pair = guidance.pairs.single()
        val invalidPoints = mapOf(
            pair.right.copy(kind = ObservationPointKind.INTERMEDIATE) to "only original predicate entry arguments",
            pair.right.copy(inputIndex = 2) to "only original predicate entry arguments",
            pair.right.copy(operandId = "undeclared") to "must match declared assertion operands and call sites",
            pair.right.copy(id = pair.left.id) to "observation IDs must be unique",
        )

        for ((point, diagnostic) in invalidPoints) {
            val invalid = request.copy(entryRelationGuidance = guidance.copy(pairs = listOf(pair.copy(right = point))))
            val path = directory.resolve("invalid.json")
            val destination = directory.resolve("no-artifact.json")
            Files.writeString(path, PropertyManifestJson.json.encodeToUtf8SafeString(invalid))
            val output = StringBuilder()
            val errors = StringBuilder()

            val exit = runCampaignFile(arrayOf(path.toString(), destination.toString()), output, errors)

            assertEquals(2, exit)
            assertEquals("", output.toString())
            assertTrue(errors.contains(diagnostic), errors.toString())
            assertFalse(Files.exists(destination))
        }
    }

    private fun entryRelationRequest(): CampaignFileRequest {
        val module = "entry.ts"
        Files.writeString(
            directory.resolve(module),
            "export function holds(a: number, b: number): boolean { return a === a; }",
        )
        val call = PropertySourcePoint(module = module, line = 1, column = 1)
        val left = PropertyObservationPoint(
            id = "left",
            assertionId = "original",
            operandId = "left",
            source = call,
            callSite = call,
            kind = ObservationPointKind.ENTRY_ARGUMENT,
            inputIndex = 0,
        )
        val right = left.copy(id = "right", operandId = "right", inputIndex = 1)

        return CampaignFileRequest(
            sourceRoot = directory.toString(),
            property = PropertyDefinition(
                id = PropertyId(value = "file.entry"),
                inputs = listOf(
                    PropertyInput(name = "a", domain = IntegerDomain(min = 0, max = 2)),
                    PropertyInput(name = "b", domain = IntegerDomain(min = 0, max = 2)),
                ),
                predicate = TypeScriptEntryPoint(module = module, exportName = "holds"),
                assertions = listOf(
                    PropertyAssertion(
                        id = "original",
                        source = call,
                        testedCall = call,
                        operands = listOf(
                            PropertyOperand(id = "left", source = call),
                            PropertyOperand(id = "right", source = call),
                        ),
                    ),
                ),
            ),
            mode = PropertyCampaignMode.SEQUENTIAL,
            configuration = PropertyRunConfiguration(seed = 1, numRuns = 2, timeoutMillis = 90_000),
            pbtAllocationMillis = 8_000,
            entryRelationGuidance = EntryRelationGuidanceRequest(
                pairs = listOf(ScalarObservationPair(left, right)),
                allowUnknownRelevance = true,
                maxRelationMillis = 15_000,
                originalReserveMillis = 10_000,
            ),
        )
    }

    private fun request(mode: PropertyCampaignMode) = CampaignFileRequest(
        sourceRoot = testResourcesRoot().resolve("properties/campaign").toString(),
        property = PropertyDefinition(
            id = PropertyId(value = "file.healthy"),
            inputs = listOf(PropertyInput(name = "value", domain = IntegerDomain(min = -100, max = 100))),
            predicate = TypeScriptEntryPoint(module = "CompletedProperties.ts", exportName = "healthy"),
        ),
        mode = mode,
        configuration = PropertyRunConfiguration(seed = 37, numRuns = 1, timeoutMillis = 60_000),
    )
}
