# USVM TypeScript property-based testing

`usvm-ts-pbt` is the backend-neutral Kotlin layer between property-based testing backends and USVM. It owns the
property model, validation, registries, coverage contracts and decoders, and property-to-EtsIR mapping. The first
concrete backend lives in [`usvm-ts-fast-check`](../usvm-ts-fast-check/README.md).

See [`usvm-ts-fast-check/DESIGN.md`](../usvm-ts-fast-check/DESIGN.md) for the FastCheck process boundary and runtime
packaging.

## Native Kotlin property tests

The `org.usvm.ts.pbt.dsl` API defines properties inside ordinary Kotlin tests. Add `usvm-ts-fast-check` to the test
classpath for the runner; the expression model and compiler live in `usvm-ts-pbt`.

```kotlin
import org.junit.jupiter.api.Test
import org.usvm.ts.pbt.dsl.*

class CalculatorTest : TsPropertyTest(sourceRoot = "src") {
    @Test
    fun `addition properties`() = property {
        val sum = function<(Double, Double) -> Double>(module = "calculator.ts", exportName = "add")
        val a by int(min = -100, max = 100)
        val b by int(min = -100, max = 100)

        check(name = "addition") { sum(a, b) equalTo (a + b) }
        check(name = "commutativity") { sum(a, b) equalTo sum(b, a) }
    }
}
```

The referenced export stays in the original TypeScript source. Function signatures use `Double` for JavaScript
numbers, `Boolean`, and `String`, with zero to three parameters. `int` narrows the input domain to signed 32-bit
integer values; its expressions remain JavaScript binary64, including fractional division and arithmetic results
outside the input range. `number(min = ..., max = ..., allowNaN = ...)`, `boolean()`, and bounded `string()` inputs
are also available. Numeric literals use `number(value)`.

Use `equalTo`/`notEqualTo` for JavaScript strict equality, `lessThan`/`lessOrEqual`/`greaterThan`/`greaterOrEqual` for
numeric comparisons, and `and`/`or`/`!` for boolean expressions. Arithmetic supports `+`, `-`, `*`, `/`, and `%`.
Kotlin `==` is rejected because it cannot construct a boolean expression tree. Host Kotlin control flow is not
translated: the declaration block builds expressions and does not run the TypeScript functions.

`assume { b notEqualTo 0 }` admits inputs before execution. Conditions use only inputs, constants, and operators.
`val result by value(sum(a, b))` binds a value evaluated once after admission and before the checks. Declare inputs,
admission conditions, shared values, and checks in that order. Checks retain their declaration order and stop at
the first violation; shrinking preserves the selected check identity.

`TsPropertyTest` defaults to FastCheck. Select `engine = PropertyEngine.USVM` or `PropertyEngine.BOTH` in its
constructor or on an individual `property` call. Set `configuration = PropertyRunConfiguration(...)` at either
level for seed, run count, timeout, explicit examples, and replay path. Replay requires the same property and source
code. An assertion failure includes the check name, Kotlin file and line, minimized inputs, operand values, seed,
and replay path. Incomplete execution throws `DslPropertyExecutionError`, separately from a demonstrated violation.

For reusable properties, `defineProperty(id = "calculator.add") { ... }` returns an immutable program and
`DslPropertyRunner(sourceRoots = ...).run(program = ..., engine = ..., configuration = ...)` returns concrete and
symbolic outcomes separately. Call `requireSuccess()` for ordinary test assertions. Symbolic candidates are
validated and minimized through the same concrete backend; an unsuccessful bounded search is not a proof.

The runner copies local `.ts`/`.ets` source trees into a private temporary project, excluding `node_modules`, `.git`,
`.gradle`, and `build`, and generates its entry points there. It removes that project after execution and does not
write into the original source tree. The initial DSL supports synchronous primitive signatures and local source
imports; installed dependency trees and project-specific TypeScript build configurations are not copied. Existing
`PropertyDefinition` APIs remain available for their wider supported domains and concrete execution modes.

The returned compiled property retains the author expression tree, Kotlin call sites, check IDs, and every
generated expression occurrence with UTF-16 coordinates. Kotlin call sites currently provide file and line;
column information is unavailable without compiler metadata. Observations and inferred hypotheses do not replace
author checks.

