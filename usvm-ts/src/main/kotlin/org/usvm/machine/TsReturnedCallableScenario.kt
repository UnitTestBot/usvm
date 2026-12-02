package org.usvm.machine

import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsStmt
import org.usvm.machine.state.TsState

/** Ordered entry arguments feed the receiver constructor, source factory, and detached returned callable. */
class TsReturnedCallableScenario internal constructor(
    val factory: EtsMethod,
    val constructorArgumentCount: Int,
    val factoryArgumentCount: Int,
    val callableArgumentCount: Int,
    private val invocationSite: EtsStmt,
) {
    /** A scheduled call at the frontier is insufficient evidence that the body was entered. */
    fun enteredCallable(state: TsState): EtsMethod? {
        var successor: EtsStmt? = null
        for (statement in state.pathNode.allStatements) {
            val call = statement as? TsConcreteMethodCallStmt
            if (call != null && call.returnSite === invocationSite) {
                val method = call.callee
                return method.takeIf { successor?.location?.method === method }
            }
            successor = statement
        }
        return null
    }
}
