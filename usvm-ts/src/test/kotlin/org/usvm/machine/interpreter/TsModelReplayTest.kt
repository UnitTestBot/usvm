package org.usvm.machine.interpreter

import org.jacodb.ets.model.EtsBooleanType
import org.jacodb.ets.model.EtsClassSignature
import org.jacodb.ets.model.EtsMethodImpl
import org.jacodb.ets.model.EtsMethodSignature
import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.model.EtsStmt
import org.jacodb.ets.model.EtsType
import org.junit.jupiter.api.AfterEach
import org.usvm.NULL_ADDRESS
import org.usvm.UBoolExpr
import org.usvm.UMachineOptions
import org.usvm.collections.immutable.internal.MutabilityOwnership
import org.usvm.forkblacklists.UForkBlackList
import org.usvm.machine.TsComponents
import org.usvm.machine.TsContext
import org.usvm.machine.state.TsState
import org.usvm.machine.types.TsTypeSystem
import org.usvm.model.UIndexedMockEagerModel
import org.usvm.model.UModelBase
import org.usvm.model.URegistersStackEagerModel
import org.usvm.model.UTypeModel
import org.usvm.util.EtsHierarchy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Prepared interpreter states isolate fork and probe behavior from the property runner. */
class TsModelReplayTest {
    private val scene = EtsScene(projectFiles = emptyList())
    private val typeSystem = TsTypeSystem(scene, typeOperationsTimeout = 1.seconds, hierarchy = EtsHierarchy(scene))
    private var checks = 0
    private val components = TsComponents(
        typeSystem = typeSystem,
        options = UMachineOptions(useSolverForForks = false),
        solverQueryObserver = { checks++ },
    )
    private val ctx = TsContext(scene = scene, components = components)
    private val state = TsState(
        ctx = ctx,
        ownership = MutabilityOwnership(),
        entrypoint = EtsMethodImpl(
            signature = EtsMethodSignature(
                enclosingClass = EtsClassSignature.UNKNOWN,
                name = "predicate",
                parameters = emptyList(),
                returnType = EtsBooleanType,
            ),
        ),
        maxStringLength = 0,
    )
    private val blacklist = UForkBlackList.createDefault<TsState, EtsStmt>()
    private val condition: UBoolExpr = ctx.mkRegisterReading(idx = 0, sort = ctx.boolSort)
    private val opposite = ctx.mkNot(condition)
    private val positive = model(ctx.trueExpr)
    private val negative = model(ctx.falseExpr)

    @AfterEach
    fun closeContext() {
        components.close()
        ctx.close()
    }

    @Test
    fun `replay only follows the witnessed side and normal siblings still fork`() {
        val normal = state.clone()
        state.followModels = true
        state.models = listOf(negative)
        normal.models = state.models
        val replay = state.createStepScope(blacklist)
        val ordinary = normal.createStepScope(blacklist)

        val taken = replay.fork(condition)
        ordinary.fork(condition)

        assertNull(taken)
        assertTrue(replay.stepResult().originalStateAlive)
        assertTrue(replay.stepResult().forkedStates.none())
        assertEquals(listOf(opposite), state.pathConstraints.softConstraintsSourceSequence.toList())
        assertFalse(normal.followModels)
        assertEquals(1, ordinary.stepResult().forkedStates.count())
        assertEquals(0, checks)
    }

    @Test
    fun `models split at the decision and clones retain replay mode`() {
        val secondPositive = model(ctx.trueExpr)
        state.models = listOf(negative, positive, secondPositive)
        state.followModels = true
        val scope = state.createStepScope(blacklist)

        scope.fork(condition)
        val sibling = scope.stepResult().forkedStates.single()

        assertEquals(listOf(positive, secondPositive), state.models)
        assertEquals(listOf(negative), sibling.models)
        assertEquals(listOf(condition), state.pathConstraints.softConstraintsSourceSequence.toList())
        assertEquals(listOf(opposite), sibling.pathConstraints.softConstraintsSourceSequence.toList())
        assertTrue(sibling.followModels)
        assertFalse(sibling.modelReplayIncomplete)
        assertEquals(0, checks)
    }

    @Test
    fun `multi-way replay keeps original for first witnessed arm and skips gaps`() {
        state.models = listOf(positive, negative)
        state.followModels = true
        val scope = state.createStepScope(blacklist)
        val reached = mutableListOf<TsState>()
        val remember: TsState.() -> Unit = { reached.add(this) }
        val unexpected: TsState.() -> Unit = { error("Unwitnessed branch") }

        scope.forkMulti(listOf(ctx.falseExpr to unexpected, opposite to remember, condition to remember))

        assertSame(state, reached.first())
        assertSame(scope.stepResult().forkedStates.single(), reached.last())
        assertEquals(listOf(negative), state.models)
        assertEquals(listOf(positive), reached.last().models)
        assertEquals(listOf(opposite), state.pathConstraints.softConstraintsSourceSequence.toList())
        assertEquals(listOf(condition), reached.last().pathConstraints.softConstraintsSourceSequence.toList())
        assertEquals(0, checks)
    }

    @Test
    fun `probing never imports a different input and an unmatched assertion ends only the replay`() {
        state.models = listOf(positive)
        state.followModels = true
        val scope = state.createStepScope(blacklist)

        val unmatched = scope.checkSat(opposite)
        val matched = scope.checkSat(condition)
        val result = scope.assert(opposite)

        assertNull(unmatched)
        assertNotNull(matched)
        assertEquals(listOf(condition), matched.pathConstraints.softConstraintsSourceSequence.toList())
        assertNull(result)
        assertTrue(scope.isDead)
        assertEquals(listOf(positive), state.models)
        assertFalse(state.pathConstraints.isFalse)
        assertEquals(0, checks)
    }

    @Test
    fun `missing and undecided models are reported without taking either side`() {
        val undecided = model(ctx.mkRegisterReading(idx = 1, sort = ctx.boolSort))
        for (models in listOf(emptyList(), listOf(undecided))) {
            val attempt = state.clone()
            attempt.models = models
            attempt.followModels = true
            val scope = attempt.createStepScope(blacklist)

            scope.fork(condition)

            assertTrue(attempt.modelReplayIncomplete)
            assertTrue(scope.isDead)
            assertFalse(attempt.pathConstraints.isFalse)
            assertTrue(scope.stepResult().forkedStates.none())
            assertEquals(0, checks)
        }
    }

    private fun model(value: UBoolExpr): UModelBase<EtsType> {
        val nullRef = ctx.mkConcreteHeapRef(NULL_ADDRESS)
        return UModelBase(
            ctx = ctx,
            stack = URegistersStackEagerModel(nullRef, registers = mapOf(0 to value)),
            types = UTypeModel(typeSystem, typeRegionByAddr = emptyMap()),
            mocker = UIndexedMockEagerModel<Any>(nullRef, values = emptyMap()),
            regions = emptyMap(),
            nullRef = nullRef,
        )
    }
}
