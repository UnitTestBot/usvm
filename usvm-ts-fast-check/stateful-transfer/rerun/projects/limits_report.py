"""Russian supplement to the frozen two-panel TypeScript experiment."""
from collections import Counter

from limits_score import FRESH, PAIRS, UNKNOWN

MODES = dict(P100="fast-check, 100", P160="fast-check, 160", P="fast-check, 18 с",
             U="U · USVM", S="S · 160 примеров → USVM", G="G · гибрид с обратной связью")
CAPTIONS = dict(prior250="прежние 250", prior1000="прежние 1 000", **{"250":"250", "1000":"1 000", "2000":"2 000"})


def num(value):
    return format(value, ",").replace(",", " ")


def pct(value):
    return f"{value:.2f}".replace(".", ",") + "%"


def table(headers, records):
    values = [headers] + [[str(x) for x in row] for row in records]
    assert all(len(row) == len(headers) for row in values)
    widths = [max(4,max(map(len, col))) for col in zip(*values)]
    lines = []
    for i, row in enumerate(values):
        items = [text.rjust(w) if j else text.ljust(w) for j,(text,w) in enumerate(zip(row,widths))]
        lines.append("| " + " | ".join(items) + " |")
        if not i:
            cells = ["-" * (w-1) + (":" if j else "-") for j,w in enumerate(widths)]
            lines.append("| " + " | ".join(cells) + " |")
    return "\n".join(lines)