## Kotlin property model

```kotlin
val property = PropertyDefinition(
    id = PropertyId("array.reverse-twice"),
    inputs = listOf(
        PropertyInput(
            name = "values",
            domain = ArrayDomain(
                element = IntegerDomain(min = -100, max = 100),
                minLength = 0,
                maxLength = 20,
            ),
        ),
    ),
    predicate = TypeScriptEntryPoint(
        module = "properties/arrays.ts",
        exportName = "reverseTwicePreservesValues",
    ),
)
```

Input order is significant because TypeScript parameters are positional. The referenced function remains in the
user's TypeScript source tree:

```typescript
export function reverseTwicePreservesValues(values: number[]): boolean {
  return values.toReversed().toReversed().every((value, index) => value === values[index]);
}
```

| Domain           | Semantics and defaults                                                                             |
| ---------------- | -------------------------------------------------------------------------------------------------- |
| `BooleanDomain`  | JavaScript booleans                                                                                |
| `IntegerDomain`  | Inclusive signed 32-bit range; defaults to `Int.MIN_VALUE..Int.MAX_VALUE`                          |
| `NumberDomain`   | ECMAScript binary64; defaults to both infinities and `allowNaN = true`; bounded domains reject NaN |
| `StringDomain`   | Arbitrary UTF-16 code units; length is JavaScript `String.length`; defaults to `0..10`             |
| `ConstantDomain` | One tagged JavaScript primitive                                                                    |
| `OptionalDomain` | Nested domain plus exactly `undefined` or `null` as the nil value                                  |
| `TupleDomain`    | Non-empty ordered recursive domains                                                                |
| `ArrayDomain`    | Recursive element domain; defaults to length `0..10`                                               |

`JsConcreteValue` is a lossless tagged representation used for examples and counterexamples. It preserves
`undefined`, `null`, NaN, infinities, negative zero, and nested arrays.

The normative behavior of inputs, preconditions, predicates, mutation isolation, projection, search, and replay is
defined once in the [property execution contract](PROPERTY_EXECUTION_CONTRACT.md).

## Execute a property

`FastCheckBackend` accepts TypeScript source roots and loads `.ts` entry points directly. User projects do not
need a separate TypeScript compilation step or a path to the private adapter.

```kotlin
val backend = FastCheckBackend(
    sourceRoots = listOf(Path.of("/workspace/packages/core/src")),
)

val result = backend.run(
    property = property,
    configuration = PropertyRunConfiguration(
        seed = 42,
        numRuns = 1_000,
        timeoutMillis = 30_000,
    ),
)
```

The defaults are 100 successful runs and a 60-second timeout. Configuration also supports replay paths and
positional explicit examples. `PropertyRunResult` contains the property ID, status, actual seed, replay path,
counterexample, run/skip/shrink counts, failure details, elapsed time, and optional per-property coverage.

Predicate falsification, discard-budget exhaustion, and a timeout reported by fast-check are completed `FAILURE`
results with distinct `PropertyFailureKind` values. Only `PROPERTY` denotes a candidate violation;
`PRECONDITION_EXHAUSTED` and `TIMEOUT` do not. Invalid input, entry-point contract, process, and transport failures
throw `PbtBackendException`.

Generation, replay, explicit examples, checking, and shrinking use the same invocation path and follow the
[property execution contract](PROPERTY_EXECUTION_CONTRACT.md).

### Numeric sampling profiles

Leave `PropertyRunConfiguration.inputSampling` unset for ordinary generation. `PropertyInputSampling.RELATED_NUMBERS`
also samples shared values and nearby pairs. `PropertyInputSampling.SOURCE_NEIGHBORS` mixes that generator with
values from numeric literals in the TypeScript sources. It can replace one numeric argument or repeat a shared
literal across numeric arguments, optionally shifting one argument by exactly 1 in either direction. It tries
both signs, filters by the declared domain, excludes negative zero from integer inputs, and keeps up to 256
eligible anchors per range. The independent generator remains reachable. Explicit examples, joint generators
and properties without top-level integer or number inputs keep their usual behavior.

