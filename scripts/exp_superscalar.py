#!/usr/bin/env python3
"""
Phase 6 Microarchitecture Experiment: 1-Wide Scalar vs 2-Wide Superscalar
Compares MyRvCore (--width 1) vs DualIssueCore (--width 2) on both general
workloads (apps/bench) and high-ILP workloads (apps/ilp_bench), verifying
full Spike DiffTest correctness on every ISA/hazard/priv test.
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


def parse_block(text: str) -> dict[str, str]:
    fields = {}
    for key, pat in [
        ("cycles", r"Cycles\s*:\s*(\d+)"),
        ("inst", r"Instructions\s*:\s*(\d+)"),
        ("ipc", r"IPC \(x1000\)\s*:\s*(\d+)"),
    ]:
        m = re.search(pat, text)
        fields[key] = m.group(1) if m else "?"
    return fields


def main():
    configs = [
        ("1-Wide Scalar (no cache)", "--width 1 --bp tournament --cache none", 0),
        ("2-Wide Superscalar (no cache)", "--width 2 --bp tournament --cache none", 0),
        ("1-Wide Scalar (1KB 2-Way)", "--width 1 --bp tournament --cache 2way", 10),
        ("2-Wide Superscalar (1KB 2-Way)", "--width 2 --bp tournament --cache 2way", 10),
    ]

    bench_rows = []
    ilp_rows = []

    for label, chisel_args, mem_lat in configs:
        print(f"\n>>> Building & verifying: {label} ({chisel_args}, mem_latency={mem_lat})")
        run_cmd(["make", "sim", f"CHISEL_ARGS={chisel_args}"])

        # Full Spike DiffTest regression on every build!
        for suite in ["rv32i", "pipeline", "rv32m", "priv", "apps"]:
            run_cmd([
                sys.executable, "scripts/run_tests.py",
                "--suite", suite, "--march", "rv32im_zicsr",
                "--mem-latency", str(mem_lat),
            ])

        res = run_cmd(
            [
                sys.executable, "scripts/run_tests.py",
                "--suite", "bench", "--march", "rv32im_zicsr",
                "--mem-latency", str(mem_lat),
            ],
            capture=True,
        )
        out = res.stdout
        print(out)

        b_part = out.split("[cache_bench]")[0]
        i_part = out.split("[ilp_bench]")[1] if "[ilp_bench]" in out else ""
        bench_rows.append((label, parse_block(b_part)))
        if i_part:
            ilp_rows.append((label, parse_block(i_part)))

    def show_table(title: str, rows):
        print(f"\n================ {title} ================")
        print(f"{'Core Configuration':32s} | {'Cycles':>8s} | {'Insts':>7s} | {'IPC':>6s}")
        print("-" * 64)
        for label, m in rows:
            cyc = int(m["cycles"])
            ipc = int(m["ipc"]) / 1000.0
            print(f"{label:32s} | {cyc:8d} | {m['inst']:>7s} | {ipc:6.3f}")
        print("=" * 64)

    show_table("General Benchmark (matmul + qsort + crc32)", bench_rows)
    if ilp_rows:
        show_table("High-ILP Benchmark (4-lane ALU chains)", ilp_rows)


if __name__ == "__main__":
    main()
