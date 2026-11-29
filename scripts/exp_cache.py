#!/usr/bin/env python3
"""
Phase 3b Microarchitecture Experiment: Cache Hierarchy & Associativity Sweep
Compares No-Cache vs 1 KB Direct-Mapped vs 1 KB 2-Way Set-Associative (LRU)
under realistic backing memory latency (--mem-latency 10).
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


def parse_metrics(output: str) -> dict[str, str]:
    fields = {}
    for key, pat in [
        ("cycles", r"Cycles\s*:\s*(\d+)"),
        ("inst", r"Instructions\s*:\s*(\d+)"),
        ("ipc", r"IPC \(x1000\)\s*:\s*(\d+)"),
        ("mem_stalls", r"Mem/Cache Stalls\s*:\s*(\d+)"),
        ("ic_miss", r"ICache Misses\s*:\s*(\d+)"),
        ("dc_miss", r"DCache Misses\s*:\s*(\d+)"),
    ]:
        m = re.search(pat, output)
        fields[key] = m.group(1) if m else "?"
    return fields


def main():
    mem_lat = 10
    configs = [
        ("No Cache", "--bp bht2 --cache none"),
        ("1KB Direct-Mapped", "--bp bht2 --cache dm"),
        ("1KB 2-Way LRU", "--bp bht2 --cache 2way"),
    ]

    bench_rows = []
    conflict_rows = []

    for label, chisel_args in configs:
        print(f"\n>>> Building & running: {label} ({chisel_args}, mem_latency={mem_lat})")
        run_cmd(["make", "sim", f"CHISEL_ARGS={chisel_args}"])

        # Verify full ISA + pipeline + RV32M Spike DiffTest with realistic memory latency!
        run_cmd([sys.executable, "scripts/run_tests.py", "--suite", "rv32i", "--march", "rv32im_zicsr", "--mem-latency", str(mem_lat)])
        run_cmd([sys.executable, "scripts/run_tests.py", "--suite", "pipeline", "--march", "rv32im_zicsr", "--mem-latency", str(mem_lat)])
        run_cmd([sys.executable, "scripts/run_tests.py", "--suite", "rv32m", "--march", "rv32im_zicsr", "--mem-latency", str(mem_lat)])

        res = run_cmd(
            [sys.executable, "scripts/run_tests.py", "--suite", "bench", "--march", "rv32im_zicsr", "--mem-latency", str(mem_lat)],
            capture=True,
        )
        print(res.stdout)

        # Split output between apps/bench and apps/cache_bench
        parts = res.stdout.split("[cache_bench]")
        bench_rows.append((label, parse_metrics(parts[0])))
        if len(parts) > 1:
            conflict_rows.append((label, parse_metrics("[cache_bench]" + parts[1])))

    def print_table(title: str, rows):
        print(f"\n================ {title} (mem_latency={mem_lat}) ================")
        print(f"{'Cache Config':20s} | {'Cycles':>9s} | {'IPC':>6s} | {'IC Miss':>7s} | {'DC Miss':>7s} | {'Speedup':>7s}")
        print("-" * 74)
        base = int(rows[0][1]["cycles"])
        for label, m in rows:
            cyc = int(m["cycles"])
            ipc = int(m["ipc"]) / 1000.0
            sp = base / cyc
            print(f"{label:20s} | {cyc:9d} | {ipc:6.3f} | {m['ic_miss']:>7s} | {m['dc_miss']:>7s} | {sp:6.2f}x")
        print("=" * 74)

    print_table("General Benchmark (matmul + qsort + crc32)", bench_rows)
    if conflict_rows:
        print_table("1KB Stride Conflict-Miss Benchmark", conflict_rows)


if __name__ == "__main__":
    main()
