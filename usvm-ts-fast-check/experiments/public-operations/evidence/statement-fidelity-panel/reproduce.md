# Statement fidelity A/B

The performance and coverage comparisons use the same source pins and Java 11 / Node 22. Statement evidence changes between the two arms. The separate PBT reference comes from startup-deadline runtime `26c7ada8` and is reported as a historical reference. It was not the A/B control JVM.

## Build identities

The full measured hashes are in [runtime-pins.json](runtime-pins.json). Restore and build USVM `cc768b690b37973de190feaca654f0bb68a89077` and JacoDB `ee31f0825838fafefea5570dd7db419fea5c74b8` with the corresponding archived source recipe. Use the `26c7ada8d4b44b44fb5e143075de2c35d616e6fc` adapter plus the frozen measurement adapter changes to `module-initialization.js` and `class-coverage-source.js` for both arms. The control JVM is the original post-#679 build and continues to use its previous relative startup timing. This puts both A/B arms on the same timing baseline.

Build statement-fidelity [#694](https://github.com/UnitTestBot/usvm/pull/694) at the measured `44ad30ae6de200837b143b2e6f9c1b490fe1b2c3`. Use Node 22 and the locked adapter dependencies. Build the adapter with `npm run build` from `usvm-ts-fast-check/fast-check-adapter`. The focused Gradle build used:

```sh
./gradlew --max-workers=2 :usvm-ts-fast-check:test \
  --tests '*FastCheckProcessClientTest.admitted statement*' \
  --tests '*FastCheckWitnessTimeoutTest' -x :usvm-ts-fast-check:installFastCheckAdapter
```

The fixed distribution starts with a copy of the control distribution. Update its `lib/usvm-ts-fast-check.jar` with the five class entries listed in `changedClassEntriesSha256`. Find the inputs in `usvm-ts-fast-check/build/classes/kotlin/main` under the same paths. Copy only these five entries to a staging directory and run `jar --update --file "$FIXED_DIST/lib/usvm-ts-fast-check.jar" -C "$STAGED_CLASSES" org`. The measured classes were compiled at `4bb90659b1`. Kotlin sources in those classes match the measured `44ad30ae6d` sources, and the intervening change is TypeScript only.

Copy `admitted-statement-lines.js`, `execution-coverage-worker.js`, and `execution-coverage.js` from the measured #694 adapter build into the fixed adapter's `dist/src`. Check the JavaScript hashes under `adapterDifferences` and `adapterShared`. Compare the control and fixed JARs by ZIP entry bytes. Exactly the five listed class entries differ, and each changed bytecode entry has a pinned SHA-256. ZIP metadata can vary across rebuilds, so use the entry hashes to verify the overlay even if the outer JAR hash varies.

```sh
python3 - "$CONTROL_DIST/lib/usvm-ts-fast-check.jar" "$FIXED_DIST/lib/usvm-ts-fast-check.jar" <<'PY'
import hashlib, json, sys, zipfile
expected = json.load(open("runtime-pins.json"))["changedClassEntriesSha256"]
with zipfile.ZipFile(sys.argv[1]) as old, zipfile.ZipFile(sys.argv[2]) as new:
    old_names = set(old.namelist())
    new_names = set(new.namelist())
    changed = {name for name in old_names | new_names
               if name not in old_names or name not in new_names or old.read(name) != new.read(name)}
    assert changed == set(expected)
    for name, digest in expected.items():
        assert hashlib.sha256(new.read(name)).hexdigest() == digest
PY
```

## Rerun from the pinned source corpus

Use driver #688 at `ce2880ffe13ca5cbdc9c01fe2e90a8a1cad27c19`. Set `PORTABLE_DRIVER` to its `usvm-ts-fast-check/experiments/public-operations` directory. From the evidence directory, reconstruct the canonical held-input file and acquire the SHA-pinned class sources using the public driver. Source fetching happens before timed campaigns.

```sh
python3 - "$PORTABLE_DRIVER" <<'PY'
import json, shutil, sys
from pathlib import Path
driver = Path(sys.argv[1]).resolve()
sys.path.insert(0, str(driver))
import run

here = Path.cwd()
baseline = here.parent / "startup-deadline-panel"
baseline.mkdir(parents=True, exist_ok=True)
shutil.copyfile(driver / "manifest.json", baseline / "manifest.json")
cache = baseline / "source-cache"
cache.mkdir(exist_ok=True)
manifest = json.loads((baseline / "manifest.json").read_text())
for name, case in manifest["cases"].items():
    target = baseline / "run" / name / "source"
    target.mkdir(parents=True, exist_ok=True)
    run.original_sources(case, target, cache)
fixed = json.loads((here / "fixed-inputs.compact.json").read_text())
(here / "fixed-inputs.json").write_text(json.dumps(fixed, indent=2) + chr(10))
PY
```

For the four fixed-input cells, run:

```sh
python3 run-pairs.py --phase fixed --driver "$PORTABLE_DRIVER" \
  --old-distribution "$CONTROL_DIST" --new-distribution "$FIXED_DIST" \
  --old-adapter "$CONTROL_ADAPTER" --new-adapter "$FIXED_ADAPTER" --output initial
```

Run the same command with `--phase panel --output expanded` for the full set of 24 guided cells. Keep Java and Node on their specified executables, configure the matching ETS frontend if building with the composite JacoDB checkout, and run the cells in one driver process. Both commands preserve the same 24-second campaign budget and 5-second hybrid prefix. Native replay runs after the campaign.