The source profile scans the **whole predicate and precondition modules**, including code outside their
entry points. It follows static relative TypeScript imports and re-exports breadth first in source order
within each importing root. It skips type-only dependencies and declaration files. Package names, path
aliases and dynamic loads are outside this scan. The scan limits are 64 queued module paths, 4 MiB of
source bytes and 4,096 distinct finite magnitudes. Oversized modules are skipped.

`PropertyRunResult.sourceSampling` lists the inspected files in order with their zero-based canonical
source-root index, relative path and SHA-256. `truncated` signals that a scan limit was reached. The report
describes generator inputs. It cannot establish runtime reachability or attribute a hit to symbolic search.
For seed/path replay keep the same sampler, examples, source bytes and resolution order. Charge source
scanning to the run budget. Compare a hybrid with full-budget PBT using the same profile and check that the
two runs share the same generation prefix before assigning any gain to USVM.

External symbolic candidates use `ExternalWitnessBackend.confirmWitness` to confirm the original oracle and
reduce the same target through native FastCheck shrinking. See the [external witness contract](EXTERNAL_WITNESS_REPLAY.md)
for admission/classification, guarded executable bindings, scheduler evidence, reproduction, and remaining #398 integration.

## Per-property TypeScript coverage

Coverage is a backend capability, not part of `PropertyDefinition` or `PropertyManifest`.
`PropertyBasedTestingBackend.coverageCapability` exposes the backend identity, backend version, and collector
before execution. `FastCheckBackend` reports c8 10.1.3. An unsupported backend reports
`coverage.unsupported` explicitly.

Kotlin requests coverage for one run through `PropertyRunConfiguration`:

```kotlin
val result = backend.run(
    property = property,
    configuration = PropertyRunConfiguration(
        seed = 42,
        coverageRequest = PropertyCoverageRequest(
            scopes = setOf(CoverageScope.SOURCE_UNDER_TEST),
            includePatterns = listOf("packages/core/**/*.ts"),
            excludePatterns = listOf("**/*.generated.ts"),
        ),
    ),
)
```

The default scope is `SOURCE_UNDER_TEST`. Available scopes are:

| Scope                        | Files retained after source-map remapping                                 |
| ---------------------------- | ------------------------------------------------------------------------- |
| `SOURCE_UNDER_TEST`          | Files below a source root except exact predicate and precondition modules |
| `PROPERTY_ENTRY_POINTS`      | Exact predicate and optional precondition modules                         |
| `GENERATED_BACKEND_WRAPPERS` | Files in the private adapter runtime outside `node_modules`               |
| `DEPENDENCIES`               | Executed files below `node_modules`                                       |

Include and exclude globs operate on original remapped paths, use `/` separators, and support `*`, `?`, and `**`.
An empty include list retains every file in a selected scope; exclude rules always win.

For every requested property Kotlin creates a unique c8 workspace, runs the private adapter as
`node c8.js ... node execution-cli.js`, decodes `coverage-final.json`, and removes the workspace. This isolation
prevents coverage from one property contaminating another. The adapter inherits the caller's current directory,
while an explicit empty c8 configuration prevents project-local c8 settings from altering collection. A falsified
property remains a completed Node run, so its artifact preserves coverage collected before falsification.

Before starting c8, Kotlin probes the configured Node executable once. Versions older than 18.18 are rejected with
`coverage.runtime.unsupported`; an unavailable or unparseable version uses `coverage.runtime.version-unavailable`.
The verified version is recorded in the artifact provenance without a second probe.

The artifact has kind `NODE_SOURCE` and contains backend/property identity, c8 and Node provenance, canonical
source roots, the original request, and deterministic per-file statement, function, and branch hits. Lines are
one-based and columns are zero-based, following Istanbul. Node source coverage remains separate from future EtsIR
replay coverage.

Missing or malformed reports use `coverage.report.missing` and `coverage.report.invalid`. Reports larger than
64 MiB are rejected as invalid before they are read. JavaScript below a TypeScript source root that c8 could not
remap produces `coverage.source-map.missing` or `coverage.source-map.invalid`; a missing packaged c8 runtime
produces `coverage.collector.not-found`.

