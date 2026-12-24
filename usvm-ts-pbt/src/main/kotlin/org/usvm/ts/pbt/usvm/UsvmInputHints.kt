package org.usvm.ts.pbt.usvm

import io.ksmt.utils.asExpr
import kotlinx.serialization.Serializable
import org.usvm.UBoolExpr
import org.usvm.solver.USolverRetry
import org.usvm.ts.pbt.model.JsConcreteValue
import org.usvm.ts.pbt.model.PropertyId
import org.usvm.ts.pbt.observation.ObservationAdmission
import org.usvm.ts.pbt.observation.ObservationOrigin
import org.usvm.ts.pbt.observation.ObservationOutcome
import org.usvm.ts.pbt.observation.ObservationPhase
import org.usvm.ts.pbt.observation.ObservationValueStatus
import org.usvm.ts.pbt.observation.PropertyObservationArtifact
import org.usvm.ts.pbt.observation.PropertyObservationSource

/** Native input suggestions only. No sample is asserted on the original execution path. */
class UsvmInputHints(
    val propertyId: PropertyId,
    val sources: List<PropertyObservationSource>,
    val tuples: List<List<JsConcreteValue>>,
    val limit: Int,
) {
    init {
        require(limit in 1..MAX_RETRIES)
    }

    companion object {
        const val MAX_RETRIES = 64

        fun fromObservations(evidence: PropertyObservationArtifact, limit: Int): UsvmInputHints =
            passingInputs(evidence, limit, includeExamples = false)

        /** Explicit examples also contribute to admitted coverage. Shrinks and replays never seed a path. */
        fun forCoveredPaths(evidence: PropertyObservationArtifact, limit: Int): UsvmInputHints =
            passingInputs(evidence, limit, includeExamples = true)

        private fun passingInputs(
            evidence: PropertyObservationArtifact,
            limit: Int,
            includeExamples: Boolean,
        ): UsvmInputHints {
            val tuples = evidence.invocations.mapNotNull { invocation ->
                val eligiblePhase = invocation.phase == ObservationPhase.GENERATION ||
                    includeExamples && invocation.phase == ObservationPhase.EXPLICIT
                val valid = invocation.parentInvocationId == null &&
                    invocation.origin == ObservationOrigin.FAST_CHECK &&
                    eligiblePhase &&
                    invocation.admission == ObservationAdmission.ADMITTED &&
                    invocation.outcome == ObservationOutcome.HOLDS &&
                    invocation.input.status == ObservationValueStatus.CAPTURED
                if (!valid) return@mapNotNull null

                val tuple = invocation.input.value as? JsConcreteValue.Array
                tuple?.elements
            }

            return UsvmInputHints(evidence.propertyId, evidence.verifiedSources, tuples, limit)
        }
    }
}

/** Count the cost of restricted rechecks separately from their native confirmation. */
@Serializable
data class UsvmInputRetryStatistics(
    val distinctTuples: Int,
    val limit: Int,
    val retries: Int,
    val recoveredModels: Int,
    val elapsedNanos: Long,
)

/** Re-solves a hard query with one coordinate free. Only SAT can affect exploration. */
internal class InputModelRetry(
    private val hints: UsvmInputHints,
    private val deadlineReached: (() -> Boolean)?,
) : USolverRetry {
    private var restrictions: Iterator<UBoolExpr> = emptyList<UBoolExpr>().iterator()
    private var distinctTuples = 0
    private var retries = 0
    private var recovered = 0
    private var start = 0L
    private var elapsed = 0L

    fun bind(projection: UsvmDeclaredDomainProjection) {
        val inputs = projection.inputs
        val ctx = projection.initialState.ctx
        val eligible = inputs.size >= 2 && inputs.all { it.value.sort == ctx.fp64Sort || it.value.sort == ctx.boolSort }
        if (!eligible) return

        val compatible = hints.tuples.filter { tuple ->
            tuple.size == inputs.size && tuple.indices.all { i ->
                val sample = tuple[i]
                val sort = inputs[i].value.sort
                when (sample) {
                    is JsConcreteValue.Number -> sort == ctx.fp64Sort && sample.number.hasValidEncoding() &&
                        sample.toDouble().isFinite()
                    is JsConcreteValue.Boolean -> sort == ctx.boolSort
                    else -> false
                }
            }
        }.distinct()
        distinctTuples = compatible.size
        if (compatible.isEmpty()) return

        // Vary the free slot and spread attempts over the ordered distinct prefix.
        restrictions = sequence {
            val count = minOf(hints.limit.toLong(), compatible.size.toLong() * inputs.size).toInt()
            for (attempt in 0 until count) {
                val index = (attempt.toLong() * compatible.size / count).toInt()
                val tuple = compatible[index]
                val free = attempt % inputs.size
                val constraints = inputs.indices.filter { it != free }.map { i ->
                    val value = inputs[i].value
                    when (val sample = tuple[i]) {
                        is JsConcreteValue.Number -> {
                            val number = ctx.mkFp(sample.toDouble(), ctx.fp64Sort)
                            ctx.mkEq(value.asExpr(ctx.fp64Sort), number)
                        }

                        is JsConcreteValue.Boolean -> ctx.mkEq(value.asExpr(ctx.boolSort), ctx.mkBool(sample.value))
                        else -> error("Input type checked before binding")
                    }
                }

                yield(ctx.mkAnd(constraints))
            }
        }.distinct().iterator()
    }

    override fun nextRestriction(): UBoolExpr? {
        val expired = deadlineReached?.invoke() == true
        if (expired || !restrictions.hasNext()) return null

        retries++
        start = System.nanoTime()
        return restrictions.next()
    }

    override fun onRetryResult(foundModel: Boolean) {
        elapsed += System.nanoTime() - start
        if (foundModel) recovered++
    }

    fun snapshot() = UsvmInputRetryStatistics(
        distinctTuples = distinctTuples,
        limit = hints.limit,
        retries = retries,
        recoveredModels = recovered,
        elapsedNanos = elapsed,
    )
}
