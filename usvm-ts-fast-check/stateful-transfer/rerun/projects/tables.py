"""Export project tables and an offline interactive report without upstream source text."""
import csv
import io
import json
from collections import Counter
from pathlib import Path

from compare import ARMS, PAIRS, representative_terms, summarized, pooled
from launch import SEEDS, read, serialized

HERE = Path(__file__).resolve().parent


def thaw_row(row):
    return dict(row, branches={key: set(edges) for key, edges in row["branches"].items()})


def csv_bytes(rows):
    output = io.StringIO(newline="")
    writer = csv.DictWriter(output, fieldnames=list(rows[0]), lineterminator="\n")
    writer.writeheader()
    writer.writerows(rows)
    return output.getvalue().encode()


def portable(base, summary, cohort):
    families = read(base / "families.json")
    selected = {item["term"]: item for item in families["rows"]}
    reviewed = representative_terms(families, summary["cases"], "reviewed")
    owners = representative_terms(families, summary["cases"], "owners")
    values = []
    for term, case in summary["cases"].items():
        info = read(base / "subjects" / term / "case.json")
        origin = info.get("origin", {})
        content = {k: v for k, v in case.items() if k not in ("sites", "note")}
        trials = [row for row in summary["rows"] if row["term"] == term]
        trials.sort(key=lambda r: SEEDS.index(r["seed"]))
        data = dict(content, term=term, cohort=cohort, source=case["origin"] or case["module"],
                    reviewed=term in reviewed, owner=term in owners,
                    bodySha256=selected[term]["bodyHash"], package=origin.get("package"),
                    runs=[dict(r, domain=str(r["domain"])) for r in trials])
        values.append(data)
    return sorted(values, key=lambda d: d["project"].lower())


def project_row(case):
    rows = [thaw_row(r) for r in case["runs"]]
    total, unique = summarized(rows), summarized(pooled(rows))
    row = {k: case[k] for k in ("cohort", "project", "term", "name", "kind", "source", "line",
                                  "revision", "sourceSha256", "bodySha256", "reviewed", "owner")}
    row.update(seeds=len(rows), possible=total["denominator"], uniquePossible=unique["denominator"],
               conditional=bool(total["targets"]), enumerated=sum(r["enumerated"] for r in rows))
    for a in ARMS:
        row.update({a:total["arms"][a]["total"], a+"_unique":unique["arms"][a]["total"],
                    a+"_target":total["arms"][a]["targets"] if total["targets"] else ""})
    for a, b in PAIRS:
        pair = total["pairs"][a+"-"+b]
        row.update({a+"-vs-"+b+"_"+k:pair[k] for k in ("added", "missed", "larger", "smaller", "sameSet")})
    for a in "USG":
        counts = Counter(r["arms"][a]["status"] or "NONE" for r in rows)
        row[a+"_status"] = " ".join(f"{k}={v}" for k,v in sorted(counts.items()))
        row[a+"_verified"] = sum(r["arms"][a]["checked"] for r in rows)
        row[a+"_strict"] = sum(r["arms"][a]["strict"] for r in rows)
    return row


def trial_row(case, r):
    row = dict(cohort=case["cohort"], project=case["project"], term=case["term"], seed=r["seed"],
               possible=r["denominator"], conditional=r["conditional"], pCalls=r["pRuns"], pMatch=r["pMatch"],
               prefixMatch=r["matched"], strict=r["strict"], hint=r["hint"], enumerated=r["enumerated"])
    for arm in ARMS:
        row[arm] = len(r["branches"][arm])
        row[arm+"_target"] = int(r["hits"][arm]) if r["conditional"] else ""
    for a in "USG":
        for k in ("status", "checked", "strict", "prefix", "reroutes", "skipped", "selector"):
            row[a+"_"+k] = r["arms"][a][k]
        row[a+"_codes"] = " ".join(r["arms"][a]["codes"])
    for a, b in PAIRS:
        x, y = set(r["branches"][a]), set(r["branches"][b])
        row[a+"-vs-"+b+"_added"] = " ".join(sorted(x - y))
        row[a+"-vs-"+b+"_missed"] = " ".join(sorted(y - x))
    return row


def differences(d, trial):
    g = set(trial["branches"]["G"])
    for baseline in ("P100", "P160", "P", "U", "S", "union"):
        b = set(trial["branches"][baseline])
        for edge in sorted(g ^ b):
            offset, bit = edge.split("-")
            yield dict(cohort=d["cohort"], project=d["project"], function=d["name"], seed=trial["seed"],
                       baseline=baseline, only="G" if edge in g else baseline, observerOffset=int(offset),
                       outcome=int(bit), directDiscovery=trial["indices"].get(edge), status=trial["arms"]["G"]["status"],
                       strict=trial["strict"], baselineHasInput=trial["arms"].get(baseline, {}).get("checked", True))


def for_paper(panels):
    data, metrics = [], {}
    for cohort, (base, summary) in panels.items():
        data.extend(portable(base, summary, cohort))
        metrics[cohort] = {k:v for k,v in summary.items() if k not in ("rows", "cases")}
    assert len(data) == len({d["project"].lower() for d in data}) == len({d["term"] for d in data})
    assert len(data) == len({d["bodySha256"] for d in data})
    projects = [project_row(d) for d in data]
    pairs = [trial_row(d, r) for d in data for r in d["runs"]]
    edges = [diff for d in data for r in d["runs"] for diff in differences(d, r)]
    reruns = [dict(cohort=key, **dict(row, added=" ".join(row["added"]), lost=" ".join(row["lost"])))
              for key, (_, stats) in panels.items() for row in stats["retest"]["rows"]]
    materials = {"projects.csv": csv_bytes(projects), "pairs.csv": csv_bytes(pairs),
                 "differences.csv": csv_bytes(edges), "solver-1000.csv": csv_bytes(reruns),
                 "metrics.json": serialized(metrics), "coverage.json": serialized(data)}
    html = (HERE / "coverage.html").read_text()
    payload = json.dumps(data, sort_keys=True, ensure_ascii=False, separators=(",", ":"), allow_nan=False).replace("<", r"\u003c")
    assert html.count("__DATA__") == 1
    materials["coverage.html"] = html.replace("__DATA__", payload).encode()
    for blob in materials.values():
        assert b"/Users/" not in blob and b"/private/tmp/" not in blob
    return materials