## Property-to-EtsIR mapping

`PropertyEtsMapper` combines a backend-neutral `PropertyManifest`, an `EtsScene`, and optional
`PropertyCoverageArtifact` into one `PropertyEtsMappingArtifact` per property:

```kotlin
val mapping = PropertyEtsMapper(
    scene = etsScene,
    sourceRoots = sourceRoots,
).map(
    manifest = property.toManifest(),
    coverage = result.coverage,
)
```

Predicate and optional precondition exports are resolved independently, including named and bare-star TypeScript
re-exports and extensionless `.ts`, `.ets`, `.d.ts`, and directory-index module paths. Direct function exports map
only to file-level EtsIR methods; namespace-star exports are not treated as functions, bare-star exports do not
forward `default`, explicit runtime exports take precedence over bare-star exports, and duplicate re-export paths
to the same method collapse to one target. Type-alias exports do not mask bare-star runtime exports. The current
EtsIR export model preserves `isTypeOnly` independently of the declaration kind, so type-only named and star
re-exports do not mask a bare-star runtime fallback.
Every resolved entry point has explicit receiver, ordered input, and result bindings. The receiver uses stack slot
zero and property inputs follow it in manifest order. A coverage artifact for another property is rejected rather
than combined with the manifest.

Existing source roots and files are canonicalized through real paths, so symlinked frontend inputs align with
backend coverage; an unresolvable root is `UNSUPPORTED`. Istanbul's one-based lines and zero-based columns become
zero-based half-open ranges with UTF-16 offsets, matching TypeScript and EtsIR source spans. Recognized TypeScript
line terminators are CRLF, lone CR, LF, Unicode line separator (`U+2028`), and Unicode paragraph separator
(`U+2029`).
Statement ranges are compared with `EtsSourceSpan` origins. Several normalized EtsIR statements sharing one exact
origin remain one `EXACT` mapping with several targets; several distinct origins inside a covered range are
`AMBIGUOUS`.

Binary Istanbul branches map to `EtsIfStmt`. Arm zero is the true CFG successor and arm one is the false successor,
as recorded by `EtsMappingProvenance`. Other branch shapes are `UNSUPPORTED`; the mapper does not guess switch,
logical-expression, or backend-specific arm semantics.

Only one EtsIR condition from one source candidate is an `EXACT` branch mapping. Multiple conditions are
`AMBIGUOUS` even when they share one source origin, because a short-circuit expression can lower to conditions with
different CFG semantics.

The pinned c8/V8 collector reports one-arm `branch` records, which therefore remain unsupported for CFG-edge
mapping; statement coverage from the same artifact remains usable.

| Status        | Meaning                                                                                                                                             |
| ------------- | --------------------------------------------------------------------------------------------------------------------------------------------------- |
| `EXACT`       | One source identity was established; normalized statements may produce several EtsIR targets with that shared identity.                             |
| `AMBIGUOUS`   | Several entry points, source origins, source candidates, or branch conditions match, and every candidate is preserved.                              |
| `UNMAPPED`    | The input is supported, but no EtsIR target matches it.                                                                                             |
| `UNSUPPORTED` | The input cannot be interpreted safely, for example because coverage, source text, origins, coordinates, bindings, or branch shape are unsupported. |

Stable mapping diagnostics include `mapping.entry-point.unmapped`, `mapping.entry-point.ambiguous`,
`mapping.entry-point.bindings.unsupported`, `mapping.coverage.unavailable`,
`mapping.coverage.property-id.mismatch`, `mapping.statement.unmapped`, `mapping.statement.ambiguous`,
`mapping.branch.unmapped`, `mapping.branch.ambiguous`, `mapping.branch.shape.unsupported`,
`mapping.branch.cfg.unsupported`,
`mapping.source.unavailable`, `mapping.source.location.unsupported`, and
`mapping.source-origins.unsupported`, and `mapping.source-root.unsupported`. Backend provenance is preserved
separately from mapping provenance and
backend diagnostics are copied without reinterpretation.

## USVM projection and property search