def limits_part(study):
    ref = study["reference"]
    records = []
    for key in FRESH:
        arms = study["series"][key]
        counts = Counter()
        for arm in arms.values():
            counts.update(arm["status"])
        records.append([CAPTIONS[key], counts[UNKNOWN], counts["TIMEOUT"], counts["ENGINE_FAILURE"],
                        sum(a["stop"].get("DEADLINE", 0) for a in arms.values()),
                        *[arms[a]["total"] for a in "USG"], arms["G"]["targets"], arms["G"]["strict"]])
    totals = table(["мс", "UNKNOWN", "TIMEOUT", "Сбои", "DEADLINE", "U", "S", "G", "Цели G", "Строго G"], records)
    transitions = []
    for left,right in PAIRS:
        item = study["changes"][left+"-"+right]
        delta = item["USG"]
        src = delta["fromUnknown"]
        transitions.append([CAPTIONS[left]+" → "+CAPTIONS[right], sum(src.values()),
                            src.get("NO_VIOLATION_REACHED", 0), src.get(UNKNOWN, 0), src.get("TIMEOUT", 0),
                            delta["becameUnknown"], *[f"+{item[a]['added']} / −{item[a]['lost']}" for a in "USG"]])
    transition_table = table(["Сравнение, мс","Было UNKNOWN","В NVR","Снова UNKNOWN","В TIMEOUT","Новых UNKNOWN",
                              "Δ U","Δ S","Δ G"], transitions)
    fallback = []
    extra = []
    for label in FRESH:
        g = study["series"][label]["G"]
        f = g["fallback"]
        max_ms = "—" if not f["verified"] else f"{f['maxMs']/1000:.3f}".replace(".", ",")
        fallback.append([CAPTIONS[label], f["triggered"], f["verified"], f["affected"], f["plus"], f["late"],
                         f["deliveredBase"], f["deliveredTotal"], f["deliveredTargets"], max_ms])
        for r in study["rows"]:
            if r["label"] != label or r["arm"] != "G":
                continue
            if r["added"] or not r["withinBudget"] or (r["attempted"] and not r["credited"]):
                extra.append([r["project"], r["seed"], CAPTIONS[label], r["status"], len(r["added"]),
                              str(r["elapsedMs"]).replace(".", ","), "да" if r["withinBudget"] else "нет"])
    extra_table = table(["Проект","Seed","мс","Статус G","Добавлено","Общее время, мс","В срок"],extra) if extra else ""
    joint = table(["мс","Запуски P","Зачтено P","Пар с приростом","Прирост","Поздно","G в срок","G + P","Цели","Макс. с¹"],fallback)
    changes = study["changes"]["250-2000"]["USG"]
    old = study["changes"]["prior250-250"]["USG"]
    flips = old["n"] - sum(n for k,n in old["transitions"].items() if k.split("->")[0]==k.split("->")[1])
    sample = ref["n"]
    common_hint = study["hintOnly"]["250"].get("G", {}).get("n", 0)
    load = sum(bool(r["loadFlags"]) for r in study["rows"] if r["label"] in FRESH)
    rechecks = [study["series"][key]["G"]["fallback"] for key in FRESH]
    assert all(r["remaining"] == r["beyondP"] == 0 for r in rechecks)
    assert [r["plus"] for r in rechecks] == [8, 1, 0]
    assert [r["verified"] for r in rechecks] == [21, 10, 7]
    assert [study["series"][k]["G"]["strict"] for k in FRESH] == [3, 14, 14]
    assert study["series"]["2000"]["S"]["status"]["TIMEOUT"] == 3
    assert [study["series"][k]["G"]["status"][UNKNOWN] for k in FRESH] == [21, 10, 9]
    return f"""## Повторные измерения на задачах с неизвестным вердиктом

Выбрал все {study['attempted']} пары, где в исходном эксперименте хотя бы один символьный режим вернул SOLVER_UNKNOWN. Повторил U, S и G при 250, 1 000 и 2 000 мс на запрос Yices. Всего {9*study['attempted']} новых запусков. Сохранил 18 с на кампанию, два параллельных процесса и прежние seed. Шесть порядков лимитов использованы по четыре раза. Порядок U, S и G внутри пары сохранил. Исходный fast-check служит фиксированной точкой сравнения. Его первые 160 примеров сверены по хешу и результатам воспроизведения.

Пар с UNSUPPORTED хотя бы на одном новом лимите — {len(study['excluded'])}. В анализ вошли {sample} пары из {ref['projects']} проектов. HINT был активен при всех трёх лимитах в {common_hint} из {sample} пар. В каждом столбце покрытия максимум {ref['denominator']} исходов, для целей — {ref['targets']}. Здесь fast-check за 18 с покрыл {ref['arms']['P']['total']} исходов. Попаданий в цель — {ref['arms']['P']['targets']} из {ref['targets']}. На каждый лимит приходится {3*sample} запуска U, S и G в сумме. DEADLINE может пересекаться с TIMEOUT. В {load} из {sample*9} запусков зафиксирована параллельная нагрузка, в том числе от второй JVM.

{totals}

### Что изменилось при повторе

Первые две строки сопоставляют прежний и новый запуск с тем же лимитом. Остальные сравнивают новые измерения. NVR обозначает NO_VIOLATION_REACHED. В колонках Δ указано число добавленных и потерянных исходов при переходе к правому лимиту.

{transition_table}

При простом повторе 250 мс вердикт изменился в {flips} из {old['n']} запусков. При переходе с новых 250 на 2 000 мс из прежних UNKNOWN статус NVR получили {changes['fromUnknown'].get('NO_VIOLATION_REACHED',0)} запуска. Ещё три перешли в TIMEOUT в режиме S. У самого G число UNKNOWN составило 21, 10 и 9 соответственно. Здесь отбор зависел от прежних UNKNOWN. Эта серия не оценивает частоту таких вердиктов в остальных проектах.

### Возврат к fast-check с общим таймером

Запускал новый процесс Node только при COMPLETED и вердикте SOLVER_UNKNOWN или ENGINE_FAILURE, если получены все 160 входов и осталось не менее двух секунд. Условие не использует покрытие контрольной группы. Повторяются первые 100 000 примеров с тем же seed, включая префикс. Для каждого нового исхода проверял совпадение входа и результата с независимым воспроизведением в Node.

{joint}

¹ Максимум общего времени среди зачтённых повторных запусков. Монотонный таймер начинался перед запуском JVM и охватывал возврат процесса, обработку результата и при необходимости запуск Node. На повторный запуск отводилось до 2 с. Последующая независимая проверка служит аудитом. Если процедура вернула ответ позже 18 с, в двух столбцах покрытия за эту пару засчитывалось ноль. При внутреннем лимите кампании в предыдущей таблице учитывались входы, подтверждённые в срок. В таблице ниже собраны случаи прироста, опоздания или незачтённого перезапуска.

{extra_table}

**Как выбрать лимит для следующей серии.** При всех трёх лимитах G с возвратом к fast-check дал те же множества исходов, что и прямой fast-check за 18 с, во всех 24 парах. При 250 мс потребовался 21 перезапуск, при 1 000 мс — десять. Для следующей независимой проверки я бы выбрал 1 000 мс с возвратом. При переходе к 2 000 мс число строгих завершений G осталось равным 14, а в S появились три тайм-аута. Если повторный fast-check исключён, только G при 2 000 мс покрыл все 119 исходов прямого режима. Этот выбор сделан после просмотра результатов. Все три варианта сохранены отдельно от основной серии."""


