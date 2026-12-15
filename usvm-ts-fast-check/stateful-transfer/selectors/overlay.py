from pathlib import Path
import sys

root = Path(sys.argv[1])
out = root / 'patched'
out.mkdir(exist_ok=True)
guide = 'UsvmEdgeGuidance.kt'
engine = 'TsInterpreter.kt'
text = (root / 'base' / guide).read_text()
text = text.replace('import kotlin.random.Random', 'import org.jacodb.ets.utils.callExpr\nimport kotlin.random.Random')
text = text.replace('return EdgePathSelector(initialStates.values, graph)', '''return when (Trial.arm) {
            "MIX", "NURS" -> EdgePathSelector(initialStates.values, graph)
            else -> DirectedSelector(initialStates.values, graph)
        }''')
text = text.replace('val originalTurn = turn % 2L == 1L', '''Trial.steps++
            if (Trial.arm == "NURS") return coverage.peek()
            val originalTurn = turn % 2L == 1L''')
marker = '    private inner class EdgePathSelector('
text = text.replace(marker, Path('Selector.kt.inc').read_text() + '\n' + marker)
(out / guide).write_text(text)
ts = (root / 'base' / engine).read_text()
mark = 'private val forkBlackList: UForkBlackList<TsState, EtsStmt> = UForkBlackList.createDefault()'
assert ts.count(mark) == 1
ts = ts.replace(mark, '''private val forkBlackList = object : UForkBlackList<TsState, EtsStmt> {
        override fun shouldForkTo(state: TsState, stmt: EtsStmt): Boolean =
            org.usvm.ts.pbt.usvm.Trial.keep(state, stmt)
    }''')
(out / engine).write_text(ts)
