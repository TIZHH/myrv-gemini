#!/usr/bin/env python3
"""
Phase 9 Full Track A Microarchitecture Sweep:
  Part 1 (Ideal Memory, latency=0):
    1-Wide Scalar vs 2-Wide In-Order vs 2-Wide Out-of-Order (Tomasulo + ROB)
    on Official EEMBC CoreMark, apps/bench (matmul+qsort+crc32), and apps/ilp_bench.
  Part 2 (Realistic 10-Cycle RAM, latency=10):
    Progressive memory-hierarchy & OoO stack from 2-Wide In-Order (1KB, SB off)
    through Store Buffer, OoO Core, Next-Line I-Cache Prefetcher, and 4KB 2-Way Cache.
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


def parse_metrics(text: str) -> dict[str, str]:
    fields = {}
    for key, pat in [
        ("cm", r"CoreMark/MHz\s*:\s*([0-9.]+)"),
        ("cycles", r"Cycles\s*:\s*(\d+)"),
        ("ipc", r"IPC \(x1000\)\s*:\s*(\d+)"),
        ("bp_acc", r"Mispredictions\s*:\s*\d+\s*\(acc=([0-9.]+%)\)"),
        ("mem_stalls", r"Mem/Cache Stalls\s*:\s*(\d+)"),
        ("ic_miss", r"ICache Misses\s*:\s*(\d+)"),
        ("dc_miss", r"DCache Misses\s*:\s*(\d+)"),
    ]:
        m = re.search(pat, text)
        fields[key] = m.group(1) if m else "-"
    return fields


def eval_config(label: str, chisel_args: str, mem_latency: int, run_ilp: bool = False) -> dict:
    print(f"\n>>> Building & evaluating: {label} (lat={mem_latency}) [{chisel_args}]")
    run_cmd(["make", "sim", f"CHISEL_ARGS={chisel_args}"])

    # Run official CoreMark (validates all 4 official CRCs)
    res_cm = run_cmd(
        ["make", "coremark", f"CHISEL_ARGS={chisel_args}", f"MEM_LATENCY={mem_latency}"],
        capture=True,
    )
    if "Correct operation validated." not in res_cm.stdout:
        print(res_cm.stdout)
        raise RuntimeError(f"CoreMark CRC validation failed for {label}")
    cm = parse_metrics(res_cm.stdout)

    # Run apps/bench + apps/ilp_bench
    res_b = run_cmd(
        [
            sys.executable, "scripts/run_tests.py",
            "--suite", "bench", "--march", "rv32im_zicsr",
            "--mem-latency", str(mem_latency), "--show-uart",
        ],
        capture=True,
    )
    bench_part = res_b.stdout.split("[cache_bench]")[0]
    ilp_part = res_b.stdout.split("[ilp_bench]")[1] if "[ilp_bench]" in res_b.stdout else ""
    bench = parse_metrics(bench_part)
    ilp = parse_metrics(ilp_part) if run_ilp else {}

    return {"label": label, "cm": cm, "bench": bench, "ilp": ilp}


def main():
    ideal_configs = [
        ("1-Wide Scalar (Tournament)", "--width 1 --bp tournament --cache none --sb off"),
        ("2-Wide In-Order Superscalar", "--width 2 --bp tournament --cache none --sb off"),
        ("2-Wide Out-of-Order (OoO)", "--ooo --bp tournament --cache none --sb off"),
    ]

    cached_configs = [
        ("2-Wide In-Order (1KB, SB off)", "--width 2 --bp tournament --cache 2way --sb off --prefetch off"),
        ("2-Wide In-Order (1KB, SB on)", "--width 2 --bp tournament --cache 2way --sb on --prefetch off"),
        ("2-Wide OoO (1KB, SB on)", "--ooo --bp tournament --cache 2way --sb on --prefetch off"),
        ("2-Wide OoO (1KB, SB+Prefetch)", "--ooo --bp tournament --cache 2way --sb on --prefetch on"),
        ("2-Wide OoO (4KB, SB+Prefetch)", "--ooo --bp tournament --cache 4k --sb on --prefetch on"),
    ]

    ideal_results = [eval_config(lbl, args, 0, run_ilp=True) for lbl, args in ideal_configs]
    cached_results = [eval_config(lbl, args, 10, run_ilp=False) for lbl, args in cached_configs]

    print("\n" + "=" * 96)
    print("TRACK A SUMMARY — PART 1: CORE ARCHITECTURE COMPARISON (Ideal Memory, mem_latency=0)")
    print("=" * 96)
    print(f"{'Core Architecture':30s} | {'CoreMark/MHz':>12s} | {'CM IPC':>6s} | {'BPU Acc':>7s} | {'bench IPC':>9s} | {'ilp IPC':>7s}")
    print("-" * 96)
    base_cm = float(ideal_results[0]["cm"]["cm"])
    for r in ideal_results:
        cm_val = float(r["cm"]["cm"])
        cm_ipc = int(r["cm"]["ipc"]) / 1000.0
        b_ipc = int(r["bench"]["ipc"]) / 1000.0
        i_ipc = int(r["ilp"]["ipc"]) / 1000.0
        sp = cm_val / base_cm
        print(
            f"{r['label']:30s} | {cm_val:7.3f} ({sp:.2f}x) | {cm_ipc:6.3f} | {r['cm']['bp_acc']:>7s} | {b_ipc:9.3f} | {i_ipc:7.3f}"
        )

    print("\n" + "=" * 102)
    print("TRACK A SUMMARY — PART 2: MEMORY HIERARCHY + OoO STACK (Realistic RAM, mem_latency=10)")
    print("=" * 102)
    print(
        f"{'Configuration':30s} | {'CoreMark/MHz':>14s} | {'CM Cycles':>9s} | {'CM IPC':>6s} | {'I$ Miss':>7s} | {'D$ Miss':>7s} | {'bench IPC':>9s}"
    )
    print("-" * 102)
    base_c = float(cached_results[0]["cm"]["cm"])
    for r in cached_results:
        cm_val = float(r["cm"]["cm"])
        cyc = int(r["cm"]["cycles"])
        cm_ipc = int(r["cm"]["ipc"]) / 1000.0
        b_ipc = int(r["bench"]["ipc"]) / 1000.0
        sp = cm_val / base_c
        print(
            f"{r['label']:30s} | {cm_val:7.3f} ({sp:.2f}x) | {cyc:9d} | {cm_ipc:6.3f} | {r['cm']['ic_miss']:>7s} | {r['cm']['dc_miss']:>7s} | {b_ipc:9.3f}"
        )
    print("=" * 102)


if __name__ == "__main__":
    main()
