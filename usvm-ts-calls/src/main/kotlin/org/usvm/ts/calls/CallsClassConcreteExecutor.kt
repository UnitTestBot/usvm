package org.usvm.ts.calls

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runInterruptible
import org.usvm.UConcreteExecutor
import org.usvm.machine.state.TsState
import kotlin.time.Duration

/** Extract on the analysis thread, then pass only the original inputs to the supervised Node process. */
internal class CallsClassConcreteExecutor(
    private val harness: CallsClassPreparedHarness,
    private val candidates: CompletedCoverageCandidateObserver,
    private val consume: (CallsCoverageCandidate, Result<CallsClassReplayObservation>) -> Unit,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : UConcreteExecutor<TsState> {
    private val scenarioIndices = harness.scenarios.withIndex().associate { it.value.id to it.index }

    override suspend fun execute(state: TsState, timeout: Duration) {
        val candidate = candidates.collectStoppedState(state) ?: return
        val scenario = scenarioIndices.getValue(requireNotNull(candidate.entryPointId))
        val timeoutMillis = timeout.inWholeMilliseconds.coerceAtLeast(1)

        val replay = try {
            runInterruptible(dispatcher) {
                runCatching { replayOriginal(scenario, candidate, timeoutMillis) }
            }
        } catch (timeoutFailure: TimeoutCancellationException) {
            consume(candidate, Result.failure(timeoutFailure))
            throw timeoutFailure
        }

        consume(candidate, replay)
    }

    private fun replayOriginal(
        scenario: Int,
        candidate: CallsCoverageCandidate,
        timeoutMillis: Long,
    ): CallsClassReplayObservation = OriginalTypeScriptClassReplayer(
        sourceRoot = harness.sourceRoot,
        function = harness.functions[scenario],
        observationFields = harness.observations[scenario],
    ).use { replayer ->
        replayer.replay(inputs = candidate.inputs, timeoutMillis = timeoutMillis)
    }
}