`UsvmProjectionCapabilityResolver` compares the declared domains with the exact EtsIR parameter bindings.
Booleans, bounded integers and numbers, supported primitive constants, optional domains, bounded tuples, and
nested bounded arrays are projected by `UsvmDomainProjector`. Strings contain symbolic UTF-16 code units, including
lone surrogates, and use private backing storage. Candidates are reconstructed from the initial input memory,
including nested arrays and dynamic payloads, so predicate mutations do not overwrite the input witness.
Incompatible EtsIR types and inputs above the configured string or collection bounds are rejected with stable
diagnostics before allocation. Search caps these bounds by the engine's array capacity.

`UsvmPropertySearcher` evaluates the mapped precondition and predicate in one symbolic state. A false precondition
is `PRECONDITION_REJECTED` when it excludes the complete projected domain. A precondition exception or non-boolean
result is `PROPERTY_ERROR`. Predicate `false` and escaping predicate exceptions are `VIOLATION_REACHED`, while a
non-boolean predicate is `PROPERTY_ERROR`. Timeout, solver uncertainty, unsupported execution, engine failure, and
input-resolution failure retain distinct statuses and are never treated as proof. A reached target and any resolved
inputs remain attached when another explored path ends with unsupported execution or an engine failure. TypeScript
exception handlers use the interpreter's catch semantics; escaping exceptions remain predicate violations.

The shared fixture in `usvm-ts-fast-check/src/test/resources/properties/contract/PropertyExecutionContract.ts` is
executed by both
`FastCheckBackend` and the single USVM search path. It covers precondition admission, rejection, exception and
non-boolean results, plus false, throwing, literal-boolean-typed, never-typed, and non-boolean predicates. A shared
mutation regression also verifies that a USVM candidate is reconstructed from the input before predicate mutation
and reproduces through fast-check. Special values, alias preservation, mutation isolation, shrinking, and replay
remain covered at the concrete invocation boundary.

## Registries and CLI

The CLI loads Kotlin property registries through `ServiceLoader`:

```kotlin
class ExamplePropertyRegistryProvider : PropertyRegistryProvider {
    override val registryId: String = "example"

    override fun load(): PropertyRegistry = PropertyRegistry(
        listOf(arrayReverseTwiceProperty, anotherProperty),
    )
}
```

Register the provider in
`META-INF/services/org.usvm.ts.pbt.registry.PropertyRegistryProvider` using its fully qualified class name. Put the
provider JAR on the application classpath, then run:

```shell
java -cp '/opt/usvm-ts-fast-check/lib/*:/workspace/example-properties.jar' \
  org.usvm.ts.pbt.cli.FastCheckCliKt \
  --source-root /workspace/packages/core/src \
  --registry example \
  --property array.reverse-twice \
  --seed 42 \
  --num-runs 1000 \
  --coverage \
  --coverage-scope source-under-test \
  --coverage-exclude '**/*.generated.ts'
```

Use `--help` for the complete option list. `--source-root` and `--registry` are repeatable. Without `--registry`,
all providers run in registry-ID order; without `--property`, all selected properties run in registry order.
Replay paths and explicit examples require exactly one selected property.

`--coverage` enables collection. `--coverage-scope`, `--coverage-include`, and `--coverage-exclude` are repeatable;
scope and path options require `--coverage`. Without an explicit scope, source-under-test coverage is collected.

The CLI writes a JSON array of results to stdout. Exit code `0` means every property succeeded, `1` means at least
one property failed, and `2` means a CLI, registry, validation, backend, or transport error. Exit-code-2 diagnostics
are written as one JSON object to stderr.

## Verification

Requires JDK 11, Node.js 18.18 or newer, npm, and the repository Gradle wrapper.
The private distribution pins c8 10.1.3 because it supports the module's Node 18 floor.

```shell
npm ci --prefix usvm-ts-fast-check/fast-check-adapter --ignore-scripts
npm test --prefix usvm-ts-fast-check/fast-check-adapter

env -u ARKANALYZER_DIR ETS_IR_PROVIDER=ts-frontend \
  ./gradlew --no-daemon :usvm-ts-pbt:check :usvm-ts-fast-check:check
```

To substitute a local JacoDB checkout, add `-PuseLocalJacodb=/absolute/path/to/jacodb` to the Gradle command.
