package org.usvm.ts.pbt.usvm

import io.ksmt.solver.KSolverStatus
import org.junit.jupiter.api.Test
import org.usvm.UMachineOptions
import org.usvm.machine.TsSolverQueryEvent
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SolverChecksTest {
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
