#!/usr/bin/env python3
"""
Phase 3a Microarchitecture Experiment: Branch Predictor Sweep
Compares AlwaysNotTaken vs BTB+2-bit BHT vs GShare+RAS on the benchmark suite.
"""

import os
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent


def run_cmd(cmd: list[str], capture: bool = False) -> subprocess.CompletedProcess:
    env = os.environ.copy()
    env.setdefault("CCACHE_DISABLE", "1")
    return subprocess.run(cmd, cwd=ROOT, env=env, capture_output=capture, text=True, check=True)


def parse_pmu(output: str) -> dict[str, str]:
    fields = {}
    for key, pat in [
        ("cycles", r"Cycles\s*:\s*(\d+)"),
        ("inst", r"Instructions\s*:\s*(\d+)"),
        ("ipc", r"IPC \(x1000\)\s*:\s*(\d+)"),
        ("branches", r"Branches/Jumps\s*:\s*(\d+)"),
        ("mispred", r"Mispredictions\s*:\s*(\d+)"),
        ("acc", r"acc=([0-9.]+%)"),
    ]:
        m = re.search(pat, output)
        fields[key] = m.group(1) if m else "?"
    return fields


def main():
    configs = [
        ("AlwaysNotTaken", "--bp none --cache none"),
        ("BTB + 2-bit BHT", "--bp bht2 --cache none"),
        ("BTB + GShare + RAS", "--bp gshare --cache none"),
    ]

    rows = []
    for label, chisel_args in configs:
        print(f"\n>>> Building & running: {label} ({chisel_args})")
        run_cmd(["make", "sim", f"CHISEL_ARGS={chisel_args}"])
        # Verify full ISA + pipeline + RV32M Spike DiffTest first!
        run_cmd([sys.executable, "scripts/run_tests.py", "--suite", "rv32i", "--march", "rv32im_zicsr"])
        run_cmd([sys.executable, "scripts/run_tests.py", "--suite", "pipeline", "--march", "rv32im_zicsr"])
        run_cmd([sys.executable, "scripts/run_tests.py", "--suite", "rv32m", "--march", "rv32im_zicsr"])
        res = run_cmd([sys.executable, "scripts/run_tests.py", "--suite", "bench", "--march", "rv32im_zicsr"], capture=True)
        print(res.stdout)
        pmu = parse_pmu(res.stdout)
        rows.append((label, pmu))

    print("\n================ Phase 3a Branch Predictor Comparison ================")
    print(f"{'Predictor':22s} | {'Cycles':>8s} | {'IPC':>6s} | {'Mispred':>8s} | {'Accuracy':>8s}")
    print("-" * 66)
    base_cyc = int(rows[0][1]["cycles"])
    for label, pmu in rows:
        cyc = int(pmu["cycles"])
        ipc = int(pmu["ipc"]) / 1000.0
        speedup = base_cyc / cyc
        print(f"{label:22s} | {cyc:8d} | {ipc:6.3f} | {pmu['mispred']:>8s} | {pmu['acc']:>8s}  ({speedup:.2f}x)")
    print("======================================================================")


if __name__ == "__main__":
    main()
