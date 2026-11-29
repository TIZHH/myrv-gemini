#!/usr/bin/env python3
"""
Phase 3a / Phase 4 Microarchitecture Experiment: Branch Predictor Sweep
Compares AlwaysNotTaken vs BTB+2-bit BHT vs Speculative GShare+RAS vs Tournament+RAS.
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
        ("mdu_stall", r"MDU Stalls\s*:\s*(\d+)"),
    ]:
        m = re.search(pat, output)
        fields[key] = m.group(1) if m else "?"
    return fields


def main():
    configs = [
        ("AlwaysNotTaken", "--bp none --cache none"),
        ("BTB + 2-bit BHT", "--bp bht2 --pht 512 --cache none"),
        ("Spec-GShare + RAS", "--bp gshare --pht 512 --cache none"),
        ("Tournament + RAS", "--bp tournament --pht 512 --cache none"),
    ]

    rows = []
    for label, chisel_args in configs:
        print(f"\n>>> Building & running: {label} ({chisel_args})")
        run_cmd(["make", "sim", f"CHISEL_ARGS={chisel_args}"])
        run_cmd([sys.executable, "scripts/run_tests.py", "--suite", "rv32i", "--march", "rv32im_zicsr"])
        run_cmd([sys.executable, "scripts/run_tests.py", "--suite", "pipeline", "--march", "rv32im_zicsr"])
        run_cmd([sys.executable, "scripts/run_tests.py", "--suite", "rv32m", "--march", "rv32im_zicsr"])
        res = run_cmd([sys.executable, "scripts/run_tests.py", "--suite", "bench", "--march", "rv32im_zicsr"], capture=True)
        print(res.stdout.split("[cache_bench]")[0])
        pmu = parse_pmu(res.stdout.split("[cache_bench]")[0])
        rows.append((label, pmu))

    print("\n================ Phase 4 Branch Predictor + Pipelined MUL Comparison ================")
    print(f"{'Predictor':22s} | {'Cycles':>8s} | {'IPC':>6s} | {'Mispred':>8s} | {'Accuracy':>8s} | {'MDUStl':>6s}")
    print("-" * 78)
    base_cyc = int(rows[0][1]["cycles"])
    for label, pmu in rows:
        cyc = int(pmu["cycles"])
        ipc = int(pmu["ipc"]) / 1000.0
        speedup = base_cyc / cyc
        print(f"{label:22s} | {cyc:8d} | {ipc:6.3f} | {pmu['mispred']:>8s} | {pmu['acc']:>8s} | {pmu['mdu_stall']:>6s} ({speedup:.2f}x)")
    print("=====================================================================================")


if __name__ == "__main__":
    main()
