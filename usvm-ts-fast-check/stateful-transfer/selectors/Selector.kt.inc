    // Policy experiment. Distances may prefer a path but are never a proof of infeasibility.
    private inner class DirectedSelector(
        initial: Collection<TsState>,
        private val graph: TsGraph,
    ) : UPathSelector<TsState> {
        private val queue = linkedSetOf<TsState>()
        private val service = mutableMapOf<Goal, Int>()
        private val assigned = mutableMapOf<TsState, Int>()
        private val policy = Trial.arm
        private val cut = policy == "CUT"
        private val stop = cut || policy == "STOP"

        init {
            add(initial)
            if (cut) Trial.keep = ::keepSuccessor
        }

        override fun add(states: Collection<TsState>) {
            queue.addAll(states)
        }

        override fun update(state: TsState) {
            if (policy == "BFS") {
                queue.remove(state)
                queue.add(state)
            }
        }

        override fun remove(state: TsState) {
            queue.remove(state)
            assigned.remove(state)
        }

        override fun isEmpty(): Boolean {
            if (stop && pendingGoals().isEmpty()) {
                Trial.stopped = true
                return true
            }
            return queue.isEmpty()
        }

        override fun drain(): Sequence<TsState> = sequence {
            while (queue.isNotEmpty()) {
                val state = queue.first()
                remove(state)
                yield(state)
            }
        }

        // One reverse map per goal. Intraprocedural edges, resolved calls, and
        // returns to all known call sites are used only for ranking.
        private val predecessors = hashMapOf<EtsStmt, MutableSet<EtsStmt>>()
        private val indexed = hashSetOf<EtsMethod>()
        private val distances = hashMapOf<Goal, Map<EtsStmt, Int>>()

        private fun register(start: EtsMethod) {
            if (start in indexed) return
            distances.clear()
            val work = ArrayDeque<EtsMethod>()
            work.add(start)
            while (work.isNotEmpty() && indexed.size < 256) {
                val method = work.removeFirst()
                if (!indexed.add(method)) continue
                for (stmt in graph.statementsOf(method)) {
                    val next = graph.successors(stmt).toList()
                    next.forEach { predecessors.getOrPut(it) { linkedSetOf() }.add(stmt) }
                    if (stmt.callExpr == null) continue
                    for (callee in graph.callees(stmt)) {
                        graph.entryPoints(callee).forEach { predecessors.getOrPut(it) { linkedSetOf() }.add(stmt) }
                        for (exit in graph.exitPoints(callee)) {
                            next.forEach { predecessors.getOrPut(it) { linkedSetOf() }.add(exit) }
                        }
                        if (callee !in indexed) work.add(callee)
                    }
                }
            }
        }

        private fun reverse(goal: Goal): Map<EtsStmt, Int> {
            val result = hashMapOf<EtsStmt, Int>()
            val todo = ArrayDeque<EtsStmt>()
            for (site in targets.getValue(goal).sites) {
                result[site] = 1
                todo.add(site)
            }
            while (todo.isNotEmpty() && result.size < MAX_DISTANCE_STATEMENTS) {
                val stmt = todo.removeFirst()
                val next = result.getValue(stmt) + 1
                for (prev in predecessors[stmt].orEmpty()) {
                    if (result.putIfAbsent(prev, next) == null) todo.add(prev)
                }
            }
            return result
        }

        private fun point(state: TsState): EtsStmt = when (val here = state.currentStatement) {
            is TsEntryPointGuardResultStmt -> here.entryPoint
            is TsMethodCall -> here.returnSite
            else -> here
        }

        private fun select(): TsState {
            if (queue.size == 1 || policy == "BFS") return queue.first()
            if (policy == "DFS") return queue.last()
            if (policy == "RANDOM") return queue.elementAt(random.nextInt(queue.size))

            val pending = available
            if (pending.isEmpty()) return queue.last()
            for (s in queue) register(point(s).location.method)
            val points = queue.associateWith(::point)
            val crossed = queue.associateWith { traversedGoals(it, pending) }
            val bestCrossing = queue.maxBy { crossed.getValue(it).size }
            if (crossed.getValue(bestCrossing).isNotEmpty()) return bestCrossing

            val nearest = policy == "NEAR"
            var winner: TsState? = null
            var chosen: Goal? = null
            var cost = Double.POSITIVE_INFINITY
            val benefit = mutableMapOf<TsState, Double>()
            if (!nearest) {
                for (goal in pending) {
                    val reverse = distances.getOrPut(goal) { reverse(goal) }
                    for ((state, stmt) in points) {
                        val d = reverse[stmt] ?: continue
                        benefit[state] = benefit.getOrDefault(state, 0.0) + 1.0 / d
                    }
                }
            }
            // Joint choice of target and state. Replayed misses and long efforts
            // lower a target's priority. Other nearby goals increase the reward.
            for (goal in pending) {
                val reverse = distances.getOrPut(goal) { reverse(goal) }
                val retries = attemptsByGoal.getOrDefault(goal, 0)
                val spent = service.getOrDefault(goal, 0)
                for ((state, stmt) in points) {
                    val distance = reverse[stmt] ?: continue
                    val effort = 1.0 + retries + spent / 32.0 + assigned.getOrDefault(state, 0) / 64.0
                    val gain = 1.0 + benefit.getOrDefault(state, 0.0)
                    val score = if (nearest) distance.toDouble() else distance * effort / gain
                    if (score < cost) {
                        winner = state
                        chosen = goal
                        cost = score
                    }
                }
            }
            val goal = chosen ?: return queue.last()
            service[goal] = service.getOrDefault(goal, 0) + 1
            return checkNotNull(winner)
        }

        override fun peek(): TsState {
            Trial.steps++
            val state = select()
            assigned[state] = assigned.getOrDefault(state, 0) + 1
            return state
        }

        // Restricted, coverage-only experiment on a fixed list of mapped goals.
        // Keep unknown paths, any call, any exception handler, and a path that
        // still needs to validate a crossing. Never use distance-map misses here.
        private fun keepSuccessor(state: TsState, successor: EtsStmt): Boolean {
            if (state.entryPointGuardActive) return true
            val pending = pendingGoals()
            val passed = traversedGoals(state, pending)
            if (passed.isNotEmpty()) return true
            val current = state.currentStatement
            for (goal in goalsBySite[current].orEmpty()) {
                if (goal !in pending) continue
                val required = targets.getValue(goal).successor
                if (required == null || required == successor) return true
            }
            val todo = ArrayDeque<EtsStmt>()
            todo.add(successor)
            for (frame in state.callStack) {
                val site = frame.returnSite ?: continue
                if (site is TsEntryPointGuardResultStmt || site is TsMethodCall) return true
                if (site.location.method.cfg.catchers(site).isNotEmpty()) return true
                if (goalsBySite[site].orEmpty().any { it in pending }) return true
                todo.addAll(graph.successors(site).toList())
            }

            val visited = hashSetOf<EtsStmt>()
            while (todo.isNotEmpty()) {
                val stmt = todo.removeFirst()
                if (!visited.add(stmt)) continue
                if (visited.size >= MAX_DISTANCE_STATEMENTS || stmt.callExpr != null) return true
                if (stmt.location.method.cfg.catchers(stmt).isNotEmpty()) return true
                val open = goalsBySite[stmt].orEmpty().any { it in pending }
                if (open) return true
                val next = graph.successors(stmt).toList()
                if (next.isEmpty() && stmt !is org.jacodb.ets.model.EtsReturnStmt) return true
                todo.addAll(next)
            }
            Trial.removed++
            return false
        }
    }
