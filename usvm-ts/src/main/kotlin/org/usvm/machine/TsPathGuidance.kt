package org.usvm.machine

import org.usvm.PathSelectorCombinationStrategy
import org.usvm.UMachineOptions
import org.usvm.UPathSelector
import org.usvm.machine.state.TsState
import org.usvm.ps.InterleavedPathSelector
import org.usvm.ps.createClosestToUncoveredRandomPathSelector
import kotlin.random.Random

/** A null goal leaves the choice to the configured strategy. Only the machine owns the queues. */
class TsPathGuidance<Goal : Any>(
    private val nearestGoal: ((TsState, TsGraph) -> Goal?)?,
    private val distance: (Goal) -> UInt,
    private val onSelected: (state: TsState, pending: Int, goal: Goal?) -> Unit,
) {
    internal fun interleave(
        configured: UPathSelector<TsState>,
        initialStates: Collection<TsState>,
        graph: TsGraph,
        options: UMachineOptions,
    ): UPathSelector<TsState> {
        if (initialStates.size != 1 || !isSupported(options)) return configured

        var pending = initialStates.size
        val ordinary = object : UPathSelector<TsState> by configured {
            override fun add(states: Collection<TsState>) {
                configured.add(states)
                pending += states.size
            }

            override fun remove(state: TsState) {
                configured.remove(state)
                pending--
            }

            override fun peek(): TsState = configured.peek().also { onSelected(it, pending, null) }
        }

        val goalFor = nearestGoal ?: return ordinary
        val coverage = createClosestToUncoveredRandomPathSelector<TsState>(
            distance = { state -> goalFor(state, graph)?.let(distance) ?: UInt.MAX_VALUE },
            random = Random(seed = options.randomSeed),
        )
        // The configured selector was seeded by createPathSelector. Seed only the new queue.
        coverage.add(initialStates)
        val guided = object : UPathSelector<TsState> by coverage {
            override fun peek(): TsState {
                val state = coverage.peek()
                // A native replay may have retired the goal since this state was weighted.
                val goal = goalFor(state, graph) ?: return ordinary.peek()
                onSelected(state, pending, goal)
                return state
            }
        }

        return InterleavedPathSelector(ordinary, guided)
    }

    companion object {
        fun isSupported(options: UMachineOptions): Boolean {
            val parallel = options.pathSelectionStrategies.size > 1 &&
                options.pathSelectorCombinationStrategy == PathSelectorCombinationStrategy.PARALLEL
            return !parallel && !options.useMerging && !options.loopIterativeDeepening &&
                options.loopIterationLimit == null
        }
    }
}
