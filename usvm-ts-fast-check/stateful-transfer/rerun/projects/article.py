"""Produce the numerical supplement from the verified comparisons."""
from collections import defaultdict

from launch import SEEDS


def table(header, rows, *, labels=1):
    values = [list(map(str, r)) for r in [header, *rows]]
    assert all(len(r) == len(header) for r in values)
    widths = [max(3, *(len(v) for v in col)) for col in zip(*values)]

    def line(row):
        cells = [v.ljust(w) if i < labels else v.rjust(w) for i, (w, v) in enumerate(zip(widths, row))]
        return "| " + " | ".join(cells) + " |"

    separator = ["-"*w if i < labels else "-"*(w-1)+":" for i,w in enumerate(widths)]
    return "\n".join([line(values[0]), line(separator), *(line(r) for r in values[1:])])


MODES = {"P100":"fast-check, 100 входов", "P160":"fast-check, 160 входов", "P":"fast-check, 18 с",
         "U":"USVM", "S":"160 входов → USVM", "G":"Гибрид с обратной связью"}
REFS = {**MODES, "union":"Объединение P160 и U", "prefix":"Начальная часть G", "symbolic":"Символьная часть G"}


def number(value):
    return f"{value:,}".replace(",", " ")


def pct(x):
    return f"{x:.2f}".replace(".", ",") + "%"


def delta(m, b):
    difference = m["arms"]["G"]["pct"] - m["arms"][b]["pct"]
    return f"{difference:+.2f}".replace(".", ",") + " п. п."


def overview(s):
    m, pooled = s["main"], s["pooled"]
    rows = []
    for arm, label in MODES.items():
        r, p = m["arms"][arm], pooled["arms"][arm]
        rows.append([label, f'{r["total"]}/{m["denominator"]}', pct(r["pct"]), pct(r["projectMean"]),
                     f'{p["total"]}/{pooled["denominator"]}', f'{r["targets"]}/{m["targets"]}',
                     f'{p["targets"]}/{pooled["targets"]}'])
    return table(["Режим", "Исходы", "Доля", "Средняя по проектам", "Уникальные", "Попадания", "Цели ≥1 раза"], rows)


def pairs(s):
    rows = []
    for b in ("P100", "P160", "P", "U", "S", "union", "prefix", "symbolic"):
        d = s["main"]["pairs"]["G-"+b]
        rows.append([REFS[b], d["added"], d["missed"], d["larger"], d["sameSet"], d["smaller"],
                     d["mixed"], d["targetsAdded"], d["targetsLost"]])
    return table(["С чем сравниваем G", "+ исходы", "− исходы", "Больше", "Совпали", "Меньше",
                  "Смешанные", "+ цели", "− цели"], rows)


def controls(s):
    rows = []
    for n, checkpoint in s["checkpoints"].items():
        rows.append([number(int(n)), checkpoint["n"], f'{checkpoint["total"]}/{checkpoint["denominator"]}',
                     checkpoint["targets"], checkpoint["added"], checkpoint["lost"]])
    return table(["Входов fast-check", "Пар", "Исходы", "Попадания", "Только G", "Только fast-check"], rows)


def subsets(s):
    choices = {"module":"Модули со свойствами", "transfer":"Модули с проверкой покрытия",
               "numeric":"Числовые тела", "encoded":"Строки или логические аргументы",
               "large":"Домен больше 160 входов", "multiIf":"Не меньше двух if",
               "reviewed":"Один пример из семейства", "owners":"Один проект на владельца",
               "noTestHelper":"Без tensorflow/tfjs, test_util.ts",
               "symbolicAvailable":"Есть вход отдельного USVM", "strictG":"Строго завершился G",
               "hint":"Активен HINT", "noEngineFailure":"Без ENGINE_FAILURE",
               "withUnknown":"Только NO_VIOLATION_REACHED и SOLVER_UNKNOWN",
               "strict":"Строго завершились все режимы", "allStrictSeeds":"Строго завершились все три повтора"}
    choices.update({str(seed): f"Seed {seed}" for seed in SEEDS})
    data = [("Все", s["main"]), ("Файлы целиком", s["files"])]
    data.extend((label,s["subsets"][k]) for k,label in choices.items() if s["subsets"][k]["n"])
    rows = [[label, m["projects"], m["n"], m["denominator"], *(m["arms"][a]["total"] for a in MODES)]
            for label, m in data]
    return table(["Срез", "Проекты", "Пары", "Возможно", *MODES], rows)


