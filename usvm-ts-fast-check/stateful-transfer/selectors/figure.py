"""Plot first verified hits from the frozen selector comparison."""
import argparse
import json
from collections import Counter
from pathlib import Path
from xml.sax.saxutils import escape


# A solid baseline remains visible under dashed curves at shared coordinates.
STYLES = {
    "NEAR": ("#00775E", 5, ""),
    "MIX": ("#CA5600", 3.5, "1 6"),
    "BFS": ("#516174", 4, ""),
    "DFS": ("#9A468C", 3.5, "10 6"),
    "NURS": ("#1765B7", 3.5, "8 5 1 5"),
}
INK = "#182838"
MUTED = "#44586A"


def read_trials(path):
    trials = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        row = json.loads(line)
        key = row["term"], row["seed"], row["arm"]
        if key in trials:
            raise ValueError(f"Duplicate trial {key} in {path}")
        trials[key] = row
    return trials


def first_hits(root):
    plan = json.loads((root / "protocol.json").read_text(encoding="utf-8"))
    runs = read_trials(root / "run.jsonl")
    checked = read_trials(root / "checked.jsonl")
    expected = {(term, seed, arm) for term, seed in plan["order"] for arm in plan["arms"]}
    if runs.keys() != expected or checked.keys() != expected:
        raise ValueError("Trials differ from the frozen schedule")

    targets = plan["targets"]
    hard = [(term, seed) for term, seed in plan["order"]
            if term != "control" and f"{term}:{seed}" not in targets]
    total = sum(len(set(case["target"])) for case in targets.values())
    if (len(targets), total, len(hard)) != (24, 34, 9):
        raise ValueError("Unexpected panel sizes")

    panels = [{}, {}]
    for arm in [*STYLES, "FOCUS"]:
        real, constructed = {}, {}
        for term, seed in plan["order"]:
            if term == "control":
                continue
            key = term, seed, arm
            run, replay = runs[key], checked[key]
            case = f"{term}:{seed}"
            target = targets.get(case)
            if target and set(target["initial"]) != set(replay["initial"]):
                raise ValueError(f"Different PBT prefix coverage for {key}")
            if len(run["events"]) != len(replay["events"]):
                raise ValueError(f"Incomplete replay for {key}")

            previous = 0
            for event, native in zip(run["events"], replay["events"]):
                step = event["step"]
                if event["args"] != native["inputs"] or not previous <= step <= run["steps"]:
                    raise ValueError(f"Misaligned event in {key}")
                previous = step
                if target is not None:
                    for branch in native["added"]:
                        if branch in target["target"]:
                            real.setdefault((case, branch), step)
                elif native["value"] is False:
                    constructed.setdefault(case, step)

        panels[0][arm] = real
        panels[1][arm] = constructed

    for panel in panels:
        if panel.pop("FOCUS") != panel["NEAR"]:
            raise ValueError("FOCUS requires a separate curve")
    return panels


def label(x, y, text, size=20, weight=400, anchor="start", color=INK):
    return (f'<text x="{x}" y="{y}" text-anchor="{anchor}" fill="{color}" '
            f'font-size="{size}" font-weight="{weight}">{escape(str(text))}</text>')


def stroke(arm, path):
    color, width, dash = STYLES[arm]
    pattern = f' stroke-dasharray="{dash}"' if dash else ""
    return (f'<path d="{path}" fill="none" stroke="{color}" stroke-width="{width}"'
            f'{pattern} stroke-linejoin="round" stroke-linecap="round"/>')


def plot(panel, left, letter, title, subtitle, x_max, x_tick, ticks):
    right = left + 520
    bottom, top = 430, 110
    y_max = ticks[-1]

    def x(step):
        return left + (right - left) * step / x_max

    def y(count):
        return bottom - (bottom - top) * count / y_max

    yield label(left - 36, 39, letter, size=27, weight=700, color=MUTED)
    yield label(left, 39, title, size=27, weight=700)
    yield label(left, 72, subtitle, size=20, color=MUTED)
    for count in ticks:
        pos = y(count)
        yield f'<path d="M{left} {pos:.2f}H{right}" stroke="#D5DEE5" stroke-width="1.2"/>'
        yield label(left - 14, round(pos + 7, 2), count, anchor="end", color=MUTED)
    for step in range(0, x_max + 1, x_tick):
        pos = x(step)
        yield f'<path d="M{pos:.2f} {bottom}v6" stroke="#748592" stroke-width="1.5"/>'
        yield label(round(pos, 2), bottom + 32, step, anchor="middle", color=MUTED)
    yield label((left + right) // 2, bottom + 68, "USVM steps", size=22, weight=600, anchor="middle")

    for arm in ("NEAR", "BFS", "DFS", "NURS", "MIX"):
        counts = Counter(panel[arm].values())
        path = [f"M{left} {bottom}"]
        reached = 0
        for step, count in sorted(counts.items()):
            if step > x_max:
                break
            reached += count
            path.append(f"H{x(step):.2f}V{y(reached):.2f}")
        path.append(f"H{right}")
        yield f'<g><title>{arm}, {reached} of {y_max}</title>{stroke(arm, "".join(path))}</g>'


def drawing(real, hard):
    yield '<svg xmlns="http://www.w3.org/2000/svg" width="1240" height="688" viewBox="0 0 1240 688">'
    yield '<title>Verified outcomes and counterexamples by symbolic execution step</title>'
    yield ('<desc>Each curve counts first hits confirmed by native replay. FOCUS matches NEAR '
           'for every target and case. The table gives the first step at which all were reached.</desc>')
    yield '<rect width="1240" height="688" fill="white"/>'
    yield '<g font-family="Arial, Helvetica, sans-serif">'
    yield from plot(real, 66, "A", "Additional branch outcomes",
                    "34 targets beyond PBT in 24 program–seed pairs", 350, 50, [0, 5, 10, 15, 20, 25, 30, 34])
    yield from plot(hard, 686, "B", "Cases with a counterexample",
                    "3 constructed programs × 3 seeds, excluding the control", 100, 10, list(range(10)))

    # Report exact final steps even when two or more curves end together.
    yield '<rect x="25" y="524" width="1190" height="52" fill="#EFF3F6"/>'
    yield '<path d="M25 621H1215M25 667H1215" stroke="#D5DEE5" stroke-width="1.2"/>'
    yield label(42, 558, "Steps needed", size=22, weight=600)
    yield label(42, 606, "A    All 34 targets", size=22)
    yield label(42, 652, "B    All 9 cases", size=22)
    for arm, center in zip(STYLES, [362, 592, 766, 937, 1110]):
        name = "NEAR = FOCUS" if arm == "NEAR" else arm
        start = center - {"NEAR": 110, "MIX": 49, "DFS": 53, "BFS": 53, "NURS": 63}[arm]
        yield stroke(arm, f"M{start} 551h40")
        yield label(start + 51, 558, name, size=21, weight=700)
        for panel, total, baseline in [(real, 34, 606), (hard, 9, 652)]:
            values = panel[arm].values()
            steps = max(values) if len(values) == total else "—"
            yield label(center, baseline, steps, size=23, weight=600, anchor="middle")
    yield '</g></svg>'


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path)
    root = parser.parse_args().root
    image = "\n".join(drawing(*first_hits(root))) + "\n"
    (root / "figure.en.svg").write_text(image, encoding="utf-8")
