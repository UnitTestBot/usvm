"""Regenerate both fixed-count PBT controls and verify their input digests and native outcomes."""
import argparse
from pathlib import Path

from evidence import regenerate, tools
from frozen import archive


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("engine", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--deps", type=Path, required=True)
    parser.add_argument("--node", default="node")
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=False)
    with archive(args.archive) as z, tools(z, args.output, args.deps, args.node) as (inputs, _):
        regenerate(z, inputs, args.engine, args.output)
