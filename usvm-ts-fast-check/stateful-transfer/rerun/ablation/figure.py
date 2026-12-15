"""Create a standalone Russian explorer of paired traces. No browser dependencies."""
import argparse
import json
from pathlib import Path


FIELDS = ("panel", "term", "seed", "denominator", "firstTimes", "branches", "hit", "targetMs", "targetInput", "prefixBranches",
          "standard100Branches", "standard100Target",
          "prefixTarget", "wallMs", "elapsedMs", "strict", "status", "flags", "checked", "replays", "skipped",
          "checks", "confirmation", "clockGapMs", "targetLine", "targetModule", "count")


def render(base):
    cases = json.loads((base / "cases.json").read_bytes())
    data = [{k: {f: row.get(f) for f in FIELDS} for k, row in case.items()} for case in cases]
    encoded = json.dumps(data, ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False)
    template = Path(__file__).with_name("figure.html").read_text()
    assert template.count("/*TRACES*/") == 1
    return template.replace("/*TRACES*/", encoded.replace("<", "\\u003c"))


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("base", type=Path)
    ap.add_argument("--write", action="store_true")
    args = ap.parse_args()
    out = args.base / "coverage.html"
    contents = render(args.base)
    if args.write:
        with out.open("x", encoding="utf-8") as file:
            file.write(contents)
    elif contents != out.read_text():
        raise ValueError("HTML does not reproduce")
    print("Verified", out)
