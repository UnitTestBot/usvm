"""Data and runtime identities for the four-arm waves and the separate paired study of #714."""
import hashlib
import io
import json
from itertools import product
from pathlib import Path
from zipfile import ZipFile

STUDY = "f4c5052acb3b5c6406fa366066617ac1f806bd47bb101ce163d7abca1b2b5db6"
CLASSES = "480c50475a25d613bdf40c0a270ddf56e2dc49f1a2109c852aa61b371406e685"
BASE = "study/reproduction/"
ARMS = dict(PBT_ONLY="P", SYMBOLIC_ONLY="U", SEQUENTIAL="S", COVERAGE_FEEDBACK="G")
WAVES = {"source": ("panel-local", "panel-upstream"), "arithmetic": ("arithmetic",)}


def sha(data):
    return hashlib.sha256(data).hexdigest()


def opened(path, expected=STUDY):
    data = path.read_bytes()
    if not __debug__ or sha(data) != expected:
        raise ValueError("Use the original archive and Python without -O")
    return ZipFile(io.BytesIO(data))


def read(z, name):
    return json.loads(z.read(BASE + name))


def save(path, obj):
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("x", encoding="utf-8") as out:
        json.dump(obj, out, sort_keys=True, allow_nan=False, indent=2)
        out.write("\n")


def scheduled_request(z, plan, wave, panel, term, seed, mode):
    assert seed in plan["seeds"] and mode in plan["arms"]
    label = f"{panel}/raw/{term}/{seed}/{mode}"
    request = read(z, label + "/request.json")
    config = request["configuration"]
    assert request["mode"] == mode and config["seed"] == seed and config["timeoutMillis"] == 18000
    assert config["numRuns"] == (160 if ARMS[mode] in "SG" else 1000000)
    assert request.get("statementCoverageFeedback", False) == (ARMS[mode] == "G")
    return dict(wave=wave, panel=panel, term=term, seed=seed, mode=mode, arm=ARMS[mode], label=label), request


def schedule(z):
    for wave, panels in WAVES.items():
        plan = read(z, "plan.json" if wave == "source" else "arithmetic/plan.json")
        assert plan["workers"] == 3 and plan["budgetMs"] == 18000 and plan["watchdogMs"] == 28000
        for panel in panels:
            for term, seed, mode in read(z, panel + "/frozen.json")["tasks"]:
                yield scheduled_request(z, plan, wave, panel, term, seed, mode)


def paired_schedule(z):
    plan = read(z, "paired/plan.json")
    assert plan["workers"] == 3 and plan["budgetMs"] == 18000 and plan["watchdogMs"] == 28000
    assert plan["arms"] == ["PBT_ONLY", "COVERAGE_FEEDBACK"]
    assert plan["prefixLimitMs"] == 6000 and plan["prefixCount"] == 160
    assert set(plan["seeds"]).isdisjoint(read(z, "plan.json")["seeds"] + read(z, "arithmetic/plan.json")["seeds"])

    tasks = read(z, "paired/frozen.json")["tasks"]
    terms = [item["id"] for item in read(z, "paired/source/manifest.json")]
    assert len(tasks) == 120 and set(map(tuple, tasks)) == set(product(WAVES, terms, plan["seeds"], plan["arms"]))
    assert read(z, "paired/source/native.json") == read(z, "paired/arithmetic/native.json")
    for wave in WAVES:
        frozen = read(z, f"paired/{wave}/frozen.json")
        assert frozen["tasks"] == [t[1:] for t in tasks if t[0] == wave]
        # The paired manifest records the arithmetic replacement alongside the original JS file.
        hashes = frozen["originalRuntimeHashes"]
        pins = {"dist/src/" + Path(k).name: v for k, v in hashes.items() if k.startswith("adapter/")}
        if wave == "arithmetic":
            replacement, = [v for k, v in hashes.items() if k.startswith("other/") and k.endswith("-execute-property.js")]
            pins["dist/src/execute-property.js"] = replacement
        assert pins == adapter_pins(z, wave)

    requests = {}
    for wave, term, seed, mode in tasks:
        job, request = scheduled_request(z, plan, wave, "paired/" + wave, term, seed, mode)
        assert requests.setdefault((term, seed, mode), request) == request
        if job["arm"] == "G":
            assert request["pbtAllocationMillis"] == plan["prefixLimitMs"]
        yield job, request


def check_request(work, job, original, request):
    assert request == dict(original, sourceRoot=request["sourceRoot"], nodeExecutable=request["nodeExecutable"])
    assert str(request["sourceRoot"]).endswith("/" + original["sourceRoot"]), job["label"]
    for pin in original["configuration"]["inputExportRequest"]["sources"]:
        path = work / original["sourceRoot"] / pin["module"]
        assert sha(path.read_bytes()) == pin["sha256"], path


def adapter_pins(z, wave):
    panel = WAVES[wave][0]
    pins = read(z, panel + "/frozen.json")["originalRuntimeHashes"]
    return {"dist/src/" + Path(k).name: v for k, v in pins.items() if k.startswith("adapter/")}
