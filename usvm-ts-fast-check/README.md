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
point, and the arm counts add up to the count at the condition. A supported `if` without `else` additionally needs
a single terminating `return` or `throw` in its true arm and a following statement that is reached only on false.
Nested `if` statements are supported under those conditions. Ambiguous counts or ranges and unsupported constructs
produce diagnostics; exact statement mappings remain available.

Loops, `switch`, conditional expressions, logical short-circuit ranges, and function or script ranges are never
reinterpreted as `if` arms. The converter does not instrument the TypeScript program or execute it a second time.
The resulting edges are coverage artifacts; target-selection integration belongs to #399/#355.

Run the backend checks with:

```shell
env -u ARKANALYZER_DIR ETS_IR_PROVIDER=ts-frontend \
  ./gradlew --no-daemon :usvm-ts-fast-check:check
```

## Compare integer samples offline

Run from `usvm-ts-fast-check/fast-check-adapter` with Node.js 22.

```shell
npm ci --ignore-scripts
npm run build
node dist/offline/compare-cli.js request.json -42 5000 > samples.json
```

Pass a JSON file, a signed 32-bit seed and a positive sample count. The file may contain a campaign request
(`property` and `sourceRoot`), an adapter request (`manifest` and `sourceRoots`) or a single property manifest.
Relative source roots resolve from the JSON file's directory, which is also the default root for a bare manifest.
The CLI reads the predicate and its local imports as TypeScript without executing the property. It requires
independent integer domains and rejects examples, replay paths, joint generators and preconditions.

A minimal manifest for a sibling `property.ts` looks like this.

```json
{
  "id": "range",
  "predicate": { "module": "property.ts", "exportName": "property" },
  "inputs": [
    { "name": "start", "domain": { "kind": "integer", "min": 0, "max": 10000 } },
    { "name": "end", "domain": { "kind": "integer", "min": 0, "max": 10000 } }
  ]
}
```

The output contains `sourceSampling` with source hashes and a truncation flag, plus two ordered streams.
`sourceNeighbors.inputs` comes directly from the adapter's `source-neighbors` arbitrary via `fc.sample`.
`arithmetic.inputs` starts with the same tuples. For roughly half the tuples it attempts to replace one
coordinate using a sum, difference, product, quotient or affine expression. Operands come from other coordinates
(the input itself for a unary property) and up to 256 distinct safe integer literals, starting with 0 and 1.
Invalid proposals, including fractions, negative zero and out-of-domain values, leave the tuple unchanged.

Each stream's `sha256` covers the ordered inputs, concatenating their coordinates as big-endian IEEE 754
binary64 values without separators. Compare hashes for the same manifest, seed, count and installed dependencies.
To sample multiple seeds without rescanning files, import `prepareIntegerComparison` from
`dist/offline/integer-comparison.js`, await it with the adapter manifest and source roots, and call the resulting
function with `{ seed, count }`. This offline tool is excluded from the packaged runtime. It provides no property,
coverage or timing results.
