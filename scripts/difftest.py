#!/usr/bin/env python3
"""
Spike vs MyRV Verilator DiffTest Comparator.

Runs Spike with `--isa=rv32im_zicsr --log-commits` on a compiled ELF,
extracts every retired instruction starting from 0x80000000 up through the
first write to `tohost`, and compares (pc, inst, rd, wdata) instruction-by-instruction
against the Verilator simulator's commit trace.
"""

import argparse
import re
import subprocess
import sys
import tempfile
from pathlib import Path

# Example Spike commit line formats:
# core   0: 3 0x80000000 (0x00600513) x10 0x00000006
# core   0: 3 0x80000018 (0x0062a023) mem 0x80000040 0x00000001
# core   0: 3 0x80000020 (0x00028067)
SPIKE_RE = re.compile(
    r"^core\s+\d+:\s+\d+\s+(0x[0-9a-fA-F]+)\s+\((0x[0-9a-fA-F]+)\)(.*)$"
)
REG_RE = re.compile(r"\bx(\d+)\s+(0x[0-9a-fA-F]+)")
MEM_RE = re.compile(r"\bmem\s+(0x[0-9a-fA-F]+)")

# Example DUT commit line formats:
# 0x80000000 0x00600513 x10 0x00000006
# 0x80000018 0x0062a023
DUT_RE = re.compile(
    r"^(0x[0-9a-fA-F]+)\s+(0x[0-9a-fA-F]+)(?:\s+x(\d+)\s+(0x[0-9a-fA-F]+))?$"
)


def is_perf_csr_inst(inst: int) -> bool:
    """Return True if instruction reads a hardware performance/cycle CSR (0xB00..0xB9F, 0xC00..0xC9F)."""
    opcode = inst & 0x7F
    if opcode != 0x73:
        return False
    funct3 = (inst >> 12) & 0x7
    if funct3 == 0:
        return False
    csr = (inst >> 20) & 0xFFF
    return (0xB00 <= csr <= 0xB9F) or (0xC00 <= csr <= 0xC9F)


def find_tohost_addr(elf_path: str) -> int:
    out = subprocess.check_output(
        ["riscv64-unknown-elf-nm", elf_path], text=True
    )
    for line in out.splitlines():
        parts = line.split()
        if len(parts) >= 3 and parts[2] == "tohost":
            return int(parts[0], 16)
    return 0


def parse_spike_log(log_path: Path, tohost_addr: int, start_pc: int = 0x80000000):
    commits = []
    started = False
    with log_path.open() as f:
        for line in f:
            m = SPIKE_RE.match(line.strip())
            if not m:
                continue
            pc = int(m.group(1), 16)
            inst = int(m.group(2), 16)
            tail = m.group(3)
            if not started:
                if pc == start_pc:
                    started = True
                else:
                    continue
            rm = REG_RE.search(tail)
            rd = int(rm.group(1)) if rm else 0
            wdata = int(rm.group(2), 16) if rm else 0
            if rd == 0:
                wdata = 0
            commits.append((pc, inst, rd, wdata))
            if tohost_addr != 0:
                mm = MEM_RE.search(tail)
                if mm and (int(mm.group(1), 16) & ~0x3) == (tohost_addr & ~0x3):
                    # Store to tohost marks the exact end of program execution
                    break
    return commits


def parse_dut_log(log_path: Path, limit: int):
    commits = []
    with log_path.open() as f:
        for line in f:
            line = line.strip()
            if not line:
                continue
            m = DUT_RE.match(line)
            if not m:
                raise ValueError(f"Malformed DUT commit line: {line}")
            pc = int(m.group(1), 16)
            inst = int(m.group(2), 16)
            rd = int(m.group(3)) if m.group(3) else 0
            wdata = int(m.group(4), 16) if m.group(4) else 0
            if rd == 0:
                wdata = 0
            commits.append((pc, inst, rd, wdata))
            if limit > 0 and len(commits) >= limit:
                break
    return commits


def main():
    ap = argparse.ArgumentParser(description="Spike vs MyRV DiffTest")
    ap.add_argument("--elf", required=True, help="Compiled RISC-V ELF file")
    ap.add_argument("--dut-log", required=True, help="DUT commit trace log from sim_main")
    ap.add_argument("--isa", default="rv32ima_zicsr", help="Spike ISA string")
    ap.add_argument("--ignore-pmu-csr", action="store_true",
                    help="Ignore rd wdata differences for cycle/perf CSR reads")
    args = ap.parse_args()

    tohost_addr = find_tohost_addr(args.elf)

    with tempfile.NamedTemporaryFile(prefix="spike_", suffix=".log", delete=False) as tf:
        spike_log = Path(tf.name)

    try:
        cmd = [
            "spike",
            f"--isa={args.isa}",
            "--log-commits",
            f"--log={spike_log}",
            args.elf,
        ]
        res = subprocess.run(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, text=True, timeout=30)
        if res.returncode != 0:
            print(f"[difftest] Spike exited with code {res.returncode}: {res.stderr}", file=sys.stderr)
            sys.exit(1)

        ref_commits = parse_spike_log(spike_log, tohost_addr)
        dut_commits = parse_dut_log(Path(args.dut_log), limit=len(ref_commits))
    finally:
        spike_log.unlink(missing_ok=True)

    if len(ref_commits) == 0:
        print("[difftest] ERROR: Spike produced 0 commits starting at 0x80000000", file=sys.stderr)
        sys.exit(1)

    if len(dut_commits) < len(ref_commits):
        print(
            f"[difftest] FAIL: DUT retired fewer instructions ({len(dut_commits)}) "
            f"than Spike ({len(ref_commits)})",
            file=sys.stderr,
        )
        sys.exit(1)

    for idx, (ref, dut) in enumerate(zip(ref_commits, dut_commits)):
        r_pc, r_inst, r_rd, r_val = ref
        d_pc, d_inst, d_rd, d_val = dut
        pmu_skip = args.ignore_pmu_csr and is_perf_csr_inst(r_inst)
        mismatch = (r_pc != d_pc) or (r_inst != d_inst) or (r_rd != d_rd) or (not pmu_skip and r_val != d_val)
        if mismatch:
            print(f"[difftest] MISMATCH at retired instruction #{idx}:", file=sys.stderr)
            print(f"  Spike: pc=0x{r_pc:08x} inst=0x{r_inst:08x} x{r_rd}=0x{r_val:08x}", file=sys.stderr)
            print(f"  MyRV : pc=0x{d_pc:08x} inst=0x{d_inst:08x} x{d_rd}=0x{d_val:08x}", file=sys.stderr)
            # Show 3 instructions of prior context
            start = max(0, idx - 3)
            print("  Recent commits before mismatch:", file=sys.stderr)
            for j in range(start, idx):
                pc, inst, rd, val = ref_commits[j]
                print(f"    #{j}: pc=0x{pc:08x} inst=0x{inst:08x} x{rd}=0x{val:08x}", file=sys.stderr)
            sys.exit(1)

    print(f"[difftest] PASS: {len(ref_commits)} retired instructions matched Spike bit-for-bit!")


if __name__ == "__main__":
    main()
