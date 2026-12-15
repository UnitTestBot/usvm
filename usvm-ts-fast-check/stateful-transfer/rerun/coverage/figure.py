"""Render paired times and independently checked outcomes in a standalone HTML page."""
from collections import defaultdict
import csv
from html import escape
import json
from pathlib import Path
import sys


def number(n):
    return f'{n:,.1f}'.replace(',', ' ').replace('.', ',')


def difference(n):
    if n is None:
        return '—'
    css = 'save' if n > 0 else 'cost' if n < 0 else ''
    sign = '+' if n > 0 else ''
    return f'<span class="{css}">{sign}{number(n)}</span>'


def rows_for(programs):
    for name, pairs in sorted(programs.items()):
        lines = []
        for row in pairs:
            branches = [row[arm+'_outcomes'] or '—' for arm in ('P', 'original', 'candidate')]
            hits = ['да' if row[k+'_hit']=='True' else 'нет' if row[k+'_hit']=='False' else '—'
                    for k in ('P', 'original', 'candidate')]
            fields = [row['seed'], ' / '.join(branches), ' / '.join(hits)]
            for stage in ('pbtReceivedAtMillis', 'wallMs'):
                fields.append(' → '.join(row[arm+'_'+stage] or '—' for arm in ('original','candidate')))
            fields.append(' → '.join(row[arm+'_symbolic'] or '—' for arm in ('original','candidate')))
            if row['feedback'] != 'True' or row['clockOK'] != 'True':
                fields[0] += ' *'
            lines.append('<tr>'+''.join(f'<td>{escape(x)}</td>' for x in fields)+'</tr>')
        yield f'''<details><summary>{escape(name)}</summary><div class="scroll"><table>
        <thead><tr><th>Seed</th><th>Исходы</th><th>Цель</th><th>До USVM, мс</th><th>Процесс, мс</th>
        <th>Статус USVM</th></tr></thead><tbody>{"".join(lines)}</tbody></table></div></details>'''


