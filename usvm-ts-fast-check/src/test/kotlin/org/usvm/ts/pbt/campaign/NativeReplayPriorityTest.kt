package org.usvm.ts.pbt.campaign

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.usvm.ts.pbt.backend.PropertyCoverageRequest
import org.usvm.ts.pbt.backend.PropertyRunConfiguration
import org.usvm.ts.pbt.backend.WitnessOracleOutcome
import org.usvm.ts.pbt.backend.WitnessReplayDeadline
import org.usvm.ts.pbt.backend.WitnessReplayStatus
import org.usvm.ts.pbt.fastcheck.FastCheckBackend
import org.usvm.ts.pbt.manifest.PropertyManifestJson
import org.usvm.ts.pbt.model.IntegerDomain
import org.usvm.ts.pbt.model.JsConcreteValue
import org.usvm.ts.pbt.model.PropertyDefinition
import org.usvm.ts.pbt.model.PropertyId
import org.usvm.ts.pbt.model.PropertyInput
import org.usvm.ts.pbt.model.TypeScriptEntryPoint
import org.usvm.ts.pbt.model.encodeToUtf8SafeString
import org.usvm.ts.pbt.testResourcesRoot
import org.usvm.ts.pbt.usvm.UsvmCompletedInput
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NativeReplayPriorityTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `faults precede live goals and new transitions with stable ties and merged predictions`() {
        val first = completion(value = 1)
        val inputs = listOf(
            first,
            completion(value = 2),
            completion(value = 3),
            completion(value = 4),
            first.copy(expectedOutcome = WitnessOracleOutcome.THREW),
            completion(value = 5),
        )

        val groups = nativeReplayGroups(
            inputs = inputs,
            keys = listOf("a", "b", "c", "d", "a", "e"),
            liveKeys = setOf("d"),
            newTransitionInputs = setOf(2, 3),
            limit = 5,
            prioritize = true,
        )

        assertEquals(listOf("a", "d", "c", "b", "e"), groups.map { it.key })
        assertEquals(listOf(0, 4), groups.first().entry.inputIndices)
        assertEquals(NativeReplayPriority.FAULT, groups.first().entry.priority)
        assertEquals(setOf(WitnessOracleOutcome.HOLDS, WitnessOracleOutcome.THREW), groups.first().predictions)
    }

    @Test
    fun `live goals and unfinished crossings run before the deferred queue without duplicate calls`() {
        val calls = directory.resolve("calls")
        val log = PropertyManifestJson.json.encodeToUtf8SafeString(calls.toString())
        directory.resolve(MODULE).writeText(
            """
            import { appendFileSync } from 'node:fs';
            export function holds(value: number): boolean {
                appendFileSync($log, String(value) + '\n');
                return true;
            }
            """.trimIndent()
        )
        val collector = collector()
        val inputs = listOf(completion(value = 1), completion(value = 2), completion(value = 3), completion(value = 1))
        inputs.forEach(collector::captureForValidation)
        assertFalse(calls.exists())

        collector.replayForGuidance(inputs[1].inputs)
        collector.replayCrossedGoal(completion(value = 4).inputs, inputs)
        collector.collect(inputs, newTransitionInputs = setOf(2))

        // Each native operation performs its own repeatability check.
        assertEquals(listOf("2", "2", "4", "4", "3", "3", "1", "1"), calls.readLines())
        assertEquals(listOf(1, 2, 0), collector.queue.map { it.inputIndices.first() })
        assertEquals(listOf(0, 1, 2), collector.queue.map { it.replayIndex })
        assertEquals(listOf(0, 3), collector.queue.last().inputIndices)
        assertEquals(3, collector.replays.size)
        assertTrue(collector.replays.all { it.admittedCoverage != null })
    }

    @Test
    fun `exhaustion retains the unchecked tail without creating receipts or claiming coverage`() {
        directory.resolve(MODULE).writeText("export function holds(value: number): boolean { return true; }")
        val collector = collector(timeoutMillis = 500)
        val inputs = listOf(completion(value = 1), completion(value = 2), completion(value = 3))

        collector.collect(inputs, newTransitionInputs = setOf(1))

        assertTrue(collector.timedOut)
        assertEquals(listOf(1, 0, 2), collector.queue.map { it.inputIndices.single() })
        assertNull(collector.queue.last().replayIndex)
        assertTrue(collector.replays.size <= 1)
        assertTrue(collector.replays.all { it.admittedCoverage == null })
        assertNotNull(collector.diagnostic)
    }

    @Test
    fun `a predicted fault bypasses optional goal replay and reuses only the confirmed original`() {
        val root = testResourcesRoot().resolve("properties/campaign")
        val property = property().copy(
            predicate = TypeScriptEntryPoint(module = "GuidedProperties.ts", exportName = "branchDifferent"),
        )
        val runner = PropertyCampaignRunner(sourceRoot = root)
        val configuration = PropertyRunConfiguration(
            seed = 355,
            numRuns = 1,
            timeoutMillis = 60_000,
            examples = listOf(completion(value = -1).inputs),
        )
        val file = directory.resolve("result.json")

        val artifact = runner.runArtifact(
            property = property,
            mode = PropertyCampaignMode.COVERAGE_FEEDBACK,
            configuration = configuration,
            pbtAllocationMillis = 15_000,
            completedInputLimit = 8,
            prioritizeNativeReplay = true,
            shrinkWitness = false,
        )
        artifact.write(file)
        val result = PropertyCampaignArtifact.read(file).result

        val symbolic = assertNotNull(result.symbolic)
        val trace = assertNotNull(symbolic.edgeGuidance)
        assertTrue(trace.initialGoals.isNotEmpty())
        assertTrue(trace.replays.none { it.inputs == symbolic.inputs })
        assertTrue(trace.newTransitionInputs.isNotEmpty())
        val confirmation = assertNotNull(result.confirmation)
        assertEquals(WitnessReplayStatus.CONFIRMED_PROPERTY_VIOLATION, confirmation.status)
        assertTrue(result.confirmedViolation)
        val entry = assertNotNull(result.nativeReplayQueue).first()
        assertEquals(NativeReplayPriority.FAULT, entry.priority)
        val receipt = result.symbolicInputReplays[assertNotNull(entry.replayIndex)]
        assertEquals(symbolic.inputs, receipt.candidate.inputs)
        assertEquals(0L, receipt.elapsedMillis)
        assertTrue(receipt.reusedConfirmation)
        assertNull(receipt.admittedCoverage)
        assertEquals(confirmation.originalReplay?.copy(coverage = null), receipt.replay)
        assertTrue(assertNotNull(receipt.recordedAtMillis) in 0L..result.elapsedMillis)

        val invalid = entry.copy(replayIndex = result.symbolicInputReplays.size)
        assertFailsWith<IllegalArgumentException> {
            artifact.copy(result = result.copy(nativeReplayQueue = listOf(invalid)))
        }
        verifyReuseRejection(artifact, root)
    }

    @Test
    fun `saturated guidance keeps the unrestricted search and checks each completed input once`() {
        val root = testResourcesRoot().resolve("properties/campaign")
        val property = property().copy(
            predicate = TypeScriptEntryPoint(module = "GuidedProperties.ts", exportName = "branchHolds"),
        )
        val configuration = PropertyRunConfiguration(
            seed = 355,
            numRuns = 2,
            timeoutMillis = 60_000,
            examples = listOf(completion(value = -1).inputs, completion(value = 1).inputs),
        )

        val result = PropertyCampaignRunner(sourceRoot = root).runArtifact(
            property = property,
            mode = PropertyCampaignMode.COVERAGE_FEEDBACK,
            configuration = configuration,
            pbtAllocationMillis = 15_000,
            completedInputLimit = 8,
            prioritizeNativeReplay = true,
        ).result

        val symbolic = assertNotNull(result.symbolic)
        val trace = assertNotNull(symbolic.edgeGuidance)
        assertTrue(trace.initialGoals.isEmpty())
        assertTrue(trace.replays.isEmpty())
        assertTrue(trace.selections.all { it.originalObjectiveTurn })
        assertTrue(trace.newTransitionInputs.size >= 2)
        val queue = assertNotNull(result.nativeReplayQueue)
        assertEquals(NativeReplayPriority.NEW_TRANSITION, queue.first().priority)
        assertEquals(symbolic.completedInputs.map { it.inputs }.distinct().size, queue.size)
        assertEquals(queue.size, result.symbolicInputReplays.size)
        assertTrue(result.symbolicInputReplays.all { it.admittedCoverage != null })
    }

    @Test
    fun `conflicting outcomes and a failed native replay remain distinct from coverage`() {
        val source = directory.resolve(MODULE)
        source.writeText("export function holds(value: number): boolean { return value > 0; }")
        val collector = collector()
        val input = completion(value = 1)

        collector.replayForGuidance(input.inputs)
        val fault = input.copy(expectedOutcome = WitnessOracleOutcome.FALSE)
        source.writeText("export function holds(value: number): boolean { return false; }")
        collector.collect(listOf(input, completion(value = 2), fault))

        val conflict = collector.replays.first()
        assertEquals(listOf(0, 2), collector.queue.first().inputIndices)
        assertEquals("symbolic.native.oracle-mismatch", conflict.replay.diagnostic)
        assertNull(conflict.admittedCoverage)
        val stale = collector.replays.last()
        assertTrue(stale.replay.diagnostic?.contains("source-hash") == true)
        assertNull(stale.admittedCoverage)
        assertNotNull(collector.diagnostic)
    }

    private fun verifyReuseRejection(artifact: PropertyCampaignArtifact, root: Path) {
        val confirmation = assertNotNull(artifact.result.confirmation)
        val candidate = confirmation.candidate
        val native = assertNotNull(confirmation.originalReplay)
        val coverage = assertNotNull(native.coverage)
        val inputs = listOf(
            UsvmCompletedInput(
                inputs = assertNotNull(candidate.inputs),
                expectedOutcome = WitnessOracleOutcome.FALSE,
            ),
        )
        val collector = SymbolicInputReplayCollector(
            property = artifact.property,
            backend = FastCheckBackend(sourceRoots = listOf(root)),
            root = root.toRealPath(),
            sources = candidate.sources,
            coverageRequest = coverage.provenance.request,
            deadline = WitnessReplayDeadline(timeoutMillis = 30_000),
            validationReserveMillis = 0,
            limit = 1,
            prioritizeNativeReplay = true,
        )

        collector.reuseConfirmation(confirmation.copy(candidate = candidate.copy(sources = emptyList())), inputs)
        collector.reuseConfirmation(confirmation.copy(candidate = candidate.copy(manifestSha256 = "other")), inputs)
        collector.reuseConfirmation(confirmation.copy(originalReplay = native.copy(targetMatched = false)), inputs)
        collector.reuseConfirmation(confirmation.copy(status = WitnessReplayStatus.TIMEOUT), inputs)
        val missingIdentity = native.copy(coverage = coverage.copy(identity = null))
        collector.reuseConfirmation(confirmation.copy(originalReplay = missingIdentity), inputs)
        collector.reuseConfirmation(confirmation, inputs.map { it.copy(expectedOutcome = WitnessOracleOutcome.THREW) })
        collector.collect(inputs)

        val independent = collector.replays.single()
        assertFalse(independent.reusedConfirmation)
        assertEquals(WitnessOracleOutcome.FALSE, independent.replay.outcome)
        assertNotNull(independent.replay.coverage)
    }

    private fun completion(value: Int) = UsvmCompletedInput(
        inputs = listOf(JsConcreteValue.number(value.toDouble())),
        expectedOutcome = WitnessOracleOutcome.HOLDS,
    )

    private fun collector(timeoutMillis: Long = 30_000) = SymbolicInputReplayCollector(
        property = property(),
        backend = FastCheckBackend(sourceRoots = listOf(directory)),
        root = directory.toRealPath(),
        sources = emptyList(),
        coverageRequest = PropertyCoverageRequest(admittedOnly = true),
        deadline = WitnessReplayDeadline(timeoutMillis = timeoutMillis),
        validationReserveMillis = 0,
        limit = 8,
        prioritizeNativeReplay = true,
    )

    private fun property() = PropertyDefinition(
        id = PropertyId(value = "campaign.priority"),
        inputs = listOf(PropertyInput(name = "value", domain = IntegerDomain(min = -100, max = 100))),
        predicate = TypeScriptEntryPoint(module = MODULE, exportName = "holds"),
    )

    private companion object {
        const val MODULE = "predicate.ts"
    }
}
