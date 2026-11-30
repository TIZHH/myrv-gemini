#!/usr/bin/env python3
"""
Automated test & Spike DiffTest runner for MyRV-Gemini.
Compiles assembly (.S) and C (.c) tests, executes them on VMyRvSocTop,
and verifies retired instructions bit-for-bit against Spike.
"""

import argparse
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SW_COMMON = ROOT / "sw" / "common"
SW_BUILD = ROOT / "sw" / "build"
SIM_BIN = ROOT / "build" / "VMyRvSocTop"
DIFFTEST = ROOT / "scripts" / "difftest.py"

GCC = "riscv64-unknown-elf-gcc"
OBJCOPY = "riscv64-unknown-elf-objcopy"
OBJDUMP = "riscv64-unknown-elf-objdump"
NM = "riscv64-unknown-elf-nm"


def find_symbol(elf: Path, sym: str) -> int:
    out = subprocess.check_output([NM, str(elf)], text=True)
    for line in out.splitlines():
        parts = line.split()
        if len(parts) >= 3 and parts[2] == sym:
            return int(parts[0], 16)
    return 0


def compile_asm(src: Path, out_dir: Path, march: str) -> tuple[Path, Path]:
    out_dir.mkdir(parents=True, exist_ok=True)
    elf = out_dir / f"{src.stem}.elf"
    bin_path = out_dir / f"{src.stem}.bin"
    cmd = [
        GCC,
        f"-march={march}",
        "-mabi=ilp32",
        "-nostdlib",
        "-Wl,--no-warn-rwx-segments",
        f"-I{src.parent}",
        "-T", str(SW_COMMON / "link.ld"),
        str(src),
        "-o", str(elf),
    ]
    subprocess.run(cmd, check=True)
    subprocess.run([OBJCOPY, "-O", "binary", str(elf), str(bin_path)], check=True)
    return elf, bin_path


def compile_c_app(app_dir: Path, out_dir: Path, march: str) -> tuple[Path, Path]:
    out_dir.mkdir(parents=True, exist_ok=True)
    name = app_dir.name
    elf = out_dir / f"{name}.elf"
    bin_path = out_dir / f"{name}.bin"
    c_files = sorted(app_dir.glob("*.c"))
    cmd = [
        GCC,
        f"-march={march}",
        "-mabi=ilp32",
        "-O2",
        "-ffreestanding",
        "-nostdlib",
        "-Wl,--no-warn-rwx-segments",
        f"-I{SW_COMMON}",
        "-T", str(SW_COMMON / "link.ld"),
        str(SW_COMMON / "crt0.S"),
        str(SW_COMMON / "runtime.c"),
        *[str(c) for c in c_files],
        "-lgcc",
        "-o", str(elf),
    ]
    subprocess.run(cmd, check=True)
    subprocess.run([OBJCOPY, "-O", "binary", str(elf), str(bin_path)], check=True)
    return elf, bin_path


def run_one(
    name: str,
    elf: Path,
    bin_path: Path,
    out_dir: Path,
    mem_latency: int,
    do_difftest: bool,
    trace: bool,
    max_cycles: int,
    show_uart: bool,
) -> tuple[bool, str]:
    tohost = find_symbol(elf, "tohost")
    commit_log = out_dir / f"{name}.commit.log"
    cmd = [
        str(SIM_BIN),
        "--bin", str(bin_path),
        "--tohost-addr", f"0x{tohost:x}",
        "--commit-log", str(commit_log),
        "--mem-latency", str(mem_latency),
        "--max-cycles", str(max_cycles),
    ]
    if trace:
        cmd += ["--trace", str(out_dir / f"{name}.fst")]
    if not show_uart:
        cmd += ["--quiet-uart"]

    sim_res = subprocess.run(cmd, capture_output=True, text=True)
    if show_uart and sim_res.stdout:
        print(sim_res.stdout, end="")

    m = re.search(r"cycles=(\d+)\s+retired=(\d+)\s+IPC=([0-9.]+)", sim_res.stderr)
    stats = f"cycles={m.group(1)} retired={m.group(2)} IPC={m.group(3)}" if m else sim_res.stderr.strip()

    if sim_res.returncode != 0:
        return False, f"SIM FAIL: {sim_res.stderr.strip()}"

    if do_difftest:
        diff_res = subprocess.run(
            [sys.executable, str(DIFFTEST), "--elf", str(elf), "--dut-log", str(commit_log)],
            capture_output=True,
            text=True,
        )
        if diff_res.returncode != 0:
            return False, f"DIFFTEST FAIL:\n{diff_res.stderr.strip()}"
        stats += " | Spike DiffTest OK"

    return True, stats


