"""Execute only selected inputs. Cross-check original and instrumented module, twice per group."""
import argparse
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import subprocess

from launch import candidates, read, save, sha


def spec_for(base, item):
    prop = item["property"]
    return dict(root=str(base / "subjects" / item["term"] / "source"), pins=item["pins"],
                domains=[p["domain"] for p in prop["inputs"]], method=prop["predicate"], mutate=False,
                target=item["target"], witness=item["witness"], negative=item["negative"])


def replay(base, adapter, item, groups):
    spec = dict(spec_for(base, item), groups=groups)
    node = read(base / "template.json")["nodeExecutable"]
    with TemporaryDirectory() as tmp:
        source, report = Path(tmp) / "inputs.json", Path(tmp) / "report.json"
        save(source, spec)
        command = [node, base / "guarded.cjs", adapter, source, report]
        subprocess.run(command, check=True, timeout=90, stdout=subprocess.DEVNULL)
        result = read(report)
        assert result["node"] == "v22.23.1" and result["typescript"] == "5.9.2"
        assert result["target"] == item["target"] and result["text"] == item["target"]["text"]
        assert result["positive"]["hit"] and result["positive"]["outcome"] == "HOLDS"
        assert len(groups) == len(result["groups"]) and not result["mutations"]
        return result


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("base", type=Path)
    ap.add_argument("adapter", type=Path)
    args = ap.parse_args()
    base = args.base.resolve()
    folder = base / "preflight"
    folder.mkdir(exist_ok=True)
    for path in candidates(base, "modules") + candidates(base, "bodies"):
        item = read(path)
        controls = [v for v in (item["witness"], item["negative"]) if v is not None]
        groups = [dict(name="control", inputs=[dict(xs=v, outcome="HOLDS") for v in controls])]
        receipt = replay(base, args.adapter, item, groups)
        record, = receipt["groups"]
        assert record["hits"] == [1] and not record["rejected"] and not record["failures"]
        assert receipt["conditions"]
        out = folder / (item["term"] + ".json")
        if out.exists():
            assert read(out) == receipt
        else:
            save(out, receipt)
        print(item["term"], 2 * len(receipt["conditions"]), sha(out.read_bytes()), flush=True)


if __name__ == "__main__":
    main()
