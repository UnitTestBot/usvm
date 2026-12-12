# USVM TypeScript FastCheck backend

`usvm-ts-fast-check` implements the backend-neutral contracts from `usvm-ts-pbt` with FastCheck. It owns
`FastCheckBackend`, the Node adapter, supervised process transport, c8 coverage collection, CLI, and packaged
runtime.

The public property model, validation, registries, coverage contracts and decoders, and property-to-EtsIR mapping
remain in [`usvm-ts-pbt`](../usvm-ts-pbt/README.md).

## Branch coverage boundary

One c8 execution produces the existing source-mapped Istanbul statement report and raw V8 ranges. The bounded
TypeScript branch converter reads those same raw ranges, the executed source snapshot, and the source map. It emits
ordered `if` arms only when the original TypeScript points map back exactly, each arm has a distinct V8 execution
point, and the arm counts add up to the count at the condition. An `if` without `else` uses either a terminating
true arm and a distinct false successor, or a following join whose execution count equals the condition count.
In the latter case the false count is the condition count minus the true count. Missing points, early exits and
throwing conditions that violate this conservation rule remain unknown.
Nested `if` statements are supported under those conditions. Ambiguous counts or ranges and unsupported constructs
produce diagnostics; exact statement mappings remain available.

Loops, `switch`, conditional expressions, logical short-circuit ranges, and function or script ranges are never
reinterpreted as `if` arms. The converter does not instrument the TypeScript program or execute it a second time.
The DSL's `BOTH` mode uses exact admitted coverage to guide the original property search as described below.

## PBT edge feedback in `BOTH`

`DslPropertyRunner.run(program, engine = PropertyEngine.BOTH, configuration = ...)` first runs FastCheck and then
passes its confirmed source edges to the same USVM analysis that searches for a violation of the author checks.
Coverage is enabled automatically in this mode. The predicate, domains and precondition keep their original roles;
coverage affects scheduling only and adds no constraints.

This mode collects V8 counters only during admitted predicate invocations, excluding the precondition, rejected
inputs, import initialization and shrinking trials. A synchronous worker handshake keeps synchronous precondition
and predicate calls uninterrupted. Each report carries a digest of the manifest and local TypeScript source files.
Absent, stale, unsupported and no-admission evidence produce distinct classifications. Only exact mapped `if` arms
provide known covered or uncovered edges; statement hits and missing branch records provide neither.

The deterministic selector alternates a nearest known-uncovered edge priority with a fair original-objective turn.
Covered prefixes stay in the graph. Full edge coverage stops the coverage objective while property exploration
continues; statement saturation does not stop a property search. Distances follow calls and active return sites and
are scheduling overapproximations, not claims of feasibility.
Configurations using state merging or selector loop bounds retain their existing selector with an explicit
unsupported-feedback diagnostic; this first policy does not silently bypass those controls.

When a completed property path crosses a new target, its input is replayed natively as a single explicit example:
no fallback generation and no shrinking. A rejected input, changed oracle result, incompatible source/runtime or
missing claimed edge leaves coverage unchanged. Confirmed additions immediately change subsequent selections in
the running machine. Exact branches first observed during replay also become eligible goals. Each edge has at most
two replay attempts with distinct inputs; failed targets remain listed
as uncovered after that limit. At least half of scheduling turns remain available to the original objective.

Inspect `run.symbolic?.edgeGuidance` for initial coverage/goals, actual selected states and traversed goals,
evidence revisions, replay outcomes/additions, remaining goals and diagnostics. Selection history is bounded to
4096 entries with an explicit omitted count. The five counters in `selectionCounts` include omitted turns.
Scheduled original turns and single-state coverage turns are counted separately. On a coverage turn with
multiple states, a missing goal counts as a fallback. Otherwise the selected state either agrees with the BFS
head or differs from it (a reroute). Each recorded coverage turn includes the pre-rotation `coverageTurnHeadId`.
This comparison describes the current queue. Use a separate sequential run to measure end-to-end gains.
Older artifacts have unknown counts.

`run.elapsedMillis` and `run.budgetMillis` report the shared wall-time
budget; replay entries report native replay costs. FastCheck receives at most one third of the total budget.
After frontend preparation, one third of the remaining time is reserved for final witness replay and shrinking;
feedback replays use at most one third of the symbolic allocation. Mapping, startup, search and replay use the
same monotonic deadline. Stop checks occur between interpreter steps and backend calls; an already-running solver
query, frontend conversion already in progress, or process shutdown can exceed the deadline and is included in
elapsed time. A frontend conversion is never started after the deadline; `symbolicSkippedDueToDeadline` reports
that no symbolic analysis ran, and `requireSuccess()` treats it as inconclusive.

The admitted collector covers the main Node isolate only. This slice does not infer relations, change PBT
generation, retain a session between separate runner calls or implement the repeated two-way campaign of #355.

Run the backend checks with:

```shell
env -u ARKANALYZER_DIR ETS_IR_PROVIDER=ts-frontend \
  ./gradlew --no-daemon :usvm-ts-fast-check:check
```

### Coverage from unfinished paths

In a coverage feedback campaign, set `completedInputLimit` above zero to retain bounded crossing
candidates. With `statementCoverageFeedback` enabled this also applies to exactly mapped, unhit
statements, including switch arms without an exact CFG edge. An original input captured at a
selected site may survive a later search cutoff. Completed inputs and the original violation
take precedence. Only a timely, admitted replay of the original predicate with a matching native
hit can confirm the goal. Inspect `symbolicGoalReplays` separately from completed symbolic inputs.

