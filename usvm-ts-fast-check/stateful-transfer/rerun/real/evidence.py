"""Re-use the pinned #785 native checker, input admission and independent path model."""
from contextlib import contextmanager
from pathlib import Path
from tempfile import TemporaryDirectory
import json
import os
import shutil
import subprocess
import sys

from frozen import read, save, sha, unpack


@contextmanager
def tools(z, scratch, deps=None, node="node"):
    # The calling code opened z only after checking the full archive SHA-256.
    files = {"clients.py", "inputs.py", "oracles.py", "paths.py", "campaign_checks.py",
             "guarded.cjs", "draws.mjs"}
    files.update(name for name in z.namelist() if name.startswith(("coords/", "panel/", "control/")))
    with TemporaryDirectory(dir=scratch) as directory:
        root = Path(directory)
        for name in files:
            target = root / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(z.read(name))
        old_path = os.environ["PATH"]
        if deps:
            executable = shutil.which(node)
            if not executable:
                raise ValueError("Provide a Node 22 executable")
            os.environ["PATH"] = str(Path(executable).absolute().parent) + os.pathsep + old_path
            assert subprocess.check_output(["node", "--version"]).strip() == b"v22.23.1"
            unpack(z, deps, root, "typescript")
            unpack(z, deps, root, "shallowequal")

        sys.path.insert(0, str(root))
        try:
            import inputs
            import paths
            assert inputs.root == paths.root == root
            yield inputs, paths
        finally:
            sys.path.pop(0)
            for name in ("clients", "inputs", "oracles", "paths", "campaign_checks"):
                sys.modules.pop(name, None)
            os.environ["PATH"] = old_path


def check_controls(control, observed):
    assert observed["digests"] == control["digests"]
    for name in ("conditions", "target", "groups"):
        assert observed["receipt"][name] == control["receipt"][name], name


def regenerate(z, inputs, engine, dest):
    """Use the historical arithmetic adapter. No archived draws are supplied to the sampler."""
    adapter = engine.resolve() / "arithmetic"
    for name, digest in read(z, "plan.json")["adapter"].items():
        assert sha((adapter / name).read_bytes()) == digest, name

    for panel, seeds in inputs.sets.items():
        for term in inputs.sample_terms(panel):
            _, _, spec = inputs.client(panel, term)
            spec["mutate"] = False
            groups = [inputs.group("controls", [spec["witness"], spec["negative"]])]
            generated = inputs.draws_for(term, panel, adapter)
            digests = []
            for i, (row, seed) in enumerate(zip(generated, seeds)):
                assert row["seed"] == seed
                samples = row["samples"]
                groups.append(inputs.group(f"{i}-prefix", samples[:160]))
                groups.append(inputs.group(f"{i}-full", samples))
                digests.append(dict(seed=seed, prefix=inputs.digest(samples[:160]),
                                    full=inputs.digest(samples), literals=row["literals"]))

            receipt = inputs.native(spec, groups, inputs.root)
            inputs.confirm(term, groups, receipt)
            result = dict(digests=digests, receipt=receipt)
            save(dest / panel / f"{term}.json", result)
            check_controls(read(z, f"control/{panel}/{term}.json"), result)
            print(f"Verified fresh 160/10000: {panel}/{term}", flush=True)


def controls(z, fresh):
    data = {}
    for panel, term in sorted({(j["panel"], j["term"]) for j in read(z, "combined/jobs.json")["jobs"]}):
        item = read(z, f"control/{panel}/{term}.json")
        if fresh:
            current = json.loads((fresh / panel / f"{term}.json").read_bytes())
            check_controls(item, current)
            item = current
        receipts = {g["name"]: g for g in item["receipt"]["groups"]}
        for i, digest in enumerate(item["digests"]):
            case = dict(digest=digest["prefix"], conditions=item["receipt"]["conditions"])
            for key, count, suffix in [("PBT160", 160, "prefix"), ("PBT10000", 10000, "full")]:
                group = receipts[f"{i}-{suffix}"]
                assert group["n"] == count and not group["rejected"] and not group["failures"]
                case[key] = dict(branches=group["branches"], target=bool(group["hits"]))
            data[panel, term, digest["seed"]] = case
    assert len(data) == 45
    return data
