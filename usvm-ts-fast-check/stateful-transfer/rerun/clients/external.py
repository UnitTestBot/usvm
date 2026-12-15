"""Frozen five-project #741 panel nested inside the #714 study package."""
import base64
import hashlib
import io
import json
import os
from pathlib import Path
import subprocess
import tarfile
import time
from zipfile import ZipFile

from study import ARMS, BASE, WAVES, adapter_pins, sha

ARCHIVE = "35316e97ae8e4ae2547e9fb8f215b69b22e77400de7e18b93e2c646971c8e841"
PLAN = "68b35da959cd3a217dc7a0ff3181fde272cc6e6febf628ef918d9730d021dcb4"


def archive(study):
    blob = study.read("usvm-pbt-external.zip")
    assert sha(blob) == ARCHIVE
    z = ZipFile(io.BytesIO(blob))
    assert sha(z.read("runs/plan.json")) == PLAN
    assert z.read("campaign_checks.py") == study.read(BASE + "campaign_checks.py")
    assert read(z, "runs/plan.json")["adapters"] == {w: adapter_pins(study, w) for w in WAVES}
    return z


def read(z, name):
    return json.loads(z.read(name))


def schedule(z):
    plan = read(z, "runs/plan.json")
    assert plan["seed"] == 1425147091 and plan["deadlineMs"] == 18000 and plan["outerWatchdogSec"] == 40
    terms = {case["term"]: case for case in read(z, "selection/selection.json")}
    arms = ["U", *(f"{wave}-{mode}" for wave in WAVES for mode in "PSG")]
    expected = {(term, arm) for term in terms for arm in arms}
    assert len(plan["schedule"]) == len(expected) == 35
    hashes = read(z, "request-hashes.json")
    requests = {}
    for entry in plan["schedule"]:
        term, variant, wave = entry["slug"], entry["arm"], entry["sampler"]
        expected.remove((term, variant))
        arm = variant[-1]
        assert wave == ("source" if arm == "U" else variant.split("-")[0])
        label = f"runs/{term}/{variant}"
        body = z.read(label + "/request.json")
        assert sha(body) == hashes[term + "/" + variant]
        request = json.loads(body)
        assert requests.setdefault((term, arm), request) == request
        assert ARMS[request["mode"]] == arm
        assert request["sourceRoot"] == f"subjects/{term}/source"
        assert request["property"] == read(z, f"subjects/{term}/property.json")
        config = request["configuration"]
        assert config["seed"] == plan["seed"] and config["timeoutMillis"] == plan["deadlineMs"]
        assert config["numRuns"] == (160 if arm in "SG" else 1000000)
        assert request.get("statementCoverageFeedback", False) == (arm == "G")
        if arm in "SG":
            assert request["pbtAllocationMillis"] == 6000
        if arm == "G":
            assert request["prioritizeNativeReplay"] and request["maxApproachReroutesPerGoal"] == 4
        if arm != "P":
            assert request["solverType"] == "YICES" and request["solverTimeoutMillis"] == 250
            assert request["useSoftConstraints"] and request["symbolicTimeoutMillis"] == 20000

        files = read(z, f"subjects/{term}/sources.json")
        assert files == {p["module"]: p["sha256"] for p in config["inputExportRequest"]["sources"]}
        case = terms[term]
        assert all(files[name] == case["files"][name]["sha256"] for name in case["sources"])
        yield dict(wave=wave, panel="external", term=term, seed=plan["seed"], arm=arm, variant=variant,
                   project=case["project"], mode=request["mode"], label=label), request


def dependencies(z, deps, work):
    """Unpack the locked CommonJS imports without invoking npm or package scripts."""
    pins = {}
    packages = read(z, "package-lock.json")["packages"]
    for name in ("debug", "ms", "shallowequal"):
        pin = packages["node_modules/" + name]
        digest = base64.b64decode(pin["integrity"].removeprefix("sha512-")).hex()
        path = deps / f"{name}-{pin['version']}.tgz"
        if not path.exists():
            cache = Path(os.environ.get("npm_config_cache", Path.home() / ".npm")) / "_cacache/content-v2/sha512"
            path = cache / digest[:2] / digest[2:4] / digest[4:]
        data = path.read_bytes()
        assert hashlib.sha512(data).hexdigest() == digest
        with tarfile.open(mode="r:gz", fileobj=io.BytesIO(data)) as tar:
            for item in tar:
                if not item.isfile():
                    continue
                relative = Path(item.name).relative_to("package")
                assert ".." not in relative.parts and not relative.is_absolute()
                dest = work / "node_modules" / name / relative
                dest.parent.mkdir(parents=True, exist_ok=True)
                content = tar.extractfile(item).read()
                dest.write_bytes(content)
                pins[str(dest.relative_to(work))] = sha(content)
    return pins


def load_flag(owner):
    """Count high CPU outside the active CLI process tree using the pilot's thresholds."""
    try:
        sample = subprocess.run(["ps", "-A", "-o", "pid=,ppid=,pcpu=,comm="], timeout=1, check=True,
                                text=True, capture_output=True)
    except (OSError, subprocess.SubprocessError):
        return None
    table = {}
    for line in sample.stdout.splitlines():
        parts = line.split(maxsplit=3)
        if len(parts) == 4:
            pid, parent, cpu, name = parts
            table[int(pid)] = int(parent), float(cpu.replace(",", ".")), Path(name).name
    owned = {owner}
    while True:
        children = {pid for pid, (parent, _, _) in table.items() if parent in owned}
        if children <= owned:
            break
        owned.update(children)

    busy = {"java", "node", "kotlinc", "gradle", "javac", "npm", "vite", "tsc", "clang"}
    others = [(cpu, name) for pid, (_, cpu, name) in table.items() if pid not in owned and cpu >= 8]
    return sum(cpu for cpu, _ in others) >= 300 or any(name in busy for _, name in others)


def observe(process, started, record):
    record.update(samples=0, flags=0, loadUnavailable=0)
    while process.poll() is None:
        flag = load_flag(process.pid)
        record["samples"] += 1
        record["flags"] += int(flag is True)
        record["loadUnavailable"] += int(flag is None)
        remaining = 40 - (time.monotonic() - started)
        if remaining <= 0:
            raise subprocess.TimeoutExpired(process.args, timeout=40)
        try:
            return process.wait(timeout=min(remaining, 1))
        except subprocess.TimeoutExpired:
            pass
    return process.returncode
