# Reproduce the final guided panel

Use the public [driver from #688](https://github.com/UnitTestBot/usvm/pull/688) at
`ce2880ffe13ca5cbdc9c01fe2e90a8a1cad27c19`, Zulu 11.0.32.1, Node v22.23.1 and Python 3.
The build requires cached Gradle and locked npm dependencies. The source and dependency
setup for the original USVM and JacoDB bundles is in
[the original evidence recipe](https://github.com/UnitTestBot/usvm/pull/675). Start from its restored USVM
`6173fb5e4b5a245a25829c2a65a3c8fd48eb26dc` and JacoDB
`ee31f0825838fafefea5570dd7db419fea5c74b8` checkouts.

Set `EVIDENCE` to the absolute evidence root containing this panel and its sibling
directories. Set `CONTROL`, `JACODB` and `DRIVER_CHECKOUT` to the restored checkouts.
Choose unused absolute paths for `FIXED`, `CONTROL_ADAPTER` and `FIXED_ADAPTER`.
Set `JAVA_HOME` and put the specified Node and npm on `PATH`.

```sh
assets="$EVIDENCE"
git -C "$CONTROL" bundle verify "$assets/usvm-post-crossing.bundle"
git -C "$CONTROL" fetch "$assets/usvm-post-crossing.bundle" HEAD
git -C "$CONTROL" bundle verify "$assets/usvm-startup-deadline.bundle"
git -C "$CONTROL" fetch "$assets/usvm-startup-deadline.bundle" HEAD
git -C "$CONTROL" checkout --detach FETCH_HEAD
test "$(git -C "$CONTROL" rev-parse HEAD)" = 26c7ada8d4b44b44fb5e143075de2c35d616e6fc
test "$(git -C "$JACODB" rev-parse HEAD)" = ee31f0825838fafefea5570dd7db419fea5c74b8

git -C "$CONTROL" worktree add --detach "$FIXED" HEAD
git -C "$FIXED" bundle verify "$assets/usvm-deferred-statement-coverage.bundle"
git -C "$FIXED" fetch "$assets/usvm-deferred-statement-coverage.bundle" \
  refs/heads/caelmbleidd/pbt-final-measurement-runtime
git -C "$FIXED" checkout --detach FETCH_HEAD

(
  cd "$CONTROL"
  ./gradlew --offline --no-parallel \
    '-Dorg.gradle.jvmargs=-Xmx1g -XX:MaxMetaspaceSize=768m' \
    -PuseLocalJacodb="$JACODB" :usvm-ts-fast-check:installDist
)
control_dist="$CONTROL/usvm-ts-fast-check/build/install/usvm-ts-fast-check"
installed="$control_dist/lib/fast-check-adapter"
mkdir "$CONTROL_ADAPTER"
cp -RP "$installed/dist" "$installed/package.json" "$CONTROL_ADAPTER/"
ln -s "$installed/node_modules" "$CONTROL_ADAPTER/node_modules"
git -C "$CONTROL_ADAPTER" apply "$assets/frozen-adapter.patch"

bash "$assets/statement-fidelity-startup-composed/scope-deferred-build-overlay.sh" \
  "$FIXED" "$JACODB" "$CONTROL_ADAPTER" "$FIXED_ADAPTER"
fixed_dist="$FIXED/usvm-ts-fast-check/build/install/usvm-ts-fast-check"
```

The fixed build comes from source at `9627b15ae251967edcb6e7209e796eb841e578ef`.
Compare its adapter and the control with [launch.json](launch.json) and
[the build fingerprints](scope-deferred-runtime-fingerprints.json).
Verify the three shared startup class entries by uncompressed bytes if the rebuilt JAR
metadata differs. The build script checks the measurement file hashes and
`execute-property.js` equality.

Provision the corpus before timing. Keep the sibling layout in the commands below.
`statement-fidelity-panel/run-pairs.py` is identical to the copy in the earlier A/B
evidence directory. Its held-input data is loaded by the runner, while the final guided
schedule supplies zero explicit examples.

```sh
test "$(git -C "$DRIVER_CHECKOUT" rev-parse HEAD)" = ce2880ffe13ca5cbdc9c01fe2e90a8a1cad27c19
driver="$DRIVER_CHECKOUT/usvm-ts-fast-check/experiments/public-operations"
cd "$EVIDENCE"

python3 - "$driver" <<'PY'
import json
import shutil
import sys
from pathlib import Path

driver = Path(sys.argv[1]).resolve()
sys.path.insert(0, str(driver))
import run

baseline = Path("startup-deadline-panel")
baseline.mkdir(exist_ok=True)
shutil.copyfile(driver / "manifest.json", baseline / "manifest.json")
cache = baseline / "source-cache"
cache.mkdir(exist_ok=True)
manifest = json.loads((baseline / "manifest.json").read_text())
for name, case in manifest["cases"].items():
    target = baseline / "run" / name / "source"
    target.mkdir(parents=True, exist_ok=True)
    run.original_sources(case, target, cache)

fixtures = Path("statement-fidelity-panel")
shutil.copyfile(fixtures / "fixed-inputs.compact.json", fixtures / "fixed-inputs.json")
PY

cd statement-fidelity-startup-composed
python3 run.py --driver "$driver" \
  --control-dist "$control_dist" --fixed-dist "$fixed_dist" \
  --control-adapter "$CONTROL_ADAPTER" --fixed-adapter "$FIXED_ADAPTER" \
  --java "$JAVA_HOME/bin/java" --node "$(command -v node)" --output run > run.log
```

Run in a clean copy so `run/` and `run.log` capture the new receipts. The launcher
runs all 13 cells sequentially. Replay takes place after each timed campaign.
The reference comparisons in [the report](report.ru.md) use historical baseline
receipts from `startup-deadline-panel`. The contemporary LinkedList control is part of
this rerun. Timing determines the number of admitted inputs, which can vary across
reruns.