def main(root):
    data = json.loads((root/'results.json').read_bytes())
    with (root/'pairs.csv').open() as stream:
        rows = list(csv.DictReader(stream))
    panels = []
    for panel, title in (('ten', '10 программ'), ('eight', '8 классов')):
        programs = defaultdict(list)
        for row in rows:
            if row['panel'] == panel:
                programs[row['term']].append(row)
        current = data[panel]
        counts = current['all']
        lines = []
        for key, label in [('standard100', 'fast-check, 100 входов'), ('prefix', 'fast-check, 160 входов'),
                           ('P','fast-check, 18 секунд'), ('original','Гибрид, по одному'), ('candidate','Гибрид, группами')]:
            score = counts[key]
            n, den = score['unique'], score['denominator']
            lines.append(f'<tr><th>{label}</th><td>{n} / {den}</td><td>{number(100*n/den)}%</td>'
                         f'<td>{score["targets"]} / {len(programs)}</td><td>{score["hits"]} / {current["n"]}</td>'
                         f'<td>{score["checked"]} / {current["n"]}</td></tr>')
        panels.append(f'''<section><h2>{title}</h2><div class="scroll"><table><thead><tr><th>Метод</th>
        <th>Исходы if</th><th>Доля</th><th>Цели</th><th>Попадания</th><th>Проверено</th></tr></thead>
        <tbody>{"".join(lines)}</tbody></table></div>
        <p>Исходы и цели объединены по трём повторам. Попадания посчитаны отдельно по каждому запуску.
        В таблицах по программам указаны три последних режима. Время и статус показаны для двух версий гибрида.</p>
        {"".join(rows_for(programs))}</section>''')

    stages = [('Получение покрытия в Node', data['node']['wallMs'])]
    times = data['combined']['equalFeedbackTimed']
    stages += [(label, times[key]) for key, label in [('pbtReceivedAtMillis','От старта кампании до передачи в USVM'),
               ('firstTargetMs','До цели при попадании у обоих'),('elapsedMillis','Кампания'),
               ('wallMs','Весь процесс с JVM')]]
    lines = []
    for index, (label, stage) in enumerate(stages):
        if index == 0:
            n, wins = data['node']['timed'], stage['faster']
            old, new = stage['single'], stage['batch']
        else:
            n, wins = stage['n'], stage['wins']
            old, new = stage['original'], stage['candidate']
        pct = round(100*wins/n, 2)
        lines.append(f'''<tr><th>{label}</th><td>{number(old)}</td><td>{number(new)}</td>
        <td>{difference(stage["medianSaving"])}</td><td><div class="meter"><i style="width:{pct}%"></i></div>
        {wins} / {n}</td></tr>''')
    doc = '''<!DOCTYPE html><html lang="ru"><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>fast-check и USVM · № 806</title>
<style>
*{box-sizing:border-box}body{margin:0 auto;max-width:1140px;padding:3vw 4vw 8vw;background:#fafbf8;color:#162f35;
font:16px/1.5 -apple-system,BlinkMacSystemFont,Arial,sans-serif;font-variant-numeric:tabular-nums}
h1{font-size:clamp(32px,5vw,54px);line-height:1.07;letter-spacing:-.04em;max-width:870px;margin:20px 0}
h2{margin:0 0 18px;letter-spacing:-.02em}p{max-width:860px;color:#415a60}section{margin-top:42px}
small{letter-spacing:.12em;font-weight:600;color:#006958}table{border-collapse:collapse;width:100%;font-size:14px}
.scroll{overflow-x:auto}th,td{padding:12px;text-align:right;border-bottom:1px solid #dbe1e1;white-space:nowrap}
th:first-child,td:first-child{text-align:left;padding-left:0}thead{color:#436068}
.save{color:#007760;font-weight:650}.cost{color:#ab3d1c;font-weight:650}
.meter{display:inline-block;width:78px;margin-right:10px;background:#dce5e4;vertical-align:middle}
i{display:block;height:8px;background:#007562}summary{padding:10px 0;cursor:pointer;font-weight:600}
details{border-bottom:1px solid #dbe1e1}details[open]{padding-bottom:15px}a{color:#005c5e}
</style><small>USVM · № 806 &nbsp; / &nbsp; TYPESCRIPT</small>
<h1>Сколько времени экономит группировка вызовов</h1>
<p>Первые 160 примеров fast-check одинаковы в сравниваемых запусках с подтверждённой передачей.
Вместо отдельного снимка V8 для каждого входа адаптер записывает первый вызов отдельно, затем собирает остальные вместе.</p>
<section><h2>Время в миллисекундах</h2><div class="scroll"><table><thead><tr><th>Что измерено</th>
<th>По одному</th><th>Группами</th><th>Экономия</th><th>Быстрее в парах</th></tr></thead>
<tbody>''' + ''.join(lines) + '''</tbody></table></div>
<p>Первые две числовые колонки показывают медианы. Экономия — медиана разницы внутри пар.
Первая строка измерена в отдельном процессе Node без JVM и преобразования отчёта. Для остальных
строк отобраны пары с одинаковой обратной связью. Исключены разрывы часов от секунды.
Времена этапов вложены друг в друга, суммировать их нельзя.</p></section>
''' + ''.join(panels) + '''
<p>* В паре различается обратная связь, отсутствуют данные или разошлись часы. Для покрытия учитываются
подтверждённые в Node события до истечения 18 секунд, в том числе при SOLVER_UNKNOWN.
Прямой fast-check взят из исходного сравнения с тем же лимитом. Пропуск данных не доказывает недостижимость цели.</p>
<p><a href="pairs.csv">Все пары в CSV</a> · <a href="results.json">Сводка в JSON</a> ·
<a href="results.ru.md">Методика и ограничения</a></p></html>'''
    (root/'coverage.html').write_text(doc, encoding='utf-8')


if __name__ == '__main__':
    main(Path(sys.argv[1]))
