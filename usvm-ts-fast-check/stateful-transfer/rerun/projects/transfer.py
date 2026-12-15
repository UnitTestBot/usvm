"""Prepare six complete, unmodified TypeScript modules for statement coverage."""
import hashlib
import json


MANIFEST = "6efba03f0d5ac4a3722c5c265448455112958b165327f059c5108cda91f1046a"
VERIFICATION = "99260a9ef2f593b0f80466c4794d2e9c15bd8cfa4572a9a2790aba79d48573f8"

# The caller only invokes the export. The two control inputs never enter its generator.
CASES = {
    "msb": dict(export="getMSB", bounds={"value": (-32768, 32767)},
                line=59, statement="return 0;", witness=[0], negative=[7]),
    "mediabunny-ulaw": dict(export="fromUlaw", bounds={"u8": (0, 255)},
                            line=52, statement="sign = -1;", witness=[0], negative=[128]),
    "mathgl-row": dict(export="getIndexedRelativeAccessRow", bounds={"length": (0, 32767), "rowIndex": (-32768, 32767)},
                       line=29, statement="return normalizedIndex;", witness=[3, -1], negative=[3, 3]),
    "motion-clamp": dict(export="clamp", bounds={"min": (-32768, 0), "max": (0, 32767), "v": (-32768, 32767)},
                         line=4, statement="return v", witness=[-2, 2, 1], negative=[-2, 2, 3]),
    "pixi-colors": dict(export="multiplyHexColors", bounds={"color1": (0, 0xFFFFFF), "color2": (0, 0xFFFFFF)},
                        line=8, statement="return color2;", witness=[0xFFFFFF, 1], negative=[2, 1]),
    "zrender-angle": dict(export="normalizeRadian", bounds={"angle": (-32768, 32767)},
                          line=7, statement="angle += PI2;", witness=[-1], negative=[1]),
}


def sha(data):
    return hashlib.sha256(data).hexdigest()


def pinned(path, expected):
    raw = path.read_bytes()
    if sha(raw) != expected:
        raise ValueError(f"Changed transfer record: {path}")
    return json.loads(raw)


def caller(export, names):
    params = ", ".join(f"{name}: number" for name in names)
    arguments = ", ".join(names)
    return f'''import {{ {export} }} from "./subject";

export function property({params}): boolean {{
    {export}({arguments});
    return true;
}}

export function checkResult(result: boolean): boolean {{
    return result;
}}
'''.encode()


def target_for(source, line, statement):
    lines = source.decode("utf-8").splitlines(keepends=True)
    row = lines[line - 1]
    if row.count(statement) != 1:
        raise ValueError(f"Expected one target on line {line}")

    # TypeScript measures statement offsets in UTF-16 code units.
    prefix = "".join(lines[:line - 1]) + row[:row.index(statement)]
    start = len(prefix.encode("utf-16-le")) // 2
    end = start + len(statement.encode("utf-16-le")) // 2
    return dict(module="subject.ts", line=line, text=statement, start=start, end=end)


def case_for(directory, item, receipt, term, selection):
    source = (directory / "sources" / item["id"] / "subject.ts").read_bytes()
    license_text = (directory / "licenses" / str(item["origin"])).read_bytes()
    if sha(source) != item["sha256"] or sha(source) != receipt["source"] or sha(license_text) != receipt["license"]:
        raise ValueError(f"Changed source or license: {term}")

    bounds = selection["bounds"]
    for values in (selection["witness"], selection["negative"]):
        admissible = all(type(v) is int and lo <= v <= hi for v, (lo, hi) in zip(values, bounds.values()))
        if len(values) != item["arity"] or len(bounds) != item["arity"] or not admissible:
            raise ValueError(f"Invalid control inputs: {term}")

    inputs = [dict(name=name, domain=dict(kind="integer", min=lo, max=hi)) for name, (lo, hi) in bounds.items()]
    predicate = dict(module="property.ts", exportName="property")
    prop = dict(id=f"transfer.{term}", inputs=inputs, predicate=predicate)
    wrapper = caller(item["exportName"], bounds)
    pins = {"subject.ts": sha(source), "property.ts": sha(wrapper)}
    target = target_for(source, line=selection["line"], statement=selection["statement"])
    note = f"Coverage only. The caller invokes {item['exportName']} in {item['upstreamPath']} and returns true."
    case = dict(term=term, project=item["project"], revision=item["version"], property=prop, pins=pins,
                target=target, witness=selection["witness"], negative=selection["negative"], note=note, kind="transfer",
                origin=dict(id=item["id"], url=item["url"], file=item["upstreamPath"], sourceMap=item["map"],
                            license=item["license"], licenseSha256=receipt["license"]))
    files = {"source/subject.ts": source, "source/property.ts": wrapper, "LICENSE": license_text,
             "case.json": (json.dumps(case, indent=2, ensure_ascii=False) + "\n").encode()}
    return case, files


def prepare(study_transfer_dir, dest):
    """Copy verified source and license bytes, ignoring the original machine's absolute source paths."""
    manifest = pinned(study_transfer_dir / "manifest.json", MANIFEST)
    verification = pinned(study_transfer_dir / "verification.json", VERIFICATION)
    by_export = {item["exportName"]: item for item in manifest}
    receipts = {item["id"]: item for item in verification}
    cases = []
    for term, selection in CASES.items():
        item = by_export[selection["export"]]
        cases.append(case_for(study_transfer_dir, item, receipts[item["id"]], term, selection))

    projects = {case["project"].lower() for case, _ in cases}
    if len(projects) != len(cases) or "thealgorithms/typescript" in projects:
        raise ValueError("Repeated or excluded transfer project")

    for case, files in cases:
        for name, contents in files.items():
            path = dest / case["term"] / name
            path.parent.mkdir(parents=True, exist_ok=True)
            if path.exists():
                if path.read_bytes() != contents:
                    raise ValueError(f"Conflicting transfer file: {path}")
                continue
            with path.open("xb") as stream:
                stream.write(contents)
    return [case for case, _ in cases]