def main():
    ap = argparse.ArgumentParser(description="Run MyRV regression tests")
    ap.add_argument("--suite", choices=["rv32i", "pipeline", "rv32m", "rv32a", "priv", "apps", "bench", "all"], default="all")
    ap.add_argument("--march", default="rv32ima_zicsr")
    ap.add_argument("--mem-latency", type=int, default=0)
    ap.add_argument("--no-difftest", action="store_true")
    ap.add_argument("--trace", action="store_true")
    ap.add_argument("--max-cycles", type=int, default=2000000)
    ap.add_argument("--show-uart", action="store_true")
    args = ap.parse_args()

    if not SIM_BIN.exists():
        print(f"ERROR: simulator binary not found at {SIM_BIN}. Run 'make sim' first.", file=sys.stderr)
        sys.exit(1)

    tests_root = ROOT / "sw" / "tests"
    apps_root = ROOT / "sw" / "apps"

    jobs = []  # (name, kind, path, do_difftest, show_uart)

    def add_asm_dir(subdir: str):
        d = tests_root / subdir
        if d.exists():
            for s in sorted(d.glob("*.S")):
                jobs.append((f"{subdir}/{s.stem}", "asm", s, not args.no_difftest, False))

    if args.suite in ("rv32i", "all"):
        add_asm_dir("rv32i")
    if args.suite in ("pipeline", "all"):
        add_asm_dir("pipeline")
    if args.suite in ("rv32m", "all"):
        add_asm_dir("rv32m")
    if args.suite in ("rv32a", "all"):
        add_asm_dir("rv32a")
    if args.suite in ("priv", "all"):
        add_asm_dir("priv")
        d = apps_root / "timer_irq"
        if d.exists():
            jobs.append(("apps/timer_irq", "c", d, False, True))
    if args.suite in ("apps", "all"):
        for name in ["hello_c"]:
            d = apps_root / name
            if d.exists():
                jobs.append((f"apps/{name}", "c", d, not args.no_difftest, args.show_uart))
    if args.suite in ("bench", "all"):
        for name in ["bench", "cache_bench", "ilp_bench"]:
            d = apps_root / name
            if d.exists():
                # Benchmarks read hardware mcycle/mhpmcounter CSRs, so verify via self-check + UART
                jobs.append((f"apps/{name}", "c", d, False, True))

    if not jobs:
        print(f"No tests found for suite '{args.suite}'.", file=sys.stderr)
        sys.exit(1)

    passed = 0
    failed = 0
    for name, kind, path, do_diff, show_uart in jobs:
        out_dir = SW_BUILD / name
        try:
            if kind == "asm":
                elf, bin_path = compile_asm(path, out_dir, args.march)
            else:
                elf, bin_path = compile_c_app(path, out_dir, args.march)
            ok, msg = run_one(
                path.stem if kind == "asm" else path.name,
                elf, bin_path, out_dir,
                args.mem_latency, do_diff, args.trace, args.max_cycles, show_uart,
            )
        except subprocess.CalledProcessError as e:
            ok, msg = False, f"BUILD FAIL: {e}"

        tag = "PASS" if ok else "FAIL"
        print(f"[{tag}] {name:28s} | {msg}")
        if ok:
            passed += 1
        else:
            failed += 1

    print(f"\nSummary: {passed} passed, {failed} failed (mem_latency={args.mem_latency})")
    sys.exit(0 if failed == 0 else 1)


if __name__ == "__main__":
    main()
