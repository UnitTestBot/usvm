package org.usvm.ts.pbt.usvm

import io.ksmt.solver.KSolverStatus
import kotlinx.serialization.decodeFromString
import org.junit.jupiter.api.Test
import org.usvm.UMachineOptions
import org.usvm.machine.TsSolverQueryEvent
import org.usvm.ts.pbt.manifest.PropertyManifestJson
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SolverChecksTest {
    @Test
    fun `legacy solver reports have no path counters or machine settings`() {
        val legacy = """
            {"backend":"YICES","timeoutMillis":1000,"checks":2,"elapsedNanos":16,"maxCheckNanos":9,
             "unknownChecks":1,"failedChecks":0,"unresolvedPredicates":0,"firstUnresolved":null}
        """.trimIndent()

        val result = PropertyManifestJson.json.decodeFromString<UsvmSolverStatistics>(legacy)

        assertNull(result.unresolvedHardQueries)
        assertNull(result.symbolicTimeoutMillis)
        assertNull(result.useSoftConstraints)
    }

    @Test
    fun `an unresolved fork is not a predicate failure`() {
        val observer = UsvmRuntimeLimitationObserver()

        observer.onUnresolvedHardQuery()
        val result = observer.solverChecks.snapshot(UMachineOptions())

        assertEquals(1L, result.unresolvedHardQueries)
        assertEquals(0L, result.unresolvedPredicates)
        assertEquals(0L, result.unknownChecks)
        assertNull(result.firstUnresolved)
    }

    @Test
    fun `distinguish backend retries from unresolved predicate checks`() {
        val checks = SolverChecks()
        val options = UMachineOptions()

        checks.record(TsSolverQueryEvent(elapsedNanos = 7, status = KSolverStatus.UNKNOWN, failure = null))
        val before = checks.snapshot(options)

        val start = checks.total
        checks.record(TsSolverQueryEvent(elapsedNanos = 9, status = KSolverStatus.UNKNOWN, failure = null))
        checks.unresolved(stateId = 21u, previousChecks = start)
        checks.unresolved(stateId = 23u, previousChecks = checks.total)
        checks.record(TsSolverQueryEvent(elapsedNanos = 1, status = null, failure = "failed"))
        val result = checks.snapshot(options)

        assertNull(before.firstUnresolved)
        assertEquals(1L, before.unknownChecks)
        assertEquals(2L, result.unknownChecks)
        assertEquals(2L, result.unresolvedPredicates)
        assertEquals(3L, result.checks)
        assertEquals(17L, result.elapsedNanos)
        assertEquals(9L, result.maxCheckNanos)
        assertEquals(1L, result.failedChecks)
        val first = UsvmUnresolvedPredicate(stateId = 21u, startCheck = 1, endCheckExclusive = 2)
        assertEquals(first, result.firstUnresolved)
    }
}
