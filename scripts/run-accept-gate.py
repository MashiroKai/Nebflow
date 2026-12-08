#!/usr/bin/env python3
"""Unified Slice 1 acceptance gate: manifest pre-check + mandatory behavior tests on candidate M."""
import subprocess
import sys
from pathlib import Path


def run(cmd, cwd):
    print(f"[accept-gate] running: {' '.join(cmd)}")
    proc = subprocess.run(cmd, cwd=str(cwd))
    if proc.returncode != 0:
        print(f"[accept-gate] FAILED (exit={proc.returncode}): {' '.join(cmd)}", file=sys.stderr)
        sys.exit(proc.returncode)


def main():
    root = Path(__file__).resolve().parent.parent
    run([sys.executable, "scripts/check-delivery.py", "--manifest-only"], root)
    run(
        [
            "sbt",
            "testOnly nebflow.core.project.SpecRegressionGateSpec nebflow.core.project.DeliveryMergeCoordinatorSpec",
        ],
        root,
    )
    print("[accept-gate] PASSED (manifest pre-check + mandatory behavior tests)")


if __name__ == "__main__":
    main()
