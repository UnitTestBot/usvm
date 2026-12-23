"""Static bilingual HINT figures and an offline time slider for the hard cohort."""
import json
from html import escape

from report import ARMS, bits
from run import require


LABELS = ("fast-check", "fast-check + Jazzer.js", "USVM", "PBT → USVM", "PBT → USVM (HINT)")
COLORS = ("#5e6571", "#b94d0d", "#18346e", "#007b65", "#813cad")
DASH = ("3 4", "none", "none", "10 4", "5 3")


def series(runs):
    times = {arm: [[], [], [], []] for arm in ARMS}
    for run in runs:
        outcomes, patterns, hits, confirmed = times[run["arm"]]
        seen, masks, found = 0, set(), False
        for row in sorted(run["rows"], key=lambda r: r["ms"]):
            stamp, mask = row["ms"], row["mask"]
            outcomes.extend([stamp] * bits(mask & ~seen))
            seen |= mask
            if mask not in masks:
                patterns.append(stamp)
                masks.add(mask)
            if not row["value"] and not found:
                hits.append(stamp)
                found = True
        if "official" in run:
            confirmed.append(run["official"])
    return {arm: [sorted(values) for values in parts] for arm, parts in times.items()}


def text(x, y, value, align="start"):
    return f'<text x="{x}" y="{y}" text-anchor="{align}" fill="#172e42">{escape(str(value))}</text>'


def figure(timing, totals, budget, trials, incomplete, ru):
    body = ['<svg xmlns="http://www.w3.org/2000/svg" width="1080" height="436" viewBox="0 0 1080 436" '
            'font-family="Arial, sans-serif" font-size="16"><rect width="100%" height="100%" fill="white"/>']
    for x, label, color, dash in zip((32, 198, 450, 587, 792), LABELS, COLORS, DASH):
        body.append(f'<path d="M{x} 30h32" stroke="{color}" stroke-width="3" stroke-dasharray="{dash}"/>')
        body.append(text(x + 40, 35, label))
    titles = ("Исходы условий", "Сочетания равенств") if ru else ("Branch outcomes", "Equality patterns")
    for index, (title, total) in enumerate(zip(titles, totals)):
        left = 68 + index * 535
        body.append(text(left, 84, f"{title} · {total}"))
        for pct in (0, 25, 50, 75, 100):
            y = 330 - 2.2 * pct
            body.append(f'<path d="M{left} {y}h440" stroke="#dae1ed"/>')
            body.append(text(left - 8, y + 5, f"{pct}%", align="end"))
        for i in range(6):
            body.append(text(left + 88 * i, 355, f"{budget * i / 5000:g}", align="middle"))
        for arm, color, dash in zip(ARMS, COLORS, DASH):
            path = f"M{left} 330"
            for n, t in enumerate(timing[arm][index], start=1):
                path += f"H{left + 440 * t / budget:.2f}V{330 - 220 * n / total:.2f}"
            body.append(f'<path d="{path}H{left + 440}" fill="none" stroke="{color}" '
                        f'stroke-width="2.7" stroke-dasharray="{dash}"/>')
        body.append(text(left + 220, 382, "Время от старта, с" if ru else "Time from start (s)", align="middle"))
    note = (f"По {trials} запусков на метод. Неполных запусков во всей серии {incomplete} из {trials * len(ARMS)}."
            if ru else f"{trials} trials per method. Incomplete trials across all methods: {incomplete}/{trials * len(ARMS)}.")
    body.append(text(540, 419, note, align="middle"))
    return "".join(body) + "</svg>"


def render(out, runs, data):
    pairs = {(r["name"], r["seed"]) for r in runs}
    for arm in ARMS:
        actual = [(r["name"], r["seed"]) for r in runs if r["arm"] == arm]
        require(len(actual) == len(pairs) and set(actual) == pairs, f"Unpaired chart data for {arm}")
    possible = sum(data["total"][name] for name, seed in pairs)
    totals = 2 * possible, possible
    budget = data["budget"]
    incomplete = sum(bool(r.get("error")) for r in runs)
    timing = series(runs)
    for language in ("en", "ru"):
        svg = figure(timing, totals, budget, len(pairs), incomplete, ru=language == "ru")
        (out / f"coverage.{language}.svg").write_text(svg, encoding="utf-8")

    lines = "".join(f'<tr id="{a}"><th style="color:{color}">{label}</th><td></td><td></td><td></td><td></td></tr>'
                    for a, color, label in zip(ARMS, COLORS, LABELS))
    page = f"""<!doctype html><html lang="ru"><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>USVM и HINT</title>
<style>body{{max-width:1080px;color:#172e42;font:17px/1.5 system-ui;margin:auto;padding:2vw}}
svg,table{{width:100%;height:auto}}table{{border-collapse:collapse;min-width:650px}}
th,td{{text-align:right;padding:10px;border-bottom:1px solid #dae1ed}}th:first-child{{text-align:left}}
div{{overflow:auto}}label{{display:flex;gap:18px;padding:14px;background:#edf4f6}}input{{flex:1}}</style>
<h1>Покрытие за {budget / 1000:g} секунд</h1>
<p>Для каждой программы и каждого начального значения генератора исходы считаются отдельно.
Простой контроль исключён. В неполных запусках учтены только подтверждённые наблюдения.</p>
{svg}
<label>Время <input type="range" id="t" min="0" max="{budget}" value="{budget}" step="10"><output id="time"></output></label>
<div><table><thead><tr><th>Метод</th><th>Исходы<br>из {totals[0]}</th><th>Сочетания<br>из {totals[1]}</th>
<th>Первый false<br>из {len(pairs)}</th><th>Подтверждение USVM<br>из {len(pairs)}</th></tr></thead>
<tbody>{lines}</tbody></table></div>
<p>Первый false означает выполнение в Node.js. USVM может подтвердить его позднее.
В двух гибридных вариантах входы fast-check становятся доступны одной партией.
<a href="timing.csv">Запуски</a> · <a href="hard-audit.json">Проверка HINT и передачи входов</a></p>
<script>const times={json.dumps(timing)};
""" + """
const range = document.getElementById("t")
function show() {
  const ms = Number(range.value)
  document.getElementById("time").textContent = (ms/1000).toFixed(2).replace(".", ",") + " с"
  for (const [key, series] of Object.entries(times)) {
    const cells = document.getElementById(key).querySelectorAll("td")
    series.forEach((list, i) => {
      const hidden = i === 3 && (key === "P" || key === "F")
      cells[i].textContent = hidden ? "—" : list.filter(x => x <= ms).length
    })
  }
}
range.oninput = show
show()
</script></html>"""
    (out / "coverage.html").write_text(page, encoding="utf-8")
