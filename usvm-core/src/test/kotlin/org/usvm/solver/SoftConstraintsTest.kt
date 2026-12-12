package org.usvm.solver

import io.ksmt.expr.KBitVec32Value
import io.ksmt.solver.KSolver
import io.ksmt.solver.KSolverStatus
import io.ksmt.solver.z3.KZ3Solver
import io.ksmt.utils.cast
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import org.usvm.UBoolExpr
import org.usvm.UBv32SizeExprProvider
import org.usvm.UComponents
import org.usvm.UComposer
import org.usvm.UContext
import org.usvm.USizeSort
import org.usvm.collection.array.length.UInputArrayLengthId
import org.usvm.collections.immutable.internal.MutabilityOwnership
import org.usvm.constraints.UPathConstraints
import org.usvm.memory.UReadOnlyMemory
import org.usvm.model.ULazyModelDecoder
import org.usvm.sizeSort
import org.usvm.types.single.SingleTypeSystem
import org.usvm.utils.ensureSat
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.INFINITE

private typealias Type = SingleTypeSystem.SingleType

open class SoftConstraintsTest {
    private lateinit var ctx: UContext<USizeSort>
    private lateinit var ownership: MutabilityOwnership
    private lateinit var softConstraintsProvider: USoftConstraintsProvider<Type, *>
    private lateinit var translator: UExprTranslator<Type, *>
    private lateinit var decoder: ULazyModelDecoder<Type>
    private lateinit var solver: USolverBase<Type>

    @BeforeEach
    fun initialize() {
        val components: UComponents<Type, USizeSort> = mockk()
        every { components.mkTypeSystem(any()) } returns SingleTypeSystem

        ctx = UContext(components)
        ownership = MutabilityOwnership()
        every { components.mkSizeExprProvider(any()) } answers { UBv32SizeExprProvider(ctx) }
        every { components.mkComposer(any()) } answers { { memory: UReadOnlyMemory<Type>, ownership: MutabilityOwnership -> UComposer(ctx, memory, ownership) } }

        softConstraintsProvider = USoftConstraintsProvider(ctx)

        every { components.mkSoftConstraintsProvider(any()) } returns softConstraintsProvider.cast()

        translator = UExprTranslator(ctx)
        decoder = ULazyModelDecoder(translator)

        val typeSolver = UTypeSolver(SingleTypeSystem)
        solver = USolverBase(ctx, KZ3Solver(ctx), typeSolver, translator, decoder, timeout = INFINITE)
    }

    @Test
    fun retryReturnsOnlyModelsOfTheOriginalQuery() = with(ctx) {
        val register = mkRegisterReading(idx = 0, bv32Sort)
        val constraint = mkEq(register, mkBv(42))
        val pc = UPathConstraints<Type>(ctx, ownership)
        pc += constraint

        val accepted = retryAfterUnknown(pc, constraint)
        val rejected = retryAfterUnknown(pc, constraint.not())

        assertSame(trueExpr, accepted.ensureSat().model.eval(constraint))
        assertIs<UUnknownResult<*>>(rejected)
        assertSame(trueExpr, solver.check(pc).ensureSat().model.eval(constraint))
    }

    @Test
    fun unresolvedHardQueryExcludesSoftChecksWithoutRetries() {
        val pc = UPathConstraints<Type>(ctx, ownership)
        val backend = mockk<KSolver<*>>(relaxed = true)
        every { backend.check(any()) } returns KSolverStatus.UNKNOWN
        var unresolved = 0
        val observed = USolverBase(
            ctx,
            backend,
            UTypeSolver(SingleTypeSystem),
            translator,
            decoder,
            timeout = INFINITE,
            onUnresolvedHardQuery = { unresolved++ },
        )

        val soft = observed.checkWithSoftConstraints(pc, softConstraints = emptyList())
        val afterSoft = unresolved
        val hard = observed.check(pc)

        assertIs<UUnknownResult<*>>(soft)
        assertEquals(0, afterSoft)
        assertIs<UUnknownResult<*>>(hard)
        assertEquals(1, unresolved)
    }

    private fun retryAfterUnknown(pc: UPathConstraints<Type>, hint: UBoolExpr) =
        KZ3Solver(ctx).use { backend ->
            var checks = 0
            val forced = object : KSolver<io.ksmt.solver.z3.KZ3SolverConfiguration> by backend {
                override fun check(timeout: kotlin.time.Duration): KSolverStatus {
                    checks++
                    return if (checks == 1) KSolverStatus.UNKNOWN else backend.check(timeout)
                }
            }
            var outcome: Boolean? = null
            val retry = object : USolverRetry {
                override fun nextRestriction() = hint

                override fun onRetryResult(foundModel: Boolean) {
                    outcome = foundModel
                }
            }

            var unresolved = 0
            val result = USolverBase(
                ctx = ctx,
                smtSolver = forced,
                typeSolver = UTypeSolver(SingleTypeSystem),
                translator = translator,
                decoder = decoder,
                timeout = INFINITE,
                retry = retry,
                onUnresolvedHardQuery = { unresolved++ },
            ).check(pc)

            assertEquals(2, checks)
            assertEquals(result is USatResult, outcome)
            assertEquals(if (result is UUnknownResult) 1 else 0, unresolved)
            result
        }