def status(s):
    statuses = sorted({k for v in s["status"].values() for k in v["status"]})
    rows = [[k, *(s["status"][a]["status"].get(k,0) for a in "USG")] for k in statuses]
    for k,label in (("confirmed","Есть подтверждённые входы"),("missing","Нет подтверждённых входов"),
                    ("strict","Строго завершены"),("unresolved","Остались нерешённые запросы"),
                    ("omitted","Отброшено завершённых кандидатов"),("unchecked","Без зачтённой проверки¹"),
                    ("skipped","Точные дубликаты PBT"),("watchdog","Остановлены внешним лимитом")):
        rows.append([label, *(s["status"][a][k] for a in "USG")])
    return table(["Статус или показатель", "U", "S", "G"], rows)


def stability(s):
    rows=[]
    for b in ("P100","P160","P","U","S"):
        counts=s["comparisons"][b]["consistency"]
        plus, minus = counts["larger"], counts["smaller"]
        rows.append([REFS[b], sum(plus[1:]), *plus[1:], sum(minus[1:]), *minus[1:]])
    return table(["С чем сравниваем G", "Больше ≥1", "1 раз", "2 раза", "3 раза", "Меньше ≥1", "1 раз", "2 раза", "3 раза"], rows)


def exceptions(s):
    by_term = defaultdict(list)
    for r in s["rows"]:
        p, g = set(r["branches"]["P"]), set(r["branches"]["G"])
        if p != g or r["hits"]["P"] != r["hits"]["G"]:
            by_term[r["term"]].append(r)
    if not by_term:
        return "При лимите 18 секунд наборы исходов и попадания совпали для всех пар."
    rows = []
    for key,runs in sorted(by_term.items()):
        d = s["cases"][key]
        diff = [len(r["branches"]["G"])-len(r["branches"]["P"]) for r in runs]
        goals = sum(int(r["hits"]["G"])-int(r["hits"]["P"]) for r in runs)
        codes = ", ".join(sorted({r["arms"]["G"]["status"] or "NONE" for r in runs}))
        rows.append([d["project"], d["name"], len(runs), f"{sum(diff):+d}", f"{goals:+d}", codes])
    return table(["Проект", "Функция", "Различались", "Δ исходы", "Δ цели", "Статус G"], rows, labels=2)


def solver_check(s):
    test = s["retest"]
    if not test["scheduled"]:
        return "В этой серии не было SOLVER_UNKNOWN."
    if not test["rows"]:
        return "Все повторные запуски исключены из сопоставления по признаку UNSUPPORTED."
    rows = []
    for a, c in test["changes"].items():
        next_status = c["nextStatus"]
        rows.append([a, c["initial"], next_status.get("NO_VIOLATION_REACHED", 0),
                     next_status.get("SOLVER_UNKNOWN",0), next_status.get("TIMEOUT", 0),
                     c["becameUnknown"], c["current"], c["added"], c["lost"]])
    body = table(["Режим","Было UNKNOWN","→ завершено","→ UNKNOWN","→ тайм-аут","Новых UNKNOWN",
                  "Стало UNKNOWN","+ исходы","− исходы"], rows)
    before, after = test["original"], test["rerun"]
    return f"""В каждом сравнении с хотя бы одним `SOLVER_UNKNOWN` заново запустили U, S и G. Изменили только лимит Yices на один запрос с 250 до 1 000 мс. Для прямого режима использовали исходную запись. Общий лимит сохранили равным 18 секундам. Число сопоставимых повторов после отсева — {after['n']} из {test['scheduled']}.

{body}

Колонки со стрелкой относятся к прежним UNKNOWN. Последние две колонки учитывают все повторно запущенные режимы на общей выборке. Покрытие G при 250 мс составило {before['arms']['G']['total']}/{before['denominator']}, при 1 000 мс — {after['arms']['G']['total']}/{after['denominator']}. Число попаданий осталось прежним — {after['arms']['G']['targets']} из {after['targets']}. Смена статуса при повторе не доказывает, что причиной был лимит. Отбор по первому вердикту и колебания нагрузки могут влиять на повтор. Первые результаты сохранены без замены."""


