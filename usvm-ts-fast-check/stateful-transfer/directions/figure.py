"""Rebuild the paper figure and a standalone interactive view, without packages."""
import json
import sys
from pathlib import Path
from html import escape

root = Path(sys.argv[1])
data = json.loads((root / 'measurements.json').read_text())
colors = {'P': '#5e6571', 'F': '#b94d0d', 'S': '#18346e', 'PS': '#007b65', 'G': '#813cad'}
labels = {'P': 'fast-check', 'F': 'fast-check + Jazzer.js', 'S': 'USVM',
          'PS': 'PBT → USVM', 'G': 'PBT → USVM с обратной связью'}
dash = {'P': '3 4', 'F': '', 'S': '', 'PS': '10 4', 'G': '5 3'}
runs = [r for r in data['runs'] if r['name'] != 'control' and r['arm'] in labels]
assert len(runs) == 45
timings = {}
for arm in colors:
    results = [[], [], [], []]
    for run in runs:
        if run['arm'] != arm:
            continue
        previous, masks, failed = 0, set(), False
        for row in sorted(run['rows'], key=lambda v: v['ms']):
            mask, t = row['mask'], row['ms']
            results[0].extend([t] * bin(mask & ~previous).count('1'))
            previous |= mask
            if mask not in masks:
                results[1].append(t)
                masks.add(mask)
            if not row['value'] and not failed:
                results[2].append(t)
                failed = True
        if 'official' in run:
            results[3].append(run['official'])
    timings[arm] = [sorted(ts) for ts in results]

def label(x, y, text, size=15, weight=400, color='#172e42', align='start'):
    return (f'<text x="{x}" y="{y}" font-size="{size}" font-weight="{weight}" fill="{color}" '
            f'text-anchor="{align}">{escape(str(text))}</text>')


def figure(language):
    ru = language == 'ru'
    body = ['<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1100 462" width="1100" height="462" '
            'font-family="Arial, sans-serif"><rect width="1100" height="462" fill="white"/>']
    legend = list(labels.values()) if ru else ['fast-check', 'fast-check + Jazzer.js', 'USVM',
                                                'PBT → USVM', 'PBT → USVM with feedback']
    for x, (arm, color), text in zip([35, 193, 430, 565, 755], colors.items(), legend):
        body.append(f'<path d="M{x},32h32" stroke="{color}" stroke-width="3" stroke-dasharray="{dash[arm] or "none"}"/>')
        body.append(label(x + 40, 37, text, size=16))
    titles = ['Исходы условий', 'Сочетания равенств'] if ru else ['Branch outcomes', 'Equality patterns']
    for index, total in enumerate([78, 39]):
        left = 67 + 542 * index
        bottom, height, width = 345, 225, 446
        body.append(label(left, 88, titles[index] + '  ·  ' + str(total), size=21, weight=700))
        for pct in [0, 25, 50, 75, 100]:
            y = bottom - height * pct / 100
            body.append(f'<path d="M{left},{y}h{width}" stroke="#d4dee7"/>')
            body.append(label(left - 9, y + 5, str(pct) + '%', size=14, align='end'))
        for t in range(0, 16, 3):
            x = left + t * width / 15
            body.append(label(x, bottom + 23, t, size=14, align='middle'))
        for arm, color in colors.items():
            times = timings[arm][index]
            d = f'M{left},{bottom}'
            for k, t in enumerate(times, start=1):
                d += f'H{left + width*t/15000:.2f}V{bottom - height*k/total:.2f}'
            d += f'H{left+width}'
            body.append(f'<path d="{d}" fill="none" stroke="{color}" stroke-width="2.8" stroke-dasharray="{dash[arm] or "none"}"/>')
        body.append(label(left+width/2, 395, 'Время от старта, с' if ru else 'Time from start (s)', align='middle'))
    caption = ('Три программы × три повтора. Один сбой с обратной связью учтён с нулевым покрытием.'
               if ru else 'Three programs × three seeds. One failed feedback run contributes zero verified coverage.')
    body.append(label(550, 438, caption, size=16, color='#455e70', align='middle'))
    return ''.join(body) + '</svg>'


for language in ['ru', 'en']:
    (root / ('coverage.' + language + '.svg')).write_text(figure(language))

lines = ''.join(f'<tr id="{a}"><th style="color:{colors[a]}">{labels[a]}</th><td></td><td></td><td></td><td></td></tr>'
                for a in colors)
html = """<!doctype html><html lang="ru"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Покрытие и контрпримеры</title><style>
body{max-width:1080px;margin:auto;color:#172e42;font:17px/1.5 system-ui,sans-serif;padding:2vw}
h1{font-size:clamp(26px,4vw,40px);line-height:1.1;margin:.4em 0}p{max-width:85ch}
svg{width:100%;height:auto}table{border-collapse:collapse;min-width:670px;width:100%;font-variant-numeric:tabular-nums}
th,td{text-align:right;padding:10px;border-bottom:1px solid #d4dee7}th:first-child{text-align:left}
div{overflow:auto}label{display:flex;gap:20px;background:#edf4f6;padding:16px;align-items:center}
input{flex:1;accent-color:#007b65}output{min-width:5em;font-weight:700}
small{color:#455e70}a{color:#00705b}</style>
<small>USVM · TypeScript · 14 декабря 2026</small><h1>Как меняется покрытие за 15 секунд</h1>
<p>В девяти запусках фаззер быстро набрал покрытие. USVM первым воспроизвёл все сочетания равенств. Ползунок показывает подтверждённые результаты к выбранному моменту.</p>
""" + figure('ru') + """
<label>Время <input type="range" min="0" max="15000" step="10" value="7500" id="t"><output id="time"></output></label>
<div><table><thead><tr><th>Метод</th><th>Исходы<br>из 78</th><th>Сочетания<br>из 39</th><th>Первый false<br>из 9</th><th>Статус USVM<br>из 9</th></tr></thead>
<tbody>""" + lines + """</tbody></table></div>
<p>Для USVM считаем успешное исполнение в Node.js отдельно от сообщения об опровержении. Для двух гибридов все 160 входов PBT становятся доступны одновременно. Линии перекрываются там, где счёт совпадает.</p>
<p>Данные относятся к трём специально составленным программам. Простой контроль исключён. Варианты генератора и параметры запуска описаны в <a href="results.ru.md">отчёте</a>.</p>
<script>const times=""" + json.dumps(timings) + """;
const range = document.getElementById('t');
function show(){
 const current=Number(range.value);
 document.getElementById('time').textContent=(current/1000).toFixed(2).replace('.',',')+' с';
 for(const [key, series] of Object.entries(times)){
   const cells=document.getElementById(key).querySelectorAll('td');
   series.forEach((list,i)=>cells[i].textContent=(i===3 && ['P','F'].includes(key))?'—':list.filter(x=>x<=current).length);
 }
}
range.oninput=show;show();</script></html>"""
(root / 'coverage.html').write_text(html)
