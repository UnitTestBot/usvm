package org.usvm.api

import org.jacodb.api.jvm.JcTypedMethod
import org.usvm.UConcreteExecutor
import org.usvm.api.util.JcTestStateResolver.ResolveMode
import org.usvm.machine.state.JcState
import org.usvm.machine.toTypedMethod
import org.usvm.test.api.UTest
import kotlin.time.Duration

/** Replays each pending path from its entry point, even if execution stopped inside a callee. */
class JcConcreteExecutor(
    private val executeTest: suspend (method: JcTypedMethod, test: UTest, timeout: Duration) -> Unit,
) : UConcreteExecutor<JcState> {
    override suspend fun execute(state: JcState, timeout: Duration) {
        val method = state.entrypoint.toTypedMethod()
        val test = createUTest(method, state, ResolveMode.MODEL)

        executeTest(method, test, timeout)
    }
}
