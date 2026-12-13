#!/usr/bin/env python3
"""Replay paired frozen judgments through an offline recallContext index and fetch."""

import argparse
import json
import os
import subprocess
import sys
import tempfile
from pathlib import Path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("gold", "ranked", "source"):
        parser.add_argument(f"--{name}", type=Path, required=True)
    args = parser.parse_args()
    repo = Path(__file__).resolve().parents[2]

    with tempfile.TemporaryDirectory() as directory:
        output = Path(directory) / "aggregate.json"
        # A missing dependency must fail locally, without a package or provider request.
        env = {
            key: os.environ[key]
            for key in ("HOME", "PATH", "JAVA_HOME", "TMPDIR", "LANG")
            if key in os.environ
        }
        for key, value in vars(args).items():
            env["SBA_EVAL_" + key.upper()] = str(value.resolve())
        env["SBA_EVAL_OUTPUT"] = str(output)
        result = subprocess.run(
            ["mvn", "-o", "-q", "-Dtest=RecallQualityReplayTest#replayPrivate", "test"],
            cwd=repo,
            env=env,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            check=False,
        )
        if result.returncode or not output.is_file():
            print("Offline replay failed. Check the local test result.", file=sys.stderr)
            return 1
        aggregate = json.loads(output.read_text())

        # Refuse accidental textual disclosure if future metrics add a content field.
        def numeric_tree(value):
            if isinstance(value, dict):
                return all(numeric_tree(item) for item in value.values())
            return type(value) is int

        if not numeric_tree(aggregate):
            raise ValueError("Expected numeric aggregate metrics")
        print(json.dumps(aggregate, indent=2, sort_keys=True))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
