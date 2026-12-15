"""Self-contained inspection of the comparisons, with per-client counts and first 100 reference."""
from pathlib import Path
import csv
import json
import sys
from html import escape


def as_number(n):
    return f"{n:.2f}".replace(".", ",")


def change(delta):
    value = ("+" if delta > 0 else "") + as_number(delta)
    style = "gain" if delta > 0 else "loss" if delta < 0 else ""
    return f'<b class="{style}">{value}</b>'


def visual(p, g, denominator):
    width = lambda x: round(100*x/denominator, 2)
    return (f'<span class="bar"><i style="width:{width(p)}%"></i></span>'
            f'<span class="bar"><i class="g" style="width:{width(g)}%"></i></span>')


def section(name, title, summary, clients):
    data = summary[name]
    complete = data["scheduled"]
    b, t = complete["branches"], complete["target"]
    u, repeated = b["union"], b["trials"]
    hits = t["trials"]
    comparison = [r for r in clients if r["panel"] == name]
    lines = []
    for r in sorted(comparison, key=lambda item: -float(item["points"])):
        p, g, n = (int(r[key]) for key in ("pbt", "hybrid", "denominator"))
        lines.append(f"""<tr><th scope="row">{escape(r['client'])}</th><td>{n}</td>
        <td>{p} → {g}</td><td class="meter">{visual(p,g,n)}</td><td>{change((g-p)*100/n)}</td>
        <td>{r['pbtTargets']} → {r['hybridTargets']}</td>
        <td>{r['wins']} / {r['ties']} / {r['losses']}</td></tr>""")

    return f"""<section><h2>{title}</h2>
        <div class="metrics">
        <div>Исходы <em>из {u['denominator']}</em><strong>{u['p']} → {u['g']}</strong>
        {as_number(u['pRate'])}% → {as_number(u['gRate'])}% &nbsp; {change(u['points'])} п. п.</div>
        <div>Цели <em>из {hits['denominator']} попыток</em><strong>{hits['p']} → {hits['g']}</strong>
        На {t['union']['p']} → {t['union']['g']} программах из {t['union']['denominator']}</div>
        <div>Пары <em>по числу исходов</em><strong>{b['wins']} / {b['ties']} / {b['losses']}</strong>
        Выигрыш / равенство / проигрыш</div></div>
        <p>За три повтора только гибрид покрыл {u['gained']} исходов, только PBT — {u['lost']}.
        При раздельном подсчёте по повторам итог составляет {repeated['p']} → {repeated['g']} из {repeated['denominator']}.
        Первые 160 входов совпали в {data['matched']['n']} из {complete['n']} пар.</p>
        <div class="scroll"><table><thead><tr><th>Сценарий</th><th>Всего</th><th>Исходы</th>
        <th><span class="pkey">PBT</span> / <span class="gkey">гибрид</span></th>
        <th>Δ, п. п.</th><th>Цель из 3</th><th>В / Р / П</th></tr></thead>
        <tbody>{''.join(lines)}</tbody></table></div></section>"""