### Native replay order

For a `COVERAGE_FEEDBACK` campaign with positive `completedInputLimit`, set
`prioritizeNativeReplay: true` in the campaign file, use `--prioritize-native-replay` on the command line,
or pass the corresponding `runArtifact` argument.
Omitting it keeps eager validation of passing completions.

In priority mode a passing completion triggers live replay only when it crosses an available exact goal.
Live checks leave the validation reserve intact. A predicted violation goes directly to original witness
confirmation. A matching, confirmed and timely fault receipt may satisfy the same completed input with
`reusedConfirmation = true`, zero additional time and no duplicate coverage. The confirmation retains its
original checks and evidence.

With no original violation, unfinished crossings run in descending order of pending goal count before
deferred completions. Among these completions, inputs introducing a symbolic transition unseen in earlier
captured paths go first, followed by the remaining inputs in capture order. A transition is a pair of
consecutive original statements after the entry guard, excluding transient call wrappers. Only native
evidence changes coverage. The search cutoff, unrestricted search turns and per-goal attempt bound stay fixed.

`result.nativeReplayQueue` lists distinct completed inputs in verification priority order. Each entry gives
zero-based `inputIndices` into `result.symbolic.completedInputs` and an optional `replayIndex` into
`result.symbolicInputReplays`. A missing replay index marks unchecked work. Inspect the receipt's predictions,
admission, outcome, diagnostics and deadline flag for failures. The list describes priority, including already
executed live checks. Unfinished paths retain their separate decisions in `result.symbolic.edgeGuidance.replays`.
The existing capture limit bounds completed inputs and crossing candidates separately.
For both scheduling modes, `recordedAtMillis` gives the time since campaign start when a receipt became
available. It includes the concrete prefix and search. For a reused original it includes the full confirmation,
including any reduction. Use this field for chronological comparisons and `elapsedMillis` for each replay's cost.
Older artifacts have no queue or recording time. Rebuild Kotlin clients for the new optional fields.

### Limit on deferred native checks

In priority mode, set `maxDeferredNativeReplays` on the campaign file or runner, or pass
`--max-deferred-native-replays N`. The default leaves the queue unlimited within the existing deadline
and capture limit. Zero disables new post-search checks for inputs predicted to pass.
Negative values and limits outside priority mode are rejected.

Each new check of a distinct uncached input with only `HOLDS` predictions spends one attempt, even if it fails.
Live goal checks, unfinished crossings, original witness confirmation and inputs with any predicted
violation or conflicting predictions remain outside this allowance. Cached receipts stay available
even after the allowance runs out.

With an explicit limit, the artifact records `maxDeferredNativeReplays`. Inspect each
`result.nativeReplayQueue` entry's optional `deferredReplay` field.

* `ATTEMPTED` records a charged check. Follow `replayIndex` to inspect its actual outcome.
* `SKIPPED_BY_LIMIT` has no receipt and contributes no coverage. A skip alone leaves the campaign
  stop reason and exit code unchanged.
* An absent field means no limit decision was recorded. A deadline can still leave work unchecked.

### Skip duplicate passing inputs

Set `skipKnownPbtInputs: true` in a campaign file or runner, or pass `--skip-known-pbt-inputs`
with `--prioritize-native-replay`. This option defaults to off. Enable it for deterministic properties
when a fresh repeatability check of every passing input is unnecessary.

A deferred check can be skipped when every symbolic prediction for that input is `HOLDS` and
the same campaign already observed the exact input admitted and passing during PBT generation or
explicit examples. The comparison uses the full tagged tuple including zero signs and object key order.
It requires a successful concrete run with matching admitted-only coverage, manifest and entry module
hashes. USVM checks the local TypeScript coverage identity again before skipping. The identity does
not cover dependencies under node_modules or changes in ambient state. Missing or conflicting evidence
leaves the ordinary queue in effect. Only retained, fully captured observations can match.
Live goals, crossings, faults, conflicting predictions and canonical witness confirmation keep their checks.

A `SKIPPED_PBT_DUPLICATE` queue entry records the zero-based `pbtInputIndex` in
`result.concrete.observations.invocations`. It has no `replayIndex`, contributes no symbolic receipt or
coverage and spends no deferred attempt. Once the allowance runs out, `SKIPPED_BY_LIMIT` takes precedence.

### Symbolic solver controls for campaign files

Set the top-level `solverType` to `YICES` (default, with SymFPU) or `Z3`.
The optional `solverTimeoutMillis` limits each SMT check to a positive finite duration.
The default comes from `UMachineOptions` and is currently 1,000 ms. The campaign keeps its own deadline.

When the original symbolic engine runs, `result.symbolic.solverStatistics` records the backend,
limit and aggregate SMT check times, including setup and retries. The times exclude assertion building,
model decoding, type checks and Node. An SMT UNKNOWN can be followed by a successful retry.
`unresolvedPredicates` counts checks of the negated predicate that USVM could not classify.
`firstUnresolved` records the state and the half-open range of backend check indices for the first
such query. An empty range can occur without an SMT call. A long check alone does not establish a timeout.
Keep native receipts and their deadline checks separate from the status of the symbolic search.
