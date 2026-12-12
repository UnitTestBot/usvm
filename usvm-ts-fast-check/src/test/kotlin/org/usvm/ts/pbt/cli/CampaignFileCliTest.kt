package org.usvm.ts.pbt.cli

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.usvm.SolverType
import org.usvm.ts.pbt.backend.CoverageDiagnostic
import org.usvm.ts.pbt.backend.PropertyRunConfiguration
import org.usvm.ts.pbt.campaign.DeferredNativeReplay
import org.usvm.ts.pbt.campaign.NativeReplayPriority
import org.usvm.ts.pbt.campaign.PropertyCampaignArtifact
import org.usvm.ts.pbt.campaign.PropertyCampaignMode
import org.usvm.ts.pbt.campaign.PropertyCampaignPhase
import org.usvm.ts.pbt.campaign.PropertyCampaignStop
import org.usvm.ts.pbt.manifest.PropertyManifestJson
import org.usvm.ts.pbt.model.IntegerDomain
import org.usvm.ts.pbt.model.JsConcreteValue
import org.usvm.ts.pbt.model.PropertyDefinition
import org.usvm.ts.pbt.model.PropertyId
import org.usvm.ts.pbt.model.PropertyInput
import org.usvm.ts.pbt.model.TypeScriptEntryPoint
import org.usvm.ts.pbt.model.encodeToUtf8SafeString
import org.usvm.ts.pbt.observation.ObservationAdmission
import org.usvm.ts.pbt.testResourcesRoot
import java.io.IOException
import java.io.Writer
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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
        val solver = assertNotNull(artifact.result.symbolic?.solverStatistics)
        assertEquals("YICES", solver.backend)
        assertEquals(1_000L, solver.timeoutMillis)
    }

    @Test
    fun `explicit solver selection reaches the engine and preserves the seed`() {
        val request = request(mode = PropertyCampaignMode.SYMBOLIC_ONLY).copy(
            solverType = SolverType.Z3,
            solverTimeoutMillis = 750,
        )
        val path = directory.resolve("z3.json")
        val destination = directory.resolve("result.json")
        Files.writeString(path, PropertyManifestJson.json.encodeToUtf8SafeString(request))

        val exit = runCampaignFile(arrayOf(path.toString(), destination.toString()), StringBuilder())
        val artifact = PropertyCampaignArtifact.read(destination)

        assertEquals(0, exit)
        assertEquals(37L, request.machineOptions().randomSeed)
        val solver = assertNotNull(artifact.result.symbolic?.solverStatistics)
        assertEquals("Z3", solver.backend)
        assertEquals(750L, solver.timeoutMillis)
        assertTrue(solver.elapsedNanos >= solver.maxCheckNanos)
        assertEquals(0L, solver.failedChecks)
    }

    @Test
    fun `solver limits must be positive finite durations`() {
        val request = request(mode = PropertyCampaignMode.SYMBOLIC_ONLY)

        for (limit in listOf(-1L, 0L, Long.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException> {
                request.copy(solverTimeoutMillis = limit).machineOptions()
            }
        }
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
    fun `file artifact is readable before failing stdout publication`() {
        val request = request(mode = PropertyCampaignMode.PBT_ONLY)
        val path = directory.resolve("request.json")
        val destination = directory.resolve("artifact.json")
        Files.writeString(path, PropertyManifestJson.json.encodeToUtf8SafeString(request))
        val errors = StringBuilder()
        var stdoutAttempted = false
        val output = object : Writer() {
            override fun write(buffer: CharArray, offset: Int, length: Int) {
                stdoutAttempted = true
                val artifact = PropertyCampaignArtifact.read(destination)
                assertEquals(PropertyCampaignMode.PBT_ONLY, artifact.result.mode)

                throw IOException("stdout closed")
            }

            override fun flush() = Unit

            override fun close() = Unit
        }

        val exit = runCampaignFile(arrayOf(path.toString(), destination.toString()), output, errors)
        val artifact = PropertyCampaignArtifact.read(destination)

        assertEquals(2, exit)
        assertTrue(stdoutAttempted)
        assertTrue(errors.contains("stdout closed"))
        assertEquals(1, artifact.result.concrete?.numRuns)
        assertEquals(37, artifact.configuration.seed)
    }

    @Test
    fun `file write failure retains the full stdout artifact and original error`() {
        val request = request(mode = PropertyCampaignMode.PBT_ONLY)
        val path = directory.resolve("request.json")
        val destination = directory.resolve("missing-parent").resolve("artifact.json")
        Files.writeString(path, PropertyManifestJson.json.encodeToUtf8SafeString(request))
        val output = StringBuilder()
        val errors = StringBuilder()

        val exit = runCampaignFile(arrayOf(path.toString(), destination.toString()), output, errors)
        val artifact = PropertyManifestJson.json.decodeFromString<PropertyCampaignArtifact>(output.toString())

        assertEquals(2, exit)
        assertEquals(destination.toString(), errors.toString().trim())
        assertFalse(Files.exists(destination))
        assertEquals(1, artifact.result.concrete?.numRuns)
        assertEquals(37, artifact.configuration.seed)
    }

    @Test
    fun `expired external cutoff retains original controls without starting an engine`() {
        val request = request(mode = PropertyCampaignMode.SEQUENTIAL).copy(
            pbtAllocationMillis = 5_000,
            completedInputLimit = 3,
            nodeExecutable = directory.resolve("missing-node").toString(),
        )

        val artifact = runWithExternalDeadline(request, deadlineEpochMillis = 1, publicationReserveMillis = 1_000)

        assertEquals(request.property, artifact.property)
        assertEquals(request.configuration, artifact.configuration)
        assertEquals(request.pbtAllocationMillis, artifact.pbtAllocationMillis)
        assertEquals(request.completedInputLimit, artifact.completedInputLimit)
        assertEquals(PropertyCampaignStop.DEADLINE, artifact.result.stop)
        assertEquals(PropertyCampaignPhase.PREPARATION, artifact.result.stoppedAt)
        assertNull(artifact.result.concrete)
        assertNull(artifact.result.symbolic)
        assertNull(artifact.result.confirmation)
        assertNull(artifact.metadata)
    }

    @Test
    fun `publication reserve can consume all remaining time without arithmetic overflow`() {
        val request = request(mode = PropertyCampaignMode.PBT_ONLY).copy(
            nodeExecutable = directory.resolve("missing-node").toString(),
        )

        val artifact = runWithExternalDeadline(
            request,
            deadlineEpochMillis = Long.MAX_VALUE,
            publicationReserveMillis = Long.MAX_VALUE,
        )

        assertEquals(PropertyCampaignStop.DEADLINE, artifact.result.stop)
        assertEquals(PropertyCampaignPhase.PREPARATION, artifact.result.stoppedAt)
        assertNull(artifact.result.concrete)
        assertNull(artifact.metadata)
    }

    @Test
    fun `priority replay survives a file deadline before symbolic preparation`() {
        val request = request(mode = PropertyCampaignMode.COVERAGE_FEEDBACK).copy(
            pbtAllocationMillis = 1_000,
            completedInputLimit = 8,
            prioritizeNativeReplay = true,
            maxDeferredNativeReplays = 2,
        )

        val artifact = runWithExternalDeadline(request, deadlineEpochMillis = 1L, publicationReserveMillis = 0)

        assertEquals(PropertyCampaignStop.DEADLINE, artifact.result.stop)
        assertEquals(2, artifact.maxDeferredNativeReplays)
        assertTrue(assertNotNull(artifact.result.nativeReplayQueue).isEmpty())
        assertTrue(artifact.result.symbolicInputReplays.isEmpty())
    }

    @Test
    fun `a zero allowance serializes skips without a deadline or invented native coverage`() {
        val base = request(mode = PropertyCampaignMode.COVERAGE_FEEDBACK)
        val saturated = base.copy(
            property = base.property.copy(
                predicate = TypeScriptEntryPoint(module = "GuidedProperties.ts", exportName = "branchHolds"),
            ),
            configuration = base.configuration.copy(
                seed = 355,
                numRuns = 2,
                examples = listOf(listOf(JsConcreteValue.number(-1.0)), listOf(JsConcreteValue.number(1.0))),
            ),
            pbtAllocationMillis = 15_000,
            completedInputLimit = 8,
            prioritizeNativeReplay = true,
            maxDeferredNativeReplays = 0,
        )
        val path = directory.resolve("request.json")
        val destination = directory.resolve("artifact.json")
        Files.writeString(path, PropertyManifestJson.json.encodeToUtf8SafeString(saturated))
        val output = StringBuilder()
        val errors = StringBuilder()

        val exit = runCampaignFile(arrayOf(path.toString(), destination.toString()), output, errors)
        val artifact = PropertyCampaignArtifact.read(destination)

        assertEquals(0, exit)
        assertEquals("", errors.toString())
        assertEquals(Files.readString(destination), output.toString().trim())
        assertEquals(0, artifact.maxDeferredNativeReplays)
        assertEquals(PropertyCampaignStop.COMPLETED, artifact.result.stop)
        assertNull(artifact.result.diagnostic)
        val queue = assertNotNull(artifact.result.nativeReplayQueue)
        assertTrue(queue.isNotEmpty())
        assertTrue(queue.all { it.deferredReplay == DeferredNativeReplay.SKIPPED_BY_LIMIT && it.replayIndex == null })
        assertTrue(artifact.result.symbolicInputReplays.isEmpty())
        assertFailsWith<IllegalArgumentException> { artifact.copy(maxDeferredNativeReplays = null) }
        assertFailsWith<IllegalArgumentException> { artifact.copy(maxDeferredNativeReplays = 1) }
    }

    @Test
    fun `verified PBT inputs save deferred calls without creating symbolic coverage`() {
        val base = request(mode = PropertyCampaignMode.COVERAGE_FEEDBACK)
        val request = base.copy(
            property = base.property.copy(
                inputs = listOf(PropertyInput(name = "value", domain = IntegerDomain(min = -1, max = 1))),
                predicate = TypeScriptEntryPoint(module = "GuidedProperties.ts", exportName = "branchHolds"),
            ),
            configuration = base.configuration.copy(
                numRuns = 3,
                examples = (-1..1).map { listOf(JsConcreteValue.number(it.toDouble())) },
            ),
            pbtAllocationMillis = 15_000,
            completedInputLimit = 8,
            prioritizeNativeReplay = true,
            skipKnownPbtInputs = true,
        )
        val path = directory.resolve("request.json")
        val destination = directory.resolve("artifact.json")
        Files.writeString(path, PropertyManifestJson.json.encodeToUtf8SafeString(request))
        val errors = StringBuilder()

        val exit = runCampaignFile(arrayOf(path.toString(), destination.toString()), StringBuilder(), errors)
        val artifact = PropertyCampaignArtifact.read(destination)

        assertEquals(0, exit)
        assertEquals("", errors.toString())
        assertTrue(artifact.skipKnownPbtInputs)
        val result = artifact.result
        assertTrue(result.symbolicInputReplays.isEmpty())
        assertEquals(PropertyCampaignStop.COMPLETED, result.stop)
        val queue = assertNotNull(result.nativeReplayQueue)
        assertTrue(queue.isNotEmpty())
        assertTrue(queue.all { it.deferredReplay == DeferredNativeReplay.SKIPPED_PBT_DUPLICATE })
        assertTrue(queue.all { it.replayIndex == null && (it.pbtInputIndex ?: -1) in 0..2 })

        val first = queue.first()
        val concrete = assertNotNull(result.concrete)
        val coverage = assertNotNull(concrete.coverage)
        val observations = assertNotNull(concrete.observations)
        val stale = CoverageDiagnostic(code = "coverage.source.stale", message = "Changed")
        val rejected = observations.invocations.map { it.copy(admission = ObservationAdmission.REJECTED) }
        val invalid = listOf(
            concrete.copy(coverage = coverage.copy(identity = null)),
            concrete.copy(coverage = coverage.copy(diagnostics = listOf(stale))),
            concrete.copy(observations = observations.copy(invocations = rejected)),
            concrete.copy(observations = observations.copy(verifiedSources = emptyList())),
        )
        for (changed in invalid) {
            assertFailsWith<IllegalArgumentException> { artifact.copy(result = result.copy(concrete = changed)) }
        }

        assertFailsWith<IllegalArgumentException> { artifact.copy(skipKnownPbtInputs = false) }
        assertFailsWith<IllegalArgumentException> { artifact.copy(maxDeferredNativeReplays = 0) }
        assertFailsWith<IllegalArgumentException> { first.copy(replayIndex = 0) }
        for (entry in listOf(first.copy(pbtInputIndex = 10), first.copy(priority = NativeReplayPriority.LIVE_GOAL))) {
            val changed = result.copy(nativeReplayQueue = listOf(entry) + queue.drop(1))

            assertFailsWith<IllegalArgumentException> { artifact.copy(result = changed) }
        }
    }

    @Test
    fun `campaign file rejects negative limits and limits outside the priority policy`() {
        val base = request(mode = PropertyCampaignMode.COVERAGE_FEEDBACK).copy(
            pbtAllocationMillis = 1_000,
            completedInputLimit = 8,
            externalDeadlineEpochMillis = 1,
        )
        val invalid = listOf(
            base.copy(maxDeferredNativeReplays = 0),
            base.copy(prioritizeNativeReplay = true, maxDeferredNativeReplays = -1),
        )
        val path = directory.resolve("request.json")
        val destination = directory.resolve("artifact.json")

        for (request in invalid) {
            Files.writeString(path, PropertyManifestJson.json.encodeToUtf8SafeString(request))
            val output = StringBuilder()
            val errors = StringBuilder()

            val exit = runCampaignFile(arrayOf(path.toString(), destination.toString()), output, errors)

            assertEquals(2, exit)
            assertTrue(errors.contains("maxDeferredNativeReplays"))
            assertEquals("", output.toString())
            assertFalse(Files.exists(destination))
        }
    }

    private fun runWithExternalDeadline(
        request: CampaignFileRequest,
        deadlineEpochMillis: Long,
        publicationReserveMillis: Long,
    ): PropertyCampaignArtifact {
        val requestFields = PropertyManifestJson.json.parseToJsonElement(
            PropertyManifestJson.json.encodeToUtf8SafeString(request),
        ).jsonObject
        val json = JsonObject(
            requestFields + mapOf(
                "externalDeadlineEpochMillis" to JsonPrimitive(deadlineEpochMillis),
                "publicationReserveMillis" to JsonPrimitive(publicationReserveMillis),
            ),
        )
        val path = directory.resolve("request.json")
        val destination = directory.resolve("artifact.json")
        Files.writeString(path, json.toString())
        val output = StringBuilder()
        val errors = StringBuilder()

        val exit = runCampaignFile(arrayOf(path.toString(), destination.toString()), output, errors)

        assertEquals(2, exit)
        assertEquals("", errors.toString())
        assertEquals(Files.readString(destination), output.toString().trim())
        return PropertyCampaignArtifact.read(destination)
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
