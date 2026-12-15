"""Recompute paired controls and flag conditions the first #806 series assumed."""
import csv
import json

from run import read, require


MODES = {"F": "fresh", "holds": "first_USVM", "seeded": "extra_PBT"}
ARMS = ("P", "F", "S", "PS", "G")


def mask(rows, *phases):
    seen = 0
    for row in rows:
        if not phases or row["phase"] in phases:
            seen |= row["mask"]
    return seen


def bits(value):
    return bin(value).count("1")


def indexed(runs):
    index = {(r["name"], r["seed"], r["arm"]): r for r in runs}
    require(len(index) == len(runs), "Repeated trial in measurements")
    return index


def partial_records(data):
    runs = indexed(data["runs"])
    partial = indexed(data["partial"])
    for (name, seed, arm), trial in partial.items():
        donor = runs[name, seed, "S"]
        standalone = runs[name, seed, "F"]
        fresh = partial[name, seed, "F"]
        control = partial[name, seed, "seeded"]
        rows = trial["rows"]
        start = mask(rows, "prefix", "replay")
        final = mask(rows)
        generated = mask(rows, "mutation")
        baseline = start | mask(fresh["rows"])
        extra = start | mask(control["rows"])
        cost = trial["wall"] + (donor["wall"] if arm == "holds" else 0)
        matched = mask(r for r in standalone["rows"] if r["ms"] <= cost)
        valid = arm != "holds" or bool(donor["rows"] and donor["rows"][0]["value"]
                                       and trial.get("donated") == 1 and not donor.get("error"))
        errors = [r["error"] for r in (trial, fresh, control, standalone) if r.get("error")]
        if not valid:
            errors.append("missing, incomplete or failing donor")
        if cost > data["budget"]:
            errors.append("over budget")

        yield dict(name=name, seed=seed, arm=MODES[arm], start=bits(start), final=bits(final),
                   mutations=bits(generated), beyond_start=bits(generated & ~start),
                   beyond_matched_union=bits(final & ~baseline), lost_vs_matched_union=bits(baseline & ~final),
                   patterns=len({r["mask"] for r in rows}), false=int(any(not r["value"] for r in rows)),
                   add_vs_161_union=bits(final & ~extra), lost_vs_161_union=bits(extra & ~final),
                   standalone_F_outcomes_at_cost=bits(matched), charged_ms=cost,
                   within_budget=cost <= data["budget"], donor_valid=valid,
                   error=", ".join(dict.fromkeys(errors)))


def pooled(data):
    """Union across seeds, keeping independent replications separate in timing.csv."""
    for name, possible in data["total"].items():
        for arm in ARMS:
            runs = [r for r in data["runs"] if r["name"] == name and r["arm"] == arm]
            rows = [row for run in runs for row in run["rows"]]
            yield dict(name=name, arm=arm, n=len(runs), failed=sum(bool(r.get("error")) for r in runs),
                       outcomes=bits(mask(rows)), branches=2 * possible, patterns=possible,
                       combinations=len({row["mask"] for row in rows}),
                       with_false=sum(any(not row["value"] for row in r["rows"]) for r in runs),
                       official=sum("official" in r for r in runs))


def save(path, records):
    rows = list(records)
    with path.open("w", newline="", encoding="utf-8") as stream:
        writer = csv.DictWriter(stream, fieldnames=rows[0], lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)


def report(out):
    from chart import render
    data = read(out / "measurements.json")
    partial = list(partial_records(data))
    save(out / "partial.csv", partial)
    save(out / "pooled.csv", pooled(data))
    hard = [r for r in data["runs"] if r["name"] != "control" and r["arm"] in ARMS]
    guided = [r for r in hard if r["arm"] == "G"]
    counts = {k: sum(r.get("selections", {}).get(k, 0) for r in guided)
              for k in ("originalTurns", "singleStateCoverageTurns", "multiStateFallbacks",
                        "multiStateAgreements", "multiStateReroutes")}
    audit = dict(guided=len(guided), active_hint=sum(r.get("selector", "").startswith("Coverage selector: HINT ")
                                                    for r in guided), selections=counts,
                 flagged=sum(bool(r.get("busy")) for r in hard),
                 incomplete=sum(bool(r.get("error")) for r in hard), transfer={})
    for mode in MODES.values():
        subset = [r for r in partial if r["name"] != "control" and r["arm"] == mode]
        valid = [r for r in subset if not r["error"]]
        totals = {k: sum(r[k] for r in valid) for k in
                  ("start", "final", "beyond_start", "beyond_matched_union", "lost_vs_matched_union",
                   "add_vs_161_union", "lost_vs_161_union", "standalone_F_outcomes_at_cost", "false")}
        audit["transfer"][mode] = dict(n=len(subset), eligible=len(valid), **totals)
    (out / "hard-audit.json").write_text(json.dumps(audit, indent=2) + "\n")
    render(out, hard, data)