def render(stable, work, curves, completion, study):
    main, pooled = stable["main"], stable["pooled"]
    assert (main["n"],main["projects"],main["denominator"],main["targets"]) == (291,97,1218,288)
    metrics, effects = [], []
    for a, name in MODES.items():
        arm = main["arms"][a]
        unique = pooled["arms"][a]
        metrics.append([name,arm["total"],pct(arm["pct"]),pct(arm["projectMean"]),arm["targets"],
                        unique["total"],unique["targets"]])
    for a in ("P100", "P160", "P", "U", "S", "union"):
        values = stable["comparisons"][a]
        t = values["trials"]
        cnt = values["consistency"]["larger"]
        effects.append([MODES.get(a,"Объединение P160 и U"),t["added"],t["missed"],t["larger"],t["sameSet"],
                        t["smaller"],sum(cnt[1:]),cnt[3],values["pooled"]["larger"]])
    outcomes = table(["Режим","Из 1 218","Доля","Средняя¹","Из 288 целей","Из 406²","Из 96 целей²"], metrics)
    paired = table(["База для G","Только G","Только база","Победы","Равны","Поражения","≥1 раз","3 раза","После ∪"], effects)
    curve = curves["scopes"]["all"]
    points = [p for p in curve["curve"] if p["inputs"] in (100,160,1000,10000,100000,1000000,
                                                           curve["matchCount"],curve["fullSet"],curve["allTargets"])]
    checkpoint = table(["Примеров P","Исходы P","Только G","Только P","Победы G","Победы P","Цели P"],
                       [[num(p["inputs"]),p["P"],p["gained"],p["missed"],p["wins"],p["losses"],p["targets"]] for p in points])
    counts = work["events"]
    timing = work["timing"]
    strict = completion["hint"]["arms"]
    detail = completion["hint"]["comparisons"]["S"]
    statuses = completion["all"]["arms"]
    status_table = table(["Режим","NVR","UNKNOWN","TIMEOUT","Сбои","DEADLINE","Строго","Процесс >18 с"],
                         [[a, q["status"]["NO_VIOLATION_REACHED"],q["status"]["SOLVER_UNKNOWN"],q["status"]["TIMEOUT"],
                           q["status"]["ENGINE_FAILURE"],q["stop"]["DEADLINE"],q["strict"],q["late"]] for a,q in statuses.items()])
    return f"""# Что даёт гибрид USVM и fast-check на 97 проектах TypeScript

[Интерактивный график](curve.html) · [По проектам](projects.csv) · [По повторам](matches.csv) · [Число примеров и время](effort.csv) · [Статусы](completion.csv) · [Лимиты Yices](limits.csv)

**При 100 примерах fast-check гибрид добавил 106 исходов ветвлений и 40 попаданий в заранее выбранный оператор. При лимите 18 секунд полный fast-check покрыл на восемь исходов больше гибрида и достиг тех же целей.** Обратная связь относительно простой последовательной схемы дала два дополнительных исхода в одном повторе. Гораздо чаще различалось строгое завершение кампаний.

## Исходная серия

Исследовано по одной функции из 127 проектов. Из 381 пары «проект × seed» исключено 90 пар из 30 проектов, в которых хотя бы один символьный режим вернул UNSUPPORTED. Для каждой исключённой пары убраны все режимы, включая fast-check. SOLVER_UNKNOWN сохранён. В двух сериях осталось 85 и 12 проектов соответственно. Условия отбора различаются, поэтому совместные числа описывают только эту выборку. Прежние 18 сценариев в неё не входят.

В каждом повторе считаются оба исхода синтаксических if внутри выбранной функции. Цель — попадание в заранее заданный оператор с подтверждённым достижимым примером. Безусловная цель clamp исключена из подсчёта попаданий. Только три модуля проверяют содержательные свойства. В остальных задачах проверяется достижимость. По этим данным нельзя оценить долю покрытия всего репозитория или выигрыш в числе проверенных свойств.

{outcomes}

¹ Среднее покрытия функций с одинаковым весом каждого проекта. Общая доля взвешена по числу исходов.{'  '}
² Для каждого проекта результаты трёх seed объединены как множества. Один и тот же исход считается один раз.

{paired}

Победы и поражения считаются по числу исходов в паре, равенство — по точному совпадению наборов. Последние три столбца считают проекты с выигрышем хотя бы раз, во всех трёх повторах и после объединения трёх seed каждого режима. Повторы внутри проекта зависимы. Объединение P160 и U служит проверкой вклада компонентов, для него использованы результаты двух отдельных запусков.

## Вклад компонентов

В G только префикс дал 143 исхода, только символьная часть — 95, обе части — 897. Из 288 попаданий 58 получены только префиксом, 36 только символьной частью, 194 обеими. Символьный этап G мог пропускать уже виденные входы, поэтому его результаты внутри G нельзя приравнять к самостоятельному U.

Относительно U гибрид добавил 56 исходов. На тайм-ауты U пришлось 45, на ошибки движка — 6, на SOLVER_UNKNOWN — 5. В 201 паре со статусом NO_VIOLATION_REACHED у U наборы совпали. Из 56 дополнительных исходов 54 уже были в первых 160 примерах. Два оставшихся исхода получены в microsoft/fluentui, getInitialsLatin, seed 343172429. Это единственная победа над S. В двух других повторах те же исходы были в префиксе, а в этом повторе fast-check нашёл оба на примере 188. Изолировать эффект одного селектора по этому наблюдению нельзя.

После удаления пар с TIMEOUT или ENGINE_FAILURE в любом из U, S, G остаются 219 пар из 74 проектов. Число исходов из 934 у P100, P160, P за 18 с, U, S и G равно 780, 787, 874, 861, 866 и 866. В срезе из 85 представителей сходных функций у G и P160 соответственно 934 и 851 из 996. Это дополнительная группировка обеих серий по семействам исходного исследования с объединением двух реализаций RGB → HSL.

## Сколько примеров требуется fast-check

Числа восстановлены по индексам первых наблюдений в прямых запусках Node. Каждый порог задаёт одинаковое число примеров на каждый запуск fast-check. Покрытие G фиксировано. Для всех 291 пар доступны как минимум {num(curve['maximum'])} примеров.

{checkpoint}

Медиана до совпадения с G по всем парам составила 8 примеров. В 59 парах, где G превосходил первые 160 примеров, медиана составила 8 873. При {num(curve['matchCount'])} примерах впервые сравнялись суммы. По восемь исходов оставались уникальными для каждой стороны. Для попадания во все цели потребовалось до {num(curve['allTargets'])} примеров, для включения всех исходов G — до {num(curve['fullSet'])}. Все пять случаев свыше миллиона приходятся на три повтора mystenlabs/ts-sdks и по одному у двух функций RGB → HSL. Во всех трёх поражениях G от полного fast-check разница связана с hopding/pdf-lib, reduceRotation.

**Проверка при сопоставимом числе записанных событий.** Для каждого G взял N как размер префикса плюс все записи символьной перепроверки, включая отброшенные. Всего {num(counts['prefix'])} примеров префикса и {num(counts['inputs']+counts['goals'])} записей, из них {counts['unknownReplays']} с результатом UNKNOWN при воспроизведении. N от {counts['minN']} до {counts['maxN']}, медиана {counts['medianN']}. При N примерах на пару fast-check получил 1 040 исходов и 252 попадания, при 2N — 1 052 и 255. Даже при 2N у G остаётся преимущество в 83 исхода и 33 попадания без потерь. N не учитывает поиск, работу решателя, пропущенные кандидаты или внутренние вызовы при воспроизведении. Эти бюджеты нельзя считать равными по затратам.

**Наблюдения о времени.** Для одного и того же множества исходов G взята последняя из отметок первого достижения каждого исхода. Медианы по всем парам составили {round(timing['all']['medianPms'])} мс у P и {num(timing['all']['medianGms'])} мс у G. В 59 парах с преимуществом относительно P160 — {round(timing['winsVsP160']['medianPms'])} и {num(timing['winsVsP160']['medianGms'])} мс. Внутренняя отметка P была меньше в {timing['all']['pEarlier']} из 291 пары. Node ставил отметки после каждого примера. G отмечал получение всего префикса и завершение нативных проверок по таймеру кампании. Запуски шли параллельно, в {timing['all']['loadFlagged']} запусках G отмечена сторонняя нагрузка. Эти отметки не дают оценки коэффициента ускорения.

## Строгое завершение

{status_table}

NVR означает NO_VIOLATION_REACHED. DEADLINE — причина остановки, которая может встречаться и вместе с NVR. В исходных измерениях учитывались только входы, подтверждённые в пределах внутренних 18 с. Строгое завершение требует успешного выхода, COMPLETED, NVR, отсутствия нерешённых запросов, пропусков и отброшенных входов, полного префикса при его наличии и активного HINT для G.

В шести парах с работающим движком подсказка не поддерживалась, поэтому включился BFS. Среди {strict['G']['n']} пар с активным HINT строгих завершений у G было {strict['G']['strict']}, у S — {strict['S']['strict']}, у U — {strict['U']['strict']}. Только G из пары G и S прошёл критерий {detail['gOnly']} раз, только S — {detail['otherOnly']}. Из {detail['gOnly']} побед на тайм-ауты S пришлось {detail['winAgainst']['TIMEOUT']}. Это показатель завершения конкретного протокола. Он не гарантирует исчерпывающий поиск и не доказывает свойства.

{limits_part(study)}

## Файлы для проверки

В CSV и JSON символ P без числа означает прямой fast-check за 18 с. В [таблице лимитов](limits.csv) метки prior250 и prior1000 отведены прежним измерениям. Столбцы edges и added содержат позиции условий и исходы внутри функции. В [полном расчёте](limits.json) есть переходы статусов, точные разности множеств, время возврата и добавленные исходы. Новые старты Node не меняют исходную таблицу 97 проектов.

Общие настройки включают Node 22.23.1, fast-check 4.9.0, TypeScript 5.9.2, JDK 11 и seed 343172429, −1435519424, 1053063763. План и хеши запросов зафиксированы до новых запусков. Локальный архив содержит исходные записи, квитанции воспроизведения, скрипты и инструкции для пересчёта без запуска JVM. В нём есть пути рабочей машины и фрагменты стороннего кода. Для передачи подготовлен отдельный архив с таблицами.
"""