def main():
    directory = Path(sys.argv[1])
    summary = json.loads((directory / "comparison.json").read_text())
    with (directory / "clients.csv").open() as stream:
        clients = list(csv.DictReader(stream))
    eight = "Восемь классов"
    ten = "Десять программ"
    panels = []
    for tag, left, right in (("native", "fast", "direct_ten"), ("adapter", "eight", "ten"),
                             ("repeat", "direct_clock", "ten_clock")):
        first, second = (eight, ten) if tag != "repeat" else ("Прямой fast-check", "Через общий адаптер")
        panels.append(f'<article class="{tag}">' + section(left, first, summary, clients)
                      + section(right, second, summary, clients) + '</article>')
    output = """<!DOCTYPE html><html lang="ru"><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Покрытие TypeScript · fast-check и USVM</title>
<style>
*{box-sizing:border-box}body{margin:0;background:#f4f5ef;color:#162d36;font:16px/1.5 system-ui,sans-serif}
main{margin:auto;max-width:1070px;padding:44px 22px 62px}h1,h2{margin:.4em 0;line-height:1.17;letter-spacing:-.035em}
h1{font-size:clamp(32px,5vw,52px);max-width:19em}h2{font-size:26px}p{max-width:90ch;color:#415761}
small{color:#47636a;text-transform:uppercase;letter-spacing:.12em;font-weight:700}
section{background:white;padding:clamp(14px,3vw,30px);border:1px solid #d8dfdb;border-radius:14px;margin:20px 0}
.metrics{display:grid;grid-template-columns:repeat(auto-fit,minmax(200px,1fr));gap:16px;margin:22px 0}
.metrics div{font-size:14px;border-top:2px solid #d4dfdd;padding:10px 0}strong{display:block;font-size:30px;letter-spacing:-.02em}
em{font-style:normal;color:#5a6c70}.scroll{overflow:auto}table{width:100%;font-size:14px;white-space:nowrap;border-collapse:collapse}
table,.metrics{font-variant-numeric:tabular-nums}th,td{text-align:right;border-bottom:1px solid #e5e9e6;padding:10px}
th:first-child{text-align:left;padding-left:0}thead{color:#47636a}.meter{width:25%;min-width:115px}
.bar{display:block;background:#ecf0ef;height:6px;margin:3px 0;border-radius:3px;overflow:hidden}
.bar i{display:block;background:#7762a6;height:100%}.bar i.g{background:#067765}.pkey{color:#7156a6}
.gkey,.gain{color:#066955}.loss{color:#b33c29}article{display:none}label{font-size:14px;font-weight:600;cursor:pointer}
input{accent-color:#066955}label{display:inline-block;margin:0 14px 6px 0;border-bottom:2px solid transparent}
input:checked+label{color:#066955;border-color:#066955}
#native:checked~.native,#adapter:checked~.adapter,#repeat:checked~.repeat{display:block}
@media print{main{padding:0}body{background:white}section{break-inside:avoid;padding:10px}th,td{padding:5px}label,input{display:none}}
</style><main><small>TypeScript &nbsp; / &nbsp; USVM · 806 &nbsp; / &nbsp; 14 декабря 2026</small>
<h1>Какие ветви добавляет USVM после fast-check?</h1>
<p>Слева — обычный fast-check, справа — 160 примеров fast-check и символьный поиск с передачей покрытия.
Лимит на каждый запуск составляет 18 секунд. Условия в целевом модуле имеют по два исхода.
Каждый исход учитывается один раз за три повтора. В последней колонке три повтора сравниваются отдельно.</p>
<input id="native" name="method" type="radio" checked><label for="native">Напрямую в Node</label>
<input id="adapter" name="method" type="radio"><label for="adapter">Через общий адаптер</label>
<input id="repeat" name="method" type="radio"><label for="repeat">После повтора четырёх пар</label>
""" + "".join(panels) + """
<p>В двух основных вкладках сохранены все попытки. Недоступные результаты не дают подтверждённых исходов.
На третьей вкладке для десяти программ отдельно показана замена четырёх пар с расхождением часов.
Прямой контроль в Node одинаковый в обоих сравнениях. Время кампании USVM не включает полный старт JVM.</p>
<section><small>Отдельный опыт · 15 секунд</small>
<h2>Три составленных свойства</h2>
<p>Обычный fast-check покрыл 57 из 78 исходов и не нашёл контрпримеров. Гибрид покрыл 78 и опроверг три
свойства во всех девяти запусках. Отдельный USVM достиг того же результата. На четвёртом,
простом свойстве контрпример нашли все три метода.</p>
<p>В примере со склейкой клипов fast-check за три запуска проверил 42 037 657 примеров и прошёл
обе стороны всех условий. Для контрпримера требовалось совпадение двух границ одновременно.</p></section>
<p>В таблицах цель — выполнение заранее выбранной инструкции. Попадание в неё не означает
нарушения свойства. Сценарии выбраны для исследования и не представляют все проекты TypeScript.</p>
</main></html>"""
    (directory / "coverage.html").write_text(output)


if __name__ == "__main__":
    main()
