# HdrHistogramJS after subtraction

The [upstream fast-check property](https://github.com/HdrHistogram/HdrHistogramJS/blob/e466327c0ad3f4a4758cb2d019acd7b3285b80fd/src/Histogram.fc.spec.ts#L156-L277) builds two histograms. It records each input value in the first and each flagged value in the second, subtracts the second from the first, then checks the percentile and the entire sequence returned by the recorded-values iterator. Both references scan every count. They share bucket conversion and storage with the implementation, so agreement does not certify those parts.

Run in this directory with Node 22 and the dependencies installed in `../../fast-check-adapter`.

```sh
node fetch.cjs
node --test subject.test.cjs
node author.cjs
```

The downloader checks every source against [sources.json](sources.json). The ignored download directory contains the upstream BSD-2-Clause license. The adapter executes the pinned callback and its three scan helpers directly. It uses an equivalent constructor for the JavaScript Int32 branch with three significant digits, automatic resizing, lowest value 1 or 1000 and initial maximum twice that value. It records both comparisons even if the first fails. Each invocation creates fresh histograms. The full TypeScript client specializes the same operations to one concrete setup and replaces the Vitest matchers with Boolean checks.

## Domains and controls

* `author.cjs` uses the upstream array, mask and percentile arbitraries for 1,000 draws per configuration, seed 19996. Both configurations passed in a local run with fast-check 4.9.0. This is a count-based diagnostic on the original domain. The final two explicit calls in this script are separate regression checks.
* The transfer experiment restricts arrays to 20–40 records and uses the author's weighted values and a 40-element Boolean mask. It maps the integer query 0–10000 to hundredths of a percent. It keeps both endpoints and moves each interior point up by one representable double. This is a purpose-built boundary experiment selected after inspecting the rank computation. Apply this same mapping to all experimental arms.
* Each observation is a cumulative count and total count for a nonempty bucket after subtraction. The projection compares the nominal rank with each cumulative count using integers. The state-aware control queries the rounded boundary or a neighboring hundredth. Neither construction reads edit definitions.
* The two deliberate edits in `JsHistogram.getValueAtPercentile` require exceeding the rank instead of reaching it, or skip the last bucket of the scan. Count an edit only on an input that passes the original callback and fails reproducibly on the modified implementation.

## What the discrepancy means

Record 1, 2 and 3 with lowest value 1. Subtract 1. At exactly 50% the two remaining values give rank 1 and the answer 2. At 50.00000000000001% the upstream reference chooses rank 2 and returns 3, while the implementation returns 2. [The implementation explicitly subtracts one unit in the last place](https://github.com/HdrHistogram/HdrHistogramJS/blob/e466327c0ad3f4a4758cb2d019acd7b3285b80fd/src/JsHistogram.ts#L572-L587) to tolerate roundoff. This is a reproducible disagreement with the library's own property. Whether the tolerance should change needs a contract decision. The example alone cannot establish a hybrid advantage or a newly discovered library defect.
