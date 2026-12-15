"""Optional fresh Node replay of the supporting inputs from an unpacked results archive."""
import argparse
from collections import defaultdict
import json
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory

from observations import eight, load, models, read, ten
from real.frozen import unpack


def direct_groups(result):
    def group(name, xs):
        return dict(name=name, inputs=[dict(xs=values, outcome="HOLDS") for values in xs])

    prefix = result["prefix"]
    groups = [group("prefix", prefix), group("default100", prefix[:100])]
    groups.extend(group(str(e["index"]), [e["xs"]]) for e in result["discoveries"])
    return groups


def measured(base, row, tools):
    checks, inputs, _ = tools
    artifact = read(base / row["label"] / "campaign.json")
    if row["panel"] == "ten":
        scratch = dict(late=0, counts=dict(pbt=0, symbolic=0), pbtMs=row["pbtMs"])
        groups = ten.groups_for(checks, artifact, scratch)
        receipt = (base / "receipts" / row["label"]).with_suffix(".json")
    else:
        request = read(base / row["label"] / "request.json")
        groups = eight.groups_for(dict(row), request, artifact, inputs)
        receipt = base / "receipts" / row["label"] / "receipt.json"
    return groups, read(receipt)


def run(base, deps, node):
    cases = list(load(base))
    tools = models(base)
    obs = base / "observer"
    refs = {r["id"]: (r["witness"], r["nonWitness"]) for r in read(obs / "manifest.json")}
    for group in ("panel", "coords"):
        for name, (_, _, _, yes, no) in read(obs / group / "targets.json").items():
            assert name not in refs
            refs[name] = yes, no

    work = defaultdict(list)
    for case in cases:
        control = case["P"]
        work[control["panel"], control["term"]].append(case)
    n, calls = 0, 0
    with TemporaryDirectory() as directory:
        tmp = Path(directory)
        # Integrity pins come from the original npm locks. Extract only the required files.
        class Files:
            @staticmethod
            def read(name):
                return (obs / name).read_bytes()

        for package in ("typescript", "shallowequal"):
            unpack(Files, deps, tmp, package)
        for (panel, term), trials in sorted(work.items()):
            script = tmp / "runner.cjs"
            script.write_bytes((obs / ("replay.cjs" if panel == "ten" else "guarded.cjs")).read_bytes())
            queries, records = [], []
            for case in trials:
                seed = case["P"]["seed"]
                direct = read(base / "controls" / panel / term / f"{seed}.json")
                for arm, row in case.items():
                    if not row["checked"]:
                        continue
                    if arm == "P":
                        groups, receipt = direct_groups(direct["result"]), direct["receipt"]
                    else:
                        groups, receipt = measured(base, row, tools)
                    if records:
                        assert all(receipt[k] == reference[k] for k in reference)
                    else:
                        reference = {k: v for k, v in receipt.items() if k != "groups"}
                    queries.extend(groups)
                    records.extend(receipt["groups"])
                    n += 1

            request = read(base / trials[0]["G"]["label"] / "request.json")
            yes, no = refs[term]
            spec = dict(root=str(base / "subjects" / panel / term), pins=direct["pins"],
                        method=request["property"]["predicate"], target=reference["target"],
                        witness=yes, negative=no, domains=direct["domains"], mutate=False, groups=queries)
            source, output = tmp / "spec.json", tmp / (term + ".json")
            source.write_text(json.dumps(spec, allow_nan=False))
            subprocess.run([node, script, tmp, source, output], check=True, timeout=120)
            assert read(output) == dict(reference, groups=records), term
            count = sum(len(q["inputs"]) for q in queries)
            calls += count
            print(panel, term, len(queries), "groups,", count, "inputs", flush=True)
    print("Confirmed", n, "records,", calls, "input occurrences")


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("base", type=Path)
    ap.add_argument("deps", type=Path, help="Directory with typescript-5.9.2.tgz and shallowequal-1.1.0.tgz")
    ap.add_argument("--node", default="node")
    args = ap.parse_args()
    if not __debug__:
        raise ValueError("Run without -O")
    run(args.base.resolve(), args.deps.resolve(), args.node)
