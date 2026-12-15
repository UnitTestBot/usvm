# Queue cancellation after dispatch

This is a research client written after inspecting [childrentime/PriorityQueue at 9cb0198](https://github.com/childrentime/PriorityQueue/tree/9cb01989d3cc3aa29b97a75f3d1c11859152ca79). Treat it as a known-defect case. It contributes no upstream property and no mutation score.

To verify the pinned MIT source and reproduce the defect with Node 22, install the sibling fast-check adapter's dependencies and run the following from this directory.

```sh
node fetch.cjs
node --test subject.test.cjs
```

The first test calls the unmodified library directly. After adding 42 and clearing the queue, its size is zero, `empty()` is true and `peek()` returns null. Yet `contains(42)` returns true. The test asserts this inconsistent result to verify reproduction on the pinned revision. [clear](https://github.com/childrentime/PriorityQueue/blob/9cb01989d3cc3aa29b97a75f3d1c11859152ca79/src/index.ts#L166-L171) resets the size and assigns null to a local loop variable. The old values remain in the underlying array. [indexOf](https://github.com/childrentime/PriorityQueue/blob/9cb01989d3cc3aa29b97a75f3d1c11859152ca79/src/index.ts#L121-L128) scans the entire array.

The larger scenario schedules three UTC deadlines on one day, dispatches the earliest, adds another, cancels the batch and checks membership. An array serves as a multiset, including when deadlines tie. The generator samples every month in 1970–2037, days 1–28 and four independent clock times. The query can address every second in those years using epoch day 0–24836 and full hour, minute and second ranges. Each replay builds a fresh queue and model.

The intermediate search observes all four inserted deadlines in Unix seconds. It compares a query to one observed deadline without inspecting the queue. A match may refer to an already dispatched job. Only executing the full property establishes a failure. The state-aware control converts observed seconds back to clock fields directly. Its ability to find the same defect limits any claim of a hybrid advantage.