def section(name, summary):
    s = summary
    m, states = s["main"], s["status"]
    restart = s["restart"]
    a = s["subsets"]["symbolicAvailable"]["pairs"]["G-U"]
    c = s["direct"]
    verified = s["subsets"]["matched"]["n"]
    skipped = states["G"]["skipped"]
    selector = states["G"]["selector"]
    overhead = s["budgetCheck"]
    excluded = sum(v["excludedOutcomes"] for v in overhead.values())
    lost = sum(v["excludedTargets"] for v in overhead.values())
    return f"""## {name}

{overview(s)}

Разница в покрытии G относительно 100 входов fast-check составила {delta(m,'P100')}, относительно 160 входов — {delta(m,'P160')}, относительно полной серии fast-check — {delta(m,'P')} Разница с отдельным USVM составила {delta(m,'U')}

### Какие исходы добавляет каждая часть

{pairs(s)}

Плюс означает исход, который нашёл только G. Минус означает исход, найденный только сравниваемым режимом. «Больше» и «меньше» сравнивают размер наборов в парах. «Совпали» означает точное совпадение. Смешанные пары содержат уникальные исходы с каждой стороны и могут различаться по размеру.

Оба гибрида получили все 160 исходных входов в {verified} из {m['n']} сравнений. В парах с хотя бы одним подтверждённым входом U число дополнительных исходов у G составило {a['added']}, число пропущенных — {a['missed']}. Объединение P160 и U построено по двум запускам. Оно помогает отделить вклад начальных входов от изменения поиска.

### В скольких проектах эффект повторился

{stability(s)}

### Как меняется сравнение при увеличении числа примеров

{controls(s)}

Прямой fast-check выполнил от {number(c['min'])} до {number(c['max'])} примеров за запуск. В {c['enumerated']} повторах первые 160 входов исчерпали весь заданный домен. Промежуточные точки получены из индексов первого достижения каждого исхода в полном запуске.

### Где результаты G и fast-check за 18 секунд различаются

{exceptions(s)}

### Увеличенный лимит решателя

{solver_check(s)}

### Отдельная проверка возврата к fast-check

После просмотра результатов основной серии мы проверили один способ сократить потери. Если G завершился со статусом `SOLVER_UNKNOWN` или `ENGINE_FAILURE`, получил 160 входов и из 18 секунд по внешнему таймеру осталось хотя бы две, мы отдельно запускали fast-check с тем же seed на {number(restart['count'])} примеров с внешним лимитом 2 секунды. Критерий не использует сведения о том, проиграл ли конкретный запуск. Первые 160 входов генерировались заново. Каждый новый исход сверялся с ранее воспроизведённым входом прямого режима.

Число проектов в проверке — {restart['projects']}. В дополнительный лимит уложились {restart['success']} из {restart['eligible']} запусков. Число восстановленных исходов — {restart['added']}, дополнительных попаданий — {restart['goals']}. После объединения не осталось пропусков относительно полного прямого режима. Две фазы запускались раздельно. В основные результаты добавка не входит. Для оценки времени и подтверждения на новых данных нужен единый запуск с заранее фиксированным переключением.

### Устойчивость результата

{subsets(s)}

### Завершение символьного поиска

{status(s)}

¹ Счётчик включает непроверенные входы и попытки без подтверждения в срок. Из него вычтены только доказанные совпадения с начальной серией. Точных дубликатов у G — {skipped}. Число таких входов и число отброшенных кандидатов указаны в штуках, остальные статусы считаются по запускам.

Число запусков G с HINT — {states['G']['hint']} из {m['n']}, с BFS — {selector.get('BFS',0)}. В {states['G']['rerouted']} запусках G подсказки меняли выбор между несколькими состояниями. Изменение порядка поиска само по себе не означает прироста покрытия.

Если перенести все издержки процесса до первого входа и добавить 2 мс на округление, за пределами 18 секунд окажутся {excluded} первых наблюдений исходов и {lost} первых попаданий по четырём режимам. Это проверка устойчивости к границам таймера. Она не даёт оценки ускорения.
"""


