package org.usvm.ts.pbt.usvm

import org.junit.jupiter.api.Test
import org.usvm.ts.pbt.model.JsConcreteValue
import org.usvm.ts.pbt.model.PropertyId
import org.usvm.ts.pbt.observation.ObservationAdmission
import org.usvm.ts.pbt.observation.ObservationBuildStatus
import org.usvm.ts.pbt.observation.ObservationOrigin
import org.usvm.ts.pbt.observation.ObservationOutcome
import org.usvm.ts.pbt.observation.ObservationPhase
import org.usvm.ts.pbt.observation.ObservationValueStatus
import org.usvm.ts.pbt.observation.PropertyInvocationObservation
import org.usvm.ts.pbt.observation.PropertyObservationArtifact
import org.usvm.ts.pbt.observation.PropertyObservationValue
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class InputModelRetryTest {
    @Test
    fun `only passing generated root snapshots provide model restrictions`() {
        val tuple = listOf(JsConcreteValue.number(2.0), JsConcreteValue.number(7.0))
        val input = PropertyObservationValue(ObservationValueStatus.CAPTURED, JsConcreteValue.Array(tuple))
        val valid = PropertyInvocationObservation(
            invocationId = 0,
            origin = ObservationOrigin.FAST_CHECK,
            phase = ObservationPhase.GENERATION,
            input = input,
            admission = ObservationAdmission.ADMITTED,
            outcome = ObservationOutcome.HOLDS,
            points = emptyList(),
        )
        val invocations = listOf(
            valid,
            valid.copy(parentInvocationId = 0),
            valid.copy(phase = ObservationPhase.REPLAY),
            valid.copy(phase = ObservationPhase.SHRINK),
            valid.copy(origin = ObservationOrigin.SOLVER),
            valid.copy(phase = ObservationPhase.EXPLICIT),
            valid.copy(outcome = ObservationOutcome.FALSE),
            valid.copy(admission = ObservationAdmission.REJECTED),
            valid.copy(input = input.copy(status = ObservationValueStatus.TRUNCATED)),
        ).mapIndexed { index, item -> item.copy(invocationId = index) }
        val observations = PropertyObservationArtifact(
            propertyId = PropertyId("retry.selection"),
            runId = "generated",
            verifiedSources = emptyList(),
            buildStatus = ObservationBuildStatus.UNVERIFIED,
            invocations = invocations,
            droppedInvocations = 1,
            droppedPoints = 0,
            captureTimeMillis = 0,
        )

        val hints = UsvmInputHints.fromObservations(observations, limit = 1)
        val paths = UsvmInputHints.forCoveredPaths(observations, limit = 1)
        val retry = InputModelRetry(hints, deadlineReached = { true })

        assertEquals(listOf(tuple, tuple), paths.tuples)
        assertEquals(listOf(tuple), hints.tuples)
        assertNull(retry.nextRestriction())
        assertEquals(0, retry.snapshot().retries)
        assertFailsWith<IllegalArgumentException> { hintsWithInvalidLimit(observations) }
    }

    private fun hintsWithInvalidLimit(observations: PropertyObservationArtifact) =
        UsvmInputHints.fromObservations(observations, limit = UsvmInputHints.MAX_RETRIES + 1)
}
