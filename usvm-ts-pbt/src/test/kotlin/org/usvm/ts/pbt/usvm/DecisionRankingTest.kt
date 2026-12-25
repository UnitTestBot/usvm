package org.usvm.ts.pbt.usvm

import io.ksmt.utils.asExpr
import org.jacodb.ets.model.EtsIfStmt
import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.model.EtsStmt
import org.jacodb.ets.utils.EtsIrProvider
import org.jacodb.ets.utils.loadEtsFileAutoConvert
import org.junit.jupiter.api.Test
import org.usvm.SolverType
import org.usvm.StateCollectionStrategy
import org.usvm.UMachineOptions
import org.usvm.machine.TsMachine
import org.usvm.machine.TsOptions
import org.usvm.machine.state.TsState
import org.usvm.ts.pbt.testResourcePath
import org.usvm.util.mkRegisterStackLValue
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DecisionRankingTest {
    @Test
    fun `new combination of known outcomes overrides HINT without dropping the ordinary state`() {
        val ranking = assertNotNull(DecisionRanking.create(scene, history))
        val novel = paths.getValue(true to false)
        val ordinary = paths.getValue(true to true)
        val selector = HintPathSelector<TsState, String, EtsStmt>(
            initial = listOf(novel, ordinary),
            active = { emptySet() },
            point = { it.currentStatement },
            crossed = { _, _ -> emptySet() },
            distances = { emptyMap() },
            prioritize = ranking::prefer,
            record = { _, _, _ -> },
        )

        val selected = selector.peek()
        selector.remove(selected)
        val remaining = selector.drain().toList()

        assertSame(novel, selected)
        assertEquals(listOf(ordinary), remaining)
        assertTrue(selector.isEmpty())
    }

    @Test
    fun `a positive tie keeps the fallback and completion retires only its pair`() {
        val onlyShortCircuit = history.copy(
            count = 1,
            hits = setOf(-2, -1),
            pairs = listOf(listOf(-2, -1)),
        )
        val ranking = assertNotNull(DecisionRanking.create(scene, onlyShortCircuit))
        val other = paths.getValue(true to false)
        val fallback = paths.getValue(true to true)
        val candidates = listOf(other, fallback)

        val tie = ranking.prefer(candidates, fallback)
        ranking.complete(fallback)
        val next = ranking.prefer(candidates, fallback)

        assertSame(fallback, tie)
        assertSame(other, next)
    }

    @Test
    fun `full mode distinguishes the left operand from the final if at the same source span`() {
        val full = assertNotNull(DecisionRanking.create(scene, history))
        val simpleHistory = history.copy(mode = "simple", hits = setOf(-1, 1), pairs = emptyList())
        val simple = assertNotNull(DecisionRanking.create(scene, simpleHistory))
        val singles = assertNotNull(DecisionRanking.create(scene, history.copy(mode = "single")))
        val control = assertNotNull(DecisionRanking.create(scene, history.copy(mode = "observe")))
        val rightFailed = paths.getValue(true to false)
        val shortCircuited = paths.getValue(false to false)
        val candidates = listOf(rightFailed, shortCircuited)

        val withBothSites = full.prefer(candidates, shortCircuited)
        val withoutLeftOperand = simple.prefer(candidates, shortCircuited)
        val withoutPairing = singles.prefer(candidates, shortCircuited)
        val withoutRanking = control.prefer(candidates, shortCircuited)

        assertSame(rightFailed, withBothSites)
        assertSame(shortCircuited, withoutLeftOperand)
        assertSame(shortCircuited, withoutPairing)
        assertSame(shortCircuited, withoutRanking)
    }

    @Test
    fun `OR records a true left operand when a negative input skips the right operand`() {
        val condition = "value < 0 || value > 10"
        val start = Files.readString(source).indexOf(condition)
        val end = start + condition.length
        val observed = history.copy(
            count = 1,
            sites = listOf(
                DecisionSite(id = 1, kind = "if", start = start, end = end),
                DecisionSite(id = 2, kind = "||", start = start, end = end),
            ),
            hits = setOf(2, 1),
            pairs = listOf(listOf(2, 1)),
        )
        val ranking = assertNotNull(DecisionRanking.create(scene, observed))
        val method = scene.projectClasses.flatMap { it.methods }.single { it.name == "eitherCondition" }
        // Both inputs return true. Only 12 evaluates the right operand.
        val shortCircuited = analyze(method, value = -1.0).single()
        val rightEvaluated = analyze(method, value = 12.0).single()

        val selected = ranking.prefer(listOf(rightEvaluated, shortCircuited), fallback = shortCircuited)

        assertSame(rightEvaluated, selected)
    }

    @Test
    fun `AND records a false left operand when a negative input skips the right operand`() {
        val observed = history.copy(
            count = 1,
            hits = setOf(-2, -1),
            pairs = listOf(listOf(-2, -1)),
        )
        val ranking = assertNotNull(DecisionRanking.create(scene, observed))
        val method = scene.projectClasses.flatMap { it.methods }.single { it.name == "bothConditions" }
        // Both inputs return false. Only 12 evaluates the right operand.
        val shortCircuited = analyze(method, value = -1.0).single()
        val rightEvaluated = analyze(method, value = 12.0).single()

        val selected = ranking.prefer(listOf(rightEvaluated, shortCircuited), fallback = shortCircuited)

        assertSame(rightEvaluated, selected)
    }

    @Test
    fun `cascade prefers more unseen outcomes when pair counts tie`() {
        val observed = history.copy(
            count = 1,
            hits = setOf(2, 1),
            pairs = listOf(listOf(2, 1)),
        )
        val pairs = assertNotNull(DecisionRanking.create(scene, observed))
        val cascade = assertNotNull(DecisionRanking.create(scene, observed.copy(mode = "cascade")))
        val twoNewOutcomes = paths.getValue(false to false)
        val oneNewOutcome = paths.getValue(true to false)
        val candidates = listOf(twoNewOutcomes, oneNewOutcome)

        val byPair = pairs.prefer(candidates, fallback = oneNewOutcome)
        val byOutcome = cascade.prefer(candidates, fallback = oneNewOutcome)

        assertSame(oneNewOutcome, byPair)
        assertSame(twoNewOutcomes, byOutcome)
    }

    @Test
    fun `cascade switches to pairs after completion and retires completed pairs too`() {
        val observed = history.copy(
            mode = "cascade",
            count = 1,
            hits = setOf(-2, -1),
            pairs = listOf(listOf(-2, -1)),
        )
        val cascade = assertNotNull(DecisionRanking.create(scene, observed))
        val fallback = paths.getValue(false to false)
        val newPair = paths.getValue(true to false)
        val newOutcomes = paths.getValue(true to true)
        val candidates = listOf(newPair, newOutcomes, fallback)

        val first = cascade.prefer(candidates, fallback)
        cascade.complete(first)
        val second = cascade.prefer(candidates, fallback)
        cascade.complete(second)
        val last = cascade.prefer(candidates, fallback)

        assertSame(newOutcomes, first)
        assertSame(newPair, second)
        assertSame(fallback, last)
    }

    @Test
    fun `ambiguous origins and transitions through unobserved outcomes are rejected`() {
        val ambiguous = history.copy(sites = history.sites.map { it.copy(kind = "if") })

        val ranking = DecisionRanking.create(scene, ambiguous)

        assertNull(ranking)
        assertFailsWith<IllegalArgumentException> { history.copy(hits = setOf(-2, -1, 2)) }
    }

    private companion object {
        val source = testResourcePath("/mapping/ShortCircuitBranchMappingFixture.ts")
        val scene by lazy {
            val file = loadEtsFileAutoConvert(source, provider = EtsIrProvider.TS_FRONTEND)
            EtsScene(listOf(file))
        }

        val history by lazy {
            val condition = "value > 0 && value < 10"
            val start = Files.readString(source).indexOf(condition)
            val end = start + condition.length
            // Deliberately put the outer if first. The left operand executes first in the CFG.
            DecisionHistory(
                sha256 = "a".repeat(64),
                inputHash = "b".repeat(64),
                count = 2,
                mode = "full",
                sites = listOf(
                    DecisionSite(id = 1, kind = "if", start = start, end = end),
                    DecisionSite(id = 2, kind = "&&", start = start, end = end),
                ),
                hits = setOf(-2, -1, 2, 1),
                pairs = listOf(listOf(-2, -1), listOf(2, 1)),
            )
        }

        fun analyze(method: EtsMethod, value: Double? = null): List<TsState> {
            val options = UMachineOptions(
                solverType = SolverType.YICES,
                stateCollectionStrategy = StateCollectionStrategy.ALL,
                stopOnCoverage = 0,
                removeCoveredEntryPoints = false,
            )
            val analysis = TsMachine(scene = scene, options = options, tsOptions = TsOptions()).use { machine ->
                machine.analyzeWithMetadata(
                    methods = listOf(method),
                    configureInitialState = { _, state ->
                        if (value != null) {
                            with(state.ctx) {
                                val input = state.memory.read(mkRegisterStackLValue(fp64Sort, idx = 1)).asExpr(fp64Sort)
                                state.pathConstraints += mkFpEqualExpr(input, mkFp(value, fp64Sort))
                            }
                        }
                    },
                )
            }

            assertFalse(analysis.engineFailed)
            assertFalse(analysis.timedOut)
            return analysis.states.toList()
        }

        // Use real terminal paths and identify their outcomes independently of the source mapper.
        val paths by lazy {
            val method = scene.projectClasses.flatMap { it.methods }.single { it.name == "bothConditions" }

            analyze(method).associateBy { state ->
                val path = state.pathNode.allStatements.toList().asReversed()
                val observations = path.zipWithNext().mapNotNull { (site, next) ->
                    if (site !is EtsIfStmt) return@mapNotNull null
                    val successors = method.cfg.successors(site)
                    assertTrue(next in successors)
                    next == successors.first()
                }
                assertEquals(2, observations.size)
                observations.first() to observations.last()
            }
        }
    }
}