def english(panels):
    rows = []
    for key, (_, s) in panels.items():
        m = s["main"]
        for mode in MODES:
            r, p = m["arms"][mode], s["pooled"]["arms"][mode]
            rows.append([key, mode, m["projects"], m["n"], f'{r["total"]}/{m["denominator"]}',
                         f'{r["pct"]:.2f}', f'{r["projectMean"]:.2f}', f'{p["total"]}/{s["pooled"]["denominator"]}',
                         f'{r["targets"]}/{m["targets"]}'])
    body = table(["Panel","Mode","Projects","Trials","Outcomes","Micro %","Macro %","Union","Hits"],rows,labels=2)
    return f"""# Numerical supplement for TypeScript coverage experiments

{body}

Each project contributes one target function or method and three paired seeds. The two outcomes of each syntactic if in that function define the denominator. Micro coverage weights each outcome equally. Macro coverage gives each project equal weight. Union counts each outcome once per project across seeds. Hits count executions reaching the designated statement once per trial and exclude the unconditional clamp target.

P100 and P160 use the first 100 and 160 inputs from P, a direct Node.js fast-check run. U uses USVM alone. S runs a 160-input prefix followed by USVM. G additionally enables coverage feedback, replay prioritization and duplicate suppression. Each full run has an internal 18-second budget. We retained timely validated observations from incomplete runs and assigned zero confirmed outcomes where no such evidence exists. Paired seeds are repeated observations on the same code. Concurrent execution prevents a latency comparison.

We attempted ten complete modules and 95 extracted function bodies in the main panel, plus 22 additional bodies selected with broader scalar types and an expanded string table. We removed the entire project and seed comparison when any USVM mode returned UNSUPPORTED. We retained SOLVER_UNKNOWN and reported its paired 1,000 ms sensitivity check separately in solver-1000.csv. The original per-query limit was 250 ms. Three retained modules check functional properties. These samples do not estimate whole-project coverage or rates of property violations.

The projects.csv file contains project-level counts. The pairs.csv file identifies each seed, execution status and paired difference. The differences.csv file lists outcome identities in observer coordinates and the direct generator's first discovery index. The metrics.json file contains subset analyses, and coverage.json contains the sets behind the interactive figure. The exported tables omit the upstream source code.

We repeated all three symbolic modes for the retained project and seed pairs with at least one SOLVER_UNKNOWN. The full 18-second budget was unchanged. The separate restart experiment used 100,000 freshly generated fast-check inputs with the same seed after eligible incomplete searches. We selected this rule after reviewing the initial results and kept it outside the main comparison. The phases did not run end to end.
"""


def combined(panels):
    studies = [s for _,s in panels.values()]
    targets = sum(s["main"]["targets"] for s in studies)
    possible = sum(s["main"]["denominator"] for s in studies)
    unique = sum(s["pooled"]["denominator"] for s in studies)
    rows = []
    for arm, label in MODES.items():
        covered = sum(s["main"]["arms"][arm]["total"] for s in studies)
        union = sum(s["pooled"]["arms"][arm]["total"] for s in studies)
        hits = sum(s["main"]["arms"][arm]["targets"] for s in studies)
        rows.append([label, f"{covered}/{possible}", pct(100*covered/possible), f"{union}/{unique}", f"{hits}/{targets}"])
    return table(["Режим", "По повторам", "Доля", "Уникальные", "Попадания"], rows)