    @Test
    fun testItWorks() = with(ctx) {
        val fstRegister = mkRegisterReading(idx = 0, bv32Sort)
        val sndRegister = mkRegisterReading(idx = 1, bv32Sort)
        val expr = mkBvSignedLessOrEqualExpr(fstRegister, sndRegister)

        val pc = UPathConstraints<Type>(ctx, ownership)
        pc += expr

        val softConstraints = softConstraintsProvider.makeSoftConstraints(pc)
        val result = solver.checkWithSoftConstraints(pc, softConstraints).ensureSat()
        val model = result.model

        val fstRegisterValue = model.eval(fstRegister)
        val sndRegisterValue = model.eval(sndRegister)

        assertSame(fstRegisterValue, sndRegisterValue)
    }

    @Test
    @Disabled("How to count number of calls correctly?")
    fun expressionsCalculatesSoftConstraintsOnlyOnce() = with(ctx) {
        val fstRegister = mkRegisterReading(idx = 0, bv32Sort)
        val sndRegister = mkRegisterReading(idx = 1, bv32Sort)
        val thirdRegister = mkRegisterReading(idx = 2, bv32Sort)

        val fstExpr = mkBvSignedLessOrEqualExpr(fstRegister, sndRegister)
        val sndExpr = mkBvSignedLessOrEqualExpr(sndRegister, thirdRegister)
        val sameAsFirstExpr = mkBvSignedLessOrEqualExpr(fstRegister, sndRegister)

        val softConstraintsProvider = mockk<USoftConstraintsProvider<Type, *>>()

        every { softConstraintsProvider.provide(any()) } answers { callOriginal() }

        val pc = UPathConstraints<Type>(ctx, ownership)
        pc += fstExpr
        pc += sndExpr
        pc += sameAsFirstExpr

        val typeSolver = UTypeSolver<Type>(mockk())
        val solver: USolverBase<Type> =
            USolverBase(ctx, KZ3Solver(ctx), typeSolver, translator, decoder, timeout = INFINITE)

        val softConstraints = softConstraintsProvider.makeSoftConstraints(pc)
        val result = solver.checkWithSoftConstraints(pc, softConstraints).ensureSat()
        val model = result.model

        verify(exactly = 1) {
            softConstraintsProvider.transform(fstRegister)
            softConstraintsProvider.transform(sndRegister)
            softConstraintsProvider.transform(thirdRegister)
            softConstraintsProvider.transform(fstExpr)
            softConstraintsProvider.transform(sndExpr)
            softConstraintsProvider.transform(sameAsFirstExpr)

            softConstraintsProvider.provide(sndExpr)
        }

        verify(exactly = 2) {
            softConstraintsProvider.provide(fstExpr)
        }

        val fstEvaluated = model.eval(fstRegister)
        val sndEvaluated = model.eval(sndRegister)
        val thirdEvaluated = model.eval(thirdRegister)

        assertSame(fstEvaluated, sndEvaluated)
        assertSame(fstEvaluated, thirdEvaluated)
    }

    @Test
    fun softConflictingWithPathConstraints() = with(ctx) {
        val arrayType = IntArray::class
        val inputRef = mkRegisterReading(0, addressSort)
        val secondInputRef = mkRegisterReading(1, addressSort)
        val region = UInputArrayLengthId(arrayType, sizeSort)
            .emptyRegion()
            .write(inputRef, mkRegisterReading(3, sizeSort), guard = trueExpr, ownership)

        val size = 25

        val reading = region.read(secondInputRef)

        val pc = UPathConstraints<Type>(ctx, ownership)
        pc += reading eq size.toBv()
        pc += inputRef eq secondInputRef
        pc += (inputRef eq nullRef).not()

        val softConstraints = softConstraintsProvider.makeSoftConstraints(pc)
        val result = solver.checkWithSoftConstraints(pc, softConstraints).ensureSat()

        val model = result.model
        val value = model.eval(mkInputArrayLengthReading(region, inputRef))

        assertSame(size.toBv(), value)
    }

    @Test
    fun testUnsatCore() = with(ctx) {
        val arrayType = IntArray::class
        val inputRef = mkRegisterReading(0, addressSort)
        val region = UInputArrayLengthId(arrayType, sizeSort)
            .emptyRegion()
            .write(inputRef, mkRegisterReading(3, sizeSort), guard = trueExpr, ownership)

        val pc = UPathConstraints<Type>(ctx, ownership)
        pc += (inputRef eq nullRef).not()

        val softConstraints = softConstraintsProvider.makeSoftConstraints(pc)
        val result = solver.checkWithSoftConstraints(pc, softConstraints).ensureSat()

        val model = result.model
        val value = model.eval(mkInputArrayLengthReading(region, inputRef))

        assert((value as KBitVec32Value).intValue < 10)
    }

    @Test
    fun testSimpleComparisonExpression(): Unit = with(ctx) {
        val inputRef = mkRegisterReading(0, bv32Sort)
        val bvValue = 0.toBv()
        val expression = mkBvSignedLessOrEqualExpr(bvValue, inputRef).not()

        val pc = UPathConstraints<Type>(ctx, ownership)
        pc += expression

        val softConstraints = softConstraintsProvider.makeSoftConstraints(pc)
        val result = solver.checkWithSoftConstraints(pc, softConstraints).ensureSat()

        val model = result.model
        model.eval(expression)
    }
}
