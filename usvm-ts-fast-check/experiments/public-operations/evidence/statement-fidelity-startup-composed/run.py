"""Replay the frozen guided panel on a source-composed startup plus fidelity runtime."""
import argparse
import importlib.util
import json
import sys
from pathlib import Path
from types import SimpleNamespace

HERE = Path(__file__).resolve().parent
fixtures = HERE.parent / "statement-fidelity-panel"
spec = importlib.util.spec_from_file_location("paired_fidelity", fixtures / "run-pairs.py")
fidelity = importlib.util.module_from_spec(spec)
spec.loader.exec_module(fidelity)
BASELINE = HERE.parent / "startup-deadline-panel"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for option in ("driver", "control-dist", "fixed-dist", "control-adapter", "fixed-adapter", "output"):
        parser.add_argument(f"--{option}", type=Path, required=True)
    parser.add_argument("--node", default="node")
    parser.add_argument("--java", default="java")
    args = parser.parse_args()
    sys.path.insert(0, str(args.driver))
    # This launcher is also named run.py, so load the portable driver by path.
    driver_spec = importlib.util.spec_from_file_location("portable_driver", args.driver / "run.py")
    driver = importlib.util.module_from_spec(driver_spec)
    driver_spec.loader.exec_module(driver)

    fixed = fidelity.load(fixtures / "fixed-inputs.json")
    manifest = fidelity.load(BASELINE / "manifest.json")
    recipes = fidelity.load(args.driver / "class-recipes.json")
    output = args.output.resolve()
    output.mkdir(parents=True)
    results = {}
    schedule = fidelity.load(HERE / "schedule.json")
    assert {slug for slug, arm in schedule if arm == "fixed"} == set(manifest["cases"])
    assert len(schedule) == 13
    for slug, arm in schedule:
        folder = output / slug
        folder.mkdir(exist_ok=True)
        options = SimpleNamespace(java=args.java, node=args.node, compress=True,
                                  distribution=getattr(args, f"{arm}_dist").resolve(),
                                  adapter=getattr(args, f"{arm}_adapter").resolve())
        try:
            result = fidelity.execute(driver, options, manifest["cases"][slug], recipes[slug],
                                      None, fixed, folder / arm)
        except (KeyError, OSError, ValueError) as error:
            result = {"status": "HARNESS_ERROR", "diagnostic": str(error)}
        results.setdefault(slug, {})[arm] = result
        fidelity.dump(output / "results.json", results)
        print(slug, arm, result["status"], result.get("replayComplete"), flush=True)


if __name__ == "__main__":
    main()
