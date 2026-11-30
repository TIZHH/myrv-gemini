#!/usr/bin/env python3
"""
Phase 8a Microarchitecture Experiment: Store Buffer (with Store-to-Load Forwarding)
Compares --sb off vs --sb on on official EEMBC CoreMark & apps/bench under
10-cycle RAM with 1KB 2-Way Cache, after verifying full Spike DiffTest!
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


def parse_cm(text: str) -> dict[str, str]:
    fields = {}
    for key, pat in [
        ("cm", r"CoreMark/MHz\s*:\s*([0-9.]+)"),
        ("cycles", r"Cycles\s*:\s*(\d+)"),
        ("ipc", r"IPC \(x1000\)\s*:\s*(\d+)"),
        ("mem_stalls", r"Mem/Cache Stalls\s*:\s*(\d+)"),
    ]:
        m = re.search(pat, text)
        fields[key] = m.group(1) if m else "?"
    return fields


def main():
    configs = [
        ("2-Wide + 2-Way Cache (SB OFF)", "--width 2 --bp tournament --cache 2way --sb off"),
        ("2-Wide + 2-Way Cache (SB ON) ", "--width 2 --bp tournament --cache 2way --sb on"),
    ]

    cm_rows = []
    bench_rows = []

    for label, chisel_args in configs:
        print(f"\n>>> Building & verifying: {label} ({chisel_args})")
        run_cmd(["make", "sim", f"CHISEL_ARGS={chisel_args}"])

        for suite in ["rv32i", "pipeline", "rv32m", "priv", "apps"]:
            run_cmd([
                sys.executable, "scripts/run_tests.py",
                "--suite", suite, "--march", "rv32im_zicsr", "--mem-latency", "10",
            ])

        res_b = run_cmd(
            [sys.executable, "scripts/run_tests.py", "--suite", "bench", "--march", "rv32im_zicsr", "--mem-latency", "10"],
            capture=True,
        )
        bench_rows.append((label, parse_cm(res_b.stdout.split("[cache_bench]")[0])))

        res_cm = run_cmd(
            ["make", "coremark", f"CHISEL_ARGS={chisel_args}", "MEM_LATENCY=10"],
            capture=True,
        )
        print(res_cm.stdout)
        cm_rows.append((label, parse_cm(res_cm.stdout)))

    print("\n================ Phase 8a Store Buffer Comparison (mem_latency=10) ================")
    print("[Official EEMBC CoreMark]")
    print(f"{'Configuration':32s} | {'CoreMark/MHz':>12s} | {'Cycles':>9s} | {'IPC':>6s} | {'MemStalls':>9s}")
    print("-" * 80)
    base = int(cm_rows[0][1]["cycles"])
    for label, m in cm_rows:
        cyc = int(m["cycles"])
        ipc = int(m["ipc"]) / 1000.0
        sp = base / cyc
        print(f"{label:32s} | {m['cm']:>12s} | {cyc:9d} | {ipc:6.3f} | {m['mem_stalls']:>9s} ({sp:.2f}x)")

    print("\n[General Benchmark: matmul + qsort + crc32]")
    print(f"{'Configuration':32s} | {'Cycles':>9s} | {'IPC':>6s} | {'MemStalls':>9s}")
    print("-" * 66)
    base_b = int(bench_rows[0][1]["cycles"])
    for label, m in bench_rows:
        cyc = int(m["cycles"])
        ipc = int(m["ipc"]) / 1000.0
        sp = base_b / cyc
        print(f"{label:32s} | {cyc:9d} | {ipc:6.3f} | {m['mem_stalls']:>9s} ({sp:.2f}x)")
    print("==================================================================================")


if __name__ == "__main__":
    main()
