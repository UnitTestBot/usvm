package org.usvm

import kotlin.test.Test
import kotlin.test.assertEquals

class UMachineOptionsTest {
    @Test
    fun `Yices is the default solver and callers can still select Z3`() {
        val defaults = UMachineOptions()
        val explicit = UMachineOptions(solverType = SolverType.Z3)

        assertEquals(SolverType.YICES, defaults.solverType)
        assertEquals(SolverType.Z3, explicit.solverType)
    }
}