def render(panels):
    main, extra = panels["main"][1], panels["extra"][1]
    m = main["main"]
    d = m["pairs"]
    g, fast = m["arms"]["G"], m["arms"]["P"]
    same = d["G-S"]["sameSet"]
    gains = main["comparisons"]["P100"]["consistency"]["larger"]
    ext = extra["main"]
    total = m["projects"] + ext["projects"]
    count = m["n"] + ext["n"]
    lines = f"""# Покрытие TypeScript в {total} проектах

[Сравнить проекты](coverage.html) · [Таблица проектов](projects.csv) · [Все сравнения](pairs.csv) · [Различия по исходам](differences.csv) · [Проверка лимита решателя](solver-1000.csv) · [Таблицы на английском](tables.en.md) · [Статистика](metrics.json)

**В основной серии гибрид покрыл {g['total']} из {m['denominator']} исходов, первые 100 входов fast-check — {m['arms']['P100']['total']}, полный fast-check за 18 секунд — {fast['total']}.** Число проектов, где гибрид хотя бы раз обошёл первые 100 примеров по покрытию, — {sum(gains[1:])} из {m['projects']}. В {gains[3]} проектах выигрыш повторился трижды. При одинаковом лимите у гибрида {d['G-P']['larger']} побед и {d['G-P']['smaller']} поражения по числу исходов. С последовательным режимом без передачи покрытия у него совпали наборы исходов в {same} из {m['n']} пар.

Первоначальная выборка включала 127 проектов. Если хотя бы один из трёх символьных режимов вернул `UNSUPPORTED`, исключали весь повтор этого проекта вместе с fast-check. Исключено {main['sample']['excluded']} сравнений из основной серии и {extra['sample']['excluded']} из дополнительной. В расчёт вошло {count} из 381 сравнения на {total} проектах. `SOLVER_UNKNOWN` сохранён. `TIMEOUT` и `ENGINE_FAILURE` видны в статусах и дополнительно исключены в специальном срезе. Неподдержанная подсказка о покрытии при работающем USVM означает возврат к BFS. Такие случаи выделены отдельно от вердикта движка.

В дополнительной серии осталось {ext['projects']} проектов. Результаты G и полного fast-check составили {ext['arms']['G']['total']} и {ext['arms']['P']['total']} из {ext['denominator']} исходов. Условия отбора различались. Результаты прежних 18 сценариев из 14 проектов в обе таблицы не входят.

## Описательная сумма двух серий

{combined(panels)}

В основной серии переход со 100 к 160 случайным входам добавил {m['arms']['P160']['total']-m['arms']['P100']['total']} исходов. Символьная часть после 160 входов добавила ещё {d['G-P160']['added']}. Против отдельного USVM гибрид получил {d['G-U']['added']} дополнительных исходов. Если объединить результаты первых 160 входов с отдельным USVM, итоговые наборы совпадают с гибридом в {d['G-union']['sameSet']} из {m['n']} сравнений.

Все потери основной серии относительно прямого fast-check связаны с `hopding/pdf-lib`. Для `reduceRotation` нужны углы, при которых остаток после деления числа четвертей оборота на четыре равен 1, 2 или 3. При 250 мс на запрос G каждый раз получил `SOLVER_UNKNOWN`. В отдельной проверке возврат к генерации восстановил восемь пропущенных наблюдений.

Увеличение лимита Yices до 1 000 мс на том же `reduceRotation` вернуло семь из восьми пропусков. В трёх повторах G покрыл 8, 7 и 8 исходов из 8 вместо 5, 5 и 6. На других функциях основной серии покрытие G не изменилось. В отдельных запусках USVM увеличение лимита также дало регрессию. На `temporal-polyfill` при seed 1053063763 режим U получил `SOLVER_UNKNOWN` и потерял один исход.

В дополнительной серии G один раз превзошёл S и объединение P160 с U. В `microsoft/fluentui` на `getInitialsLatin` при seed 343172429 он прошёл семь исходов вместо пяти, а U и S достигли лимита времени. Полная серия fast-check покрыла обе недостающие ветви на 188-м входе. В двух других повторах их уже содержали первые 160 входов. Этого примера недостаточно, чтобы приписать выигрыш одному HINT.

## Как читать числа

* Каждому проекту соответствует одна функция или метод. В основной серии у 177 условий `if` есть 354 синтаксических исхода. Отдельно считаем три повтора, поэтому в основной оценке 1 062 возможных наблюдения. Один и тот же исход внутри повтора засчитывается один раз. В столбце «Уникальные» объединяем три повтора на каждой функции. Доля относится к исходам `if` в этой функции. Достижимость всех синтаксических исходов не гарантирована.
* Заранее выбрана одна инструкция на задачу. Попаданием считаем её исполнение хотя бы одним подтверждённым входом за повтор. У `knownasrazi/clamp` до цели доходит любой допустимый вход. В основной серии для попаданий остаются 84 цели и 252 наблюдения. Покрытие этой функции сохранено.
* В трёх оставшихся модулях со свойствами проверяются порядок извлечения из очереди, ограничение диапазона и расстояние между строками. У остальных задач обёртка вызывает код и возвращает `true`. Результат характеризует покрытие. Подтверждённых нарушений свойств в серии нет.
* P — прямой fast-check 4.9.0 на Node.js 22.23.1 с независимыми целочисленными генераторами. P100 соответствует обычному числу проверок в fast-check. P160 соответствует длине начальной серии гибрида. Это части одной последовательности. JVM используется для USVM и управления его запусками Node.
* U запускает USVM отдельно. S сначала получает до 160 примеров и затем запускает USVM без передачи покрытия. G включает HINT, передачу покрытия, приоритет нативной проверки и пропуск точных повторов. Сравнение G и S измеряет совокупный эффект этих механизмов. В обеих сериях использована оптимизированная пакетная обработка покрытия.
* Каждый полный режим получает 18 секунд по собственному таймеру. В S и G до 6 секунд отведено начальной серии. Использованы Yices с лимитом 250 мс на запрос, до 256 сохранённых завершённых входов и три одинаковых значения seed. Запуски шли параллельно, поэтому выводов о скорости нет.
* Засчитываем принятые в срок входы после повторного воспроизведения в Node с проверкой исходного и инструментированного кода. Для P повторно проверены первые 160 и все входы, давшие новый исход или первое попадание. Для U, S и G проверены все зачтённые входы. При неполном поиске сохранены подтверждённые наблюдения, при отсутствии входов указано ноль подтверждённых исходов. Строгий срез требует успешного завершения, полного префикса при его наличии, отсутствия потерь и нерешённых запросов, а для G ещё и активного HINT.
* В пяти сохранённых наборах npm было 40 817 записей из 285 проектов. Статический отбор дал 651 функцию из 113 проектов. После проверки достижимости, исключения повторов и прежних проектов выбрано 95 тел. Они исполняются с отдельным объявлением функции и без инициализации библиотеки. В десяти других проектах взяты целые модули. После исключения неподдержанных задач осталось 77 тел и 8 полных модулей. Из 406 исходов по этим файлам 52 находятся за пределами целевых функций. Для сопоставимости с прежними данными ниже есть оба знаменателя.
* Идентификаторы проектов приведены к виду «владелец/репозиторий». В отобранной части основной серии 76 владельцев. Числовой идентификатор доступен у части проектов. В широком срезе сходных функций оставлено 74 представителя по порядку имени проекта. Задачи из одного проекта и близкие реализации не становятся независимыми от смены seed.
* До исключения неподдержанных задач в дополнительной серии 17 тел взяты из оставшихся npm-проектов и 5 из другого локального корпуса TypeScript. Допущены скалярные варианты объединений типов, простые индексы и возвращаемые объекты. Длина словаря выросла с 16 до 32 строк. Числовые аргументы извлечённых функций задавались целыми от −1 000 000 до 1 000 000, логические кодировались нулём и единицей. Эти домены допускают значения вне обычных сценариев применения.

"""
    lines += section(f"Основная серия · {m['projects']} проектов", main)
    lines += "\n" + section(f"Дополнительная серия · {ext['projects']} проектов", extra)
    lines += """
## Границы вывода

Выборка состоит из доступных для воспроизведения фрагментов TypeScript. Для всех первоначально отобранных 117 извлечённых функций сохранены происхождение, точные границы и контрольные суммы тел. У части пакетов нет локального текста лицензии. В табличное приложение исходники не включены. Исследование не оценивает покрытие библиотек целиком, частоту дефектов, выигрыш во времени или перенос результата на другие генераторы.
"""
    return {"results.ru.md": lines.encode(), "tables.en.md": english(panels).encode()}
