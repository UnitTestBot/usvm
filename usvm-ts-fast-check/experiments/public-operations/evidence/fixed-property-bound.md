# Coverage ceiling for the frozen original properties

The original panel's equal-weight mean gain over its recorded PBT arm is at most **9.26534 percentage points**, rounded upward. This ceiling uses the twelve fixed properties and their original class statement universes. It applies to any number of admitted inputs under those properties, including a run that attains every statement in every ceiling. It must be recomputed if the PBT baseline, properties or statement universes change. [Original panel](original-panel.json) · [Computed ceilings](fixed-property-bound.json)

## Finite input partitions

The five properties below construct fresh objects. Each case within a partition has the same counted statement trace because the branches and mutations inside the counted class depend only on the indicated distinctions.

- **TheAlgorithms BinarySearchTree.** The five inserts use the same numeric keys in the same order. In `has`, strict equality selects a hit and `>` selects the child on a miss. Equality and ordering against every possible node key are constant on each of the five singleton keys and six intervening or outer intervals. One representative per partition gives 11 replays.
- **Loiane linked lists.** The singly linked, doubly linked and circular implementations each start with the same five fixed elements. In each concrete receiver, `remove` dispatches to its own `indexOf`, which uses strict equality, then calls its own `removeAt` with the resulting index on a hit. All misses produce the same index and leave the same list. The five hits each determine the exact removal index and final list. The follow-up lookups use fixed keys and see only that final list. Six replays per class cover the five hits and every miss.
- **MathJax BBox.** The constructor always receives an object with `w`, `h` and `d`. Width has a truthiness check in `def.w || 0`, and `clean` tests each field against `-BIGDIMEN` (`-1000000`). The three categories sentinel, zero and other cover each integer input. The Cartesian product gives 27 replays and also covers the finer distinction made by the width default.

The finite partitions concern the declared integer domains. In particular, the BST argument excludes `NaN`, and the BBox argument relies on the presence of all three fields and the numeric domain. The script reuses the public replay driver to verify the oracle in the canonical and counted versions twice for each representative. [Input domains and fixed source hashes](../manifest.json) · [Properties](../fixtures)

## Conservative statement ceilings

- **TheAlgorithms CircularQueue and SinglyLinkedList.** Admit their entire respective statement universes.
- **TheAlgorithms DoublyLinkedList.** The scenario calls the concrete class's insertion, removal, access, size and clear operations. The relevant internal delegation is from `insertAt` to `push` or `append`, and from `removeAt` to `pop` or `removeTail`. The class implements an interface, and this scenario creates the concrete class directly. No path from its operations enters `reverse` or `toArray`. Admit every other member, including exception paths in the admitted members.
- **XState Mailbox.** The receiver uses `enqueue` and `start`, which can call `flush`. Its process callback only appends the numeric value to the result array and cannot reenter the mailbox. Exclude `clear`.
- **FlatQueue.** The scenario constructs the queue and invokes `push` and `pop`. Those bodies operate directly on arrays and length, so the other methods `clear`, `peek`, `peekValue` and `shrink` are outside the call paths.
- **VS Code Position.** The concrete instances use `with`, the instance and static forms of `isBefore` and `isBeforeOrEqual`, and static `compare`. The instance ordering methods delegate to their static namesakes and `with` can construct a Position. Field reads are direct. Exclude `equals`, `delta`, `clone`, `toString`, `lift`, `isIPosition` and `toJSON`.
- **VS Code Range.** The property constructs a pair of ranges, dispatches the instance `intersectRanges` to static `Range.intersectRanges`, and reads fields. The static method compares fields, uses `Math.max` and `Math.min`, and can construct a Range. Admit both `intersectRanges` bodies and the constructor, including their full branches.

The argument assumes ordinary isolated replay with the fixed source and numeric inputs, so no caller overrides the concrete methods or selects arbitrary member names. Exclusions apply to statement IDs assigned to the class members in the frozen recipes. [Statement recipes](../class-recipes.json) · [Properties](../fixtures)

## Reproduction

From the experiment directory, use Python 3 and a built FastCheck adapter with its Node dependencies, as for the existing public replay.

```sh
PYTHONDONTWRITEBYTECODE=1 python3 evidence/verify-fixed-property-bound.py \
  --adapter /path/to/built/fast-check-adapter
```

An optional `--source-cache` points to a content-addressed cache. The verifier checks fetched sources and reconstructed instrumentation against the archived hashes. It tests all 56 representatives, verifies that the recorded PBT, sequential and guided statement ID sets fit within every ceiling, and averages the exact per-class fractions `100 * (ceiling - PBT covered) / class statements`. The resulting fraction is `10901953625/1176639156` percentage points. [Verifier](verify-fixed-property-bound.py)
