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
import kotlin.io.path.readText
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
        val calls = recordPassingCalls()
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
        assertTrue(collector.queue.all { it.deferredReplay == null })
    }

    @Test
    fun `the limit charges one new transition and preserves cached checks on both sides of a skip`() {
        val calls = recordPassingCalls()
        val collector = collector(maxDeferredNativeReplays = 1)
        val inputs = listOf(
            completion(value = 1),
            completion(value = 2),
            completion(value = 3),
            completion(value = 4),
            completion(value = 4),
            completion(value = 5),
        )

        collector.replayForGuidance(inputs[1].inputs)
        collector.replayCrossedGoal(inputs[2].inputs, inputs)
        collector.collect(inputs, newTransitionInputs = setOf(3))
        collector.collect(inputs)

        assertEquals(listOf("2", "2", "3", "3", "4", "4"), calls.readLines())
        assertEquals(listOf(1, 3, 0, 2, 5), collector.queue.map { it.inputIndices.first() })
        assertEquals(listOf(3, 4), collector.queue[1].inputIndices)
        assertEquals(listOf(0, 1, null, 2, null), collector.queue.map { it.replayIndex })
        val skipped = DeferredNativeReplay.SKIPPED_BY_LIMIT
        val attempted = DeferredNativeReplay.ATTEMPTED
        assertEquals(listOf(null, attempted, skipped, null, skipped), collector.queue.map { it.deferredReplay })
        assertEquals(3, collector.replays.size)
        assertTrue(collector.replays.all { it.admittedCoverage != null })
        assertFalse(collector.timedOut)
        assertNull(collector.diagnostic)
    }

    @Test
    fun `a zero limit still checks fault and conflicting predictions exactly once`() {
        val calls = recordPassingCalls()
        val collector = collector(maxDeferredNativeReplays = 0)
        val passing = completion(value = 1)
        val fault = completion(value = 2).copy(expectedOutcome = WitnessOracleOutcome.FALSE)
        val conflict = passing.copy(expectedOutcome = WitnessOracleOutcome.THREW)

        collector.collect(listOf(passing, fault, conflict, completion(value = 3)))

        assertEquals(listOf("1", "1", "2", "2"), calls.readLines())
        assertEquals(listOf(0, 2), collector.queue.first().inputIndices)
        assertEquals(listOf(0, 1, null), collector.queue.map { it.replayIndex })
        assertTrue(collector.queue.take(2).all { it.deferredReplay == null })
        assertEquals(DeferredNativeReplay.SKIPPED_BY_LIMIT, collector.queue.last().deferredReplay)
        assertTrue(collector.replays.all { it.replay.diagnostic == "symbolic.native.oracle-mismatch" })
        assertTrue(collector.replays.all { it.admittedCoverage == null })
        assertFalse(collector.timedOut)
    }

    @Test
    fun `an unsuccessful new check spends one attempt without adding coverage`() {
        val source = directory.resolve(MODULE)
        source.writeText("export function holds(value: number): boolean { return true; }")
        val collector = collector(maxDeferredNativeReplays = 1)
        source.writeText("export function holds(value: number): boolean { return false; }")

        collector.collect(listOf(completion(value = 1), completion(value = 2)))

        assertEquals(DeferredNativeReplay.ATTEMPTED, collector.queue.first().deferredReplay)
        assertEquals(DeferredNativeReplay.SKIPPED_BY_LIMIT, collector.queue.last().deferredReplay)
        assertNull(collector.queue.last().replayIndex)
        assertNull(collector.replays.single().admittedCoverage)
        assertNotNull(collector.diagnostic)
        assertFalse(collector.timedOut)
    }

    @Test
    fun `a real timeout before any attempt is not a limit skip`() {
        val calls = recordPassingCalls()
        val collector = collector(timeoutMillis = 1, maxDeferredNativeReplays = 1)

        collector.collect(listOf(completion(value = 1), completion(value = 2)))

        assertTrue(collector.timedOut)
        assertTrue(collector.replays.isEmpty())
        assertTrue(collector.queue.all { it.replayIndex == null && it.deferredReplay == null })
        assertFalse(calls.exists())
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
        verifyOriginalReuse(maxDeferredNativeReplays = null)
    }

    @Test
    fun `zero deferred checks preserve the original confirmation without an extra operation`() {
        verifyOriginalReuse(maxDeferredNativeReplays = 0)
    }

    private fun verifyOriginalReuse(maxDeferredNativeReplays: Int?) {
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
            maxDeferredNativeReplays = maxDeferredNativeReplays,
            shrinkWitness = false,
        )
        artifact.write(file)
        val saved = PropertyCampaignArtifact.read(file)
        val result = saved.result

        assertEquals(maxDeferredNativeReplays, saved.maxDeferredNativeReplays)
        if (maxDeferredNativeReplays == null) {
            val json = file.readText()
            assertFalse(json.contains("maxDeferredNativeReplays"))
            assertFalse(json.contains("deferredReplay"))
        }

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
        assertNull(entry.deferredReplay)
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

    private fun recordPassingCalls(): Path {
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
        return calls
    }

    private fun collector(
        timeoutMillis: Long = 30_000,
        maxDeferredNativeReplays: Int? = null,
    ) = SymbolicInputReplayCollector(
        property = property(),
        backend = FastCheckBackend(sourceRoots = listOf(directory)),
        root = directory.toRealPath(),
        sources = emptyList(),
        coverageRequest = PropertyCoverageRequest(admittedOnly = true),
        deadline = WitnessReplayDeadline(timeoutMillis = timeoutMillis),
        validationReserveMillis = 0,
        limit = 8,
        prioritizeNativeReplay = true,
        maxDeferredNativeReplays = maxDeferredNativeReplays,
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
