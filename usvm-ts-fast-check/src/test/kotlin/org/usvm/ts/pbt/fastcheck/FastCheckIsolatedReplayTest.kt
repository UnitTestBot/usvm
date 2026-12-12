package org.usvm.ts.pbt.fastcheck

import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.usvm.ts.pbt.FastCheckDiagnosticCode
import org.usvm.ts.pbt.backend.CoverageScope
import org.usvm.ts.pbt.backend.PropertyCoverageRequest
import org.usvm.ts.pbt.backend.WitnessAdmission
import org.usvm.ts.pbt.backend.WitnessOracleOutcome
import org.usvm.ts.pbt.backend.WitnessReplayConfiguration
import org.usvm.ts.pbt.backend.WitnessReplayDeadline
import org.usvm.ts.pbt.backend.WitnessReplayStatus
import org.usvm.ts.pbt.backend.WitnessTarget
import org.usvm.ts.pbt.backend.captureWitness
import org.usvm.ts.pbt.campaign.campaignSourceSha256
import org.usvm.ts.pbt.manifest.toManifest
import org.usvm.ts.pbt.model.IntegerDomain
import org.usvm.ts.pbt.model.JsConcreteValue
import org.usvm.ts.pbt.model.PropertyDefinition
import org.usvm.ts.pbt.model.PropertyId
import org.usvm.ts.pbt.model.PropertyInput
import org.usvm.ts.pbt.model.TypeScriptEntryPoint
import org.usvm.ts.pbt.observation.PropertyObservationSource
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FastCheckIsolatedReplayTest {
    private val property = PropertyDefinition(
        id = PropertyId("replay.isolation"),
        predicate = TypeScriptEntryPoint(module = "property.ts", exportName = "predicate"),
        inputs = listOf(PropertyInput(name = "value", domain = IntegerDomain(min = 0, max = 1))),
    )
    private val coverage = PropertyCoverageRequest(
        scopes = setOf(CoverageScope.PROPERTY_ENTRY_POINTS),
        admittedOnly = true,
    )

    @Test
    fun `both conversion paths preserve fresh modules and repeated fault confirmation`(@TempDir root: Path) {
        val calls = root.resolve("calls")
        val source = root.resolve(property.predicate.module)
        source.writeText(
            """
            import { appendFileSync } from 'node:fs';
            let calls = 0;
            export function predicate(value: number): boolean {
                calls++;
                appendFileSync(${JsonPrimitive(calls.toString())}, String(calls));
                if (value > 0) {
                    return calls > 2;
                } else {
                    return true;
                }
            }
            """.trimIndent()
        )
        val candidate = candidate(source)
        val backend = FastCheckBackend(sourceRoots = listOf(root))

        val shared = backend.replayInput(property, candidate, coverage, WitnessReplayDeadline(timeoutMillis = 10_000))
        val separate = backend.replayInput(property, candidate, coverage, WitnessReplayDeadline(timeoutMillis = 30_000))

        assertEquals("1212", calls.readText())
        assertEquals(WitnessOracleOutcome.FALSE, shared.outcome)
        assertNull(shared.diagnostic)
        assertEquals(separate, shared)
        val artifact = assertNotNull(shared.coverage)
        assertEquals(1, artifact.admittedInvocations)
        val file = artifact.files.single()
        assertTrue(file.statements.any { it.hits == 1L })
        val branch = file.branches.single { it.type == "if" }
        assertEquals(listOf(1L, 0L), branch.arms.map { it.hits })

        val confirmation = backend.confirmWitness(
            property = property,
            candidate = candidate,
            configuration = WitnessReplayConfiguration(
                timeoutMillis = 10_000,
                shrink = false,
                coverageRequest = coverage,
            ),
        )

        assertEquals(WitnessReplayStatus.CONFIRMED_PROPERTY_VIOLATION, confirmation.status)
        assertEquals(1, confirmation.originalReplay?.coverage?.admittedInvocations)
        // Two independent checks and one covered check. Each compares two consecutive predicate calls.
        assertEquals("1212121212", calls.readText())
    }

    @Test
    fun `a stale snapshot never inherits coverage from a previous replay`(@TempDir root: Path) {
        val source = root.resolve(property.predicate.module)
        source.writeText("export function predicate(value: number): boolean { return value > 0; }")
        val candidate = candidate(source)
        val backend = FastCheckBackend(sourceRoots = listOf(root))
        val first = backend.replayInput(property, candidate, coverage, WitnessReplayDeadline(timeoutMillis = 10_000))
        assertEquals(WitnessAdmission.ADMITTED, first.admission)

        source.writeText("export function predicate(value: number): boolean { return false; }")
        val stale = backend.replayInput(property, candidate, coverage, WitnessReplayDeadline(timeoutMillis = 10_000))

        assertEquals(WitnessAdmission.UNKNOWN, stale.admission)
        assertEquals(FastCheckDiagnosticCode.ENTRY_POINT_SOURCE_HASH_MISMATCH, stale.diagnostic)
        assertTrue(stale.coverage?.files.isNullOrEmpty())
    }

    @Test
    fun `deadline expiry after statement conversion discards shared branch evidence`(@TempDir root: Path) {
        val marker = root.resolve("executed")
        val source = root.resolve(property.predicate.module)
        source.writeText(
            """
            import { writeFileSync } from 'node:fs';
            export function predicate(value: number): boolean {
                writeFileSync(${JsonPrimitive(marker.toString())}, 'yes');
                if (value > 0) {
                    return true;
                } else {
                    return false;
                }
            }
            """.trimIndent()
        )
        val candidate = candidate(source)
        val request = FastCheckExecutionRequest(
            manifest = property.toManifest(),
            sourceRoots = listOf(root.toRealPath().toString()),
            numRuns = 1,
            timeoutMillis = 10_000,
            coverageRequest = coverage,
            admittedCoverage = true,
            witness = FastCheckWitnessOperation(
                mode = "replay",
                inputs = requireNotNull(candidate.inputs),
                target = candidate.target,
                sources = candidate.sources,
            ),
        )
        val client = FastCheckProcessClient(adapterEntryPoint = FastCheckRuntime.executionEntryPoint())
        var readsAfterProperty = 0

        val result = client.witness(request) {
            // Allow the primary report and the statement converter, then expire before branch publication.
            val expired = marker.exists() && readsAfterProperty++ >= 2
            if (expired) 0L else 10_000L
        }

        val response = assertIs<FastCheckOperationResult.Completed<FastCheckExecutionWireResponse>>(result).value
        val artifact = assertNotNull(response.witnessReplay?.coverage)
        assertEquals(1, artifact.admittedInvocations)
        val file = artifact.files.single()
        assertTrue(file.statements.any { it.hits == 1L })
        assertTrue(file.branches.isEmpty())
        assertTrue(artifact.diagnostics.any { it.code == FastCheckDiagnosticCode.COVERAGE_COLLECTION_TIMEOUT })
    }

    private fun candidate(source: Path) = property.captureWitness(
        inputs = listOf(JsConcreteValue.number(1.0)),
        target = WitnessTarget(id = property.predicate.exportName),
        sources = listOf(
            PropertyObservationSource(module = source.fileName.toString(), sha256 = campaignSourceSha256(source)),
        ),
        provenance = "isolated-replay-test",
    )
}
