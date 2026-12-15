# Interval queries after a sequence of edits

The concrete oracle is [hexsprite/intervaltree's integer model check](https://github.com/hexsprite/intervaltree/blob/18e64b40b669197018e53cdae347f86fa7d69300/src/modelCheck.test.ts). Each execution creates a fresh interval tree and the author's array model. The commands compare canonical interval contents including data, call tree verification after chopping, and compare clipped search results and first matches, including an even-start filter.

## Scope

The experiment fixes the command schedule to three insertions, a chop, three insertions, a chop, two insertions, a chop and an insertion. The same query is then passed to `SearchByLengthStartingAtCommand`, `FindOneByLengthStartingAtCommand` and `FindOneWithFilterCommand`. This gives 15 commands. The upstream command classes, checks and `fc.modelRun` predicate execute directly. The schedule and shared query specialize the author's broader randomized `fc.commands` distribution.

The 12 setup inputs come from the original `intervalArbitrary`. An index in the serialized trace restores the original `DATA_POOL` reference, including its shared object. The query uses the author's generator for a positive signed 32-bit minimum length and a signed 32-bit starting point. The adapter supplies the three Vitest matchers used here via Node strict assertions. Removal and hashing are outside this trace and fail explicitly if called.

Before the three queries, the adapter reads the interval bounds through the tree's public API. This read contributes no coverage. Each row `[a, b]` defines a potential intermediate observation `b - max(a, startingAt) - minLength`. The state-aware control picks starts at stored endpoints, midpoints, just before an end, or at the sampled point, with exact lengths and adjacent lengths. Only the full execution can detect a discrepancy. The full symbolic client also includes the actual command bodies. It unrolls the sequence and substitutes primitive and string-array comparisons for Vitest.

## Checks

Install the sibling fast-check adapter dependencies and run these commands here with Node 22.

```sh
node fetch.cjs --history
INTERVAL_HISTORY=1 node --test subject.test.cjs
```

The fetcher checks SHA-256 before accepting a source. Omitting both `--history` and `INTERVAL_HISTORY=1` runs the current revision only. The uninstrumented replay and the branch-instrumented replay agreed on 80 smoke samples. Instrumentation counts outcomes of source `if` conditions in production files, excluding the array model and test assertions.

## Historical check and edits

The optional test uses the current command assertions and array model with two authentic tree implementations. It reproduces the [ordering error before the fix](https://github.com/hexsprite/intervaltree/tree/a774746dd38c0c38de8330cb09ad9a03a4b0f804) and passes after [686140c7](https://github.com/hexsprite/intervaltree/commit/686140c7063d555c913fe69c00d60800fee59bab). Clipping several intervals to the same start can make their original traversal order incompatible with the required increasing end order. The historical test suite itself sorted the ends before comparison.

This is a retrospective smoke check. Seed 20261213, setup index 1 and state-aware query index 30 yield a minimum length of 1 at 1688966020. The witness was chosen during validation and stays outside campaign scores. On setup index 0 the state-aware control also detected all four single edits. Consequently these checks provide no evidence of superiority over that generator.

| Edit | Change |
| --- | --- |
| strict-length | Exclude exact fits from the list query. |
| prune-exact-fit | Prune a subtree when its remaining length equals the requested minimum. |
| skip-tied-child | Skip the right subtree when its earliest start equals the requested start and a candidate exists. |
| unsorted-after-clip | Omit the final ordering step, recreating the historical issue on current sources. |

The first three edits are synthetic. Detection of the fourth edit in the current revision and reproduction on the historical checkout measure different events.
