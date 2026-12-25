#!/usr/bin/env python3
"""Run NIST PQC benchmarks (Pure-SW and/or HW-Keccak) back-to-back on MyRV FPGA over UART.

Supports patching iteration count (--iters 10000) and random 64-bit seed (--random-seed)
directly into the .bin payload before upload — zero recompilation or Vivado rebuild needed!
"""
import argparse
import os
import select
import struct
import sys
import termios
import time
import tty
import zlib
from pathlib import Path

CFG_MAGIC = struct.pack("<II", 0x43464731, 0x50514342)

SW_SUITE = [
    "demo_hello.bin",
    "ml_kem_512.bin",
    "ml_kem_768.bin",
    "ml_kem_1024.bin",
    "ml_dsa_44.bin",
    "ml_dsa_65.bin",
    "ml_dsa_87.bin",
    "slh_dsa_128f.bin",
    "falcon_512.bin",
    "falcon_1024.bin",
]

HWK_SUITE = [
    "ml_kem_512_hwk.bin",
    "ml_kem_768_hwk.bin",
    "ml_kem_1024_hwk.bin",
    "ml_dsa_44_hwk.bin",
    "ml_dsa_65_hwk.bin",
    "ml_dsa_87_hwk.bin",
    "slh_dsa_128f_hwk.bin",
    "falcon_512_hwk.bin",
    "falcon_1024_hwk.bin",
]

HWKN_SUITE = [
    "ml_kem_512_hwkn.bin",
    "ml_kem_768_hwkn.bin",
    "ml_kem_1024_hwkn.bin",
    "ml_dsa_44_hwkn.bin",
    "ml_dsa_65_hwkn.bin",
    "ml_dsa_87_hwkn.bin",
    "slh_dsa_128f_hwk.bin",
    "falcon_512_hwkn.bin",
    "falcon_1024_hwkn.bin",
]


def open_serial(port):
    fd = os.open(port, os.O_RDWR | os.O_NOCTTY | os.O_NONBLOCK)
    prev = termios.tcgetattr(fd)
    tty.setraw(fd, termios.TCSANOW)
    cfg = termios.tcgetattr(fd)
    cfg[2] &= ~(termios.CSTOPB | termios.CRTSCTS)
    cfg[2] |= termios.CLOCAL | termios.CREAD
    cfg[4] = cfg[5] = termios.B115200
    termios.tcsetattr(fd, termios.TCSANOW, cfg)
    termios.tcflush(fd, termios.TCIOFLUSH)
    return fd, prev


def write_all(fd, data, chunk_size=64):
    view = memoryview(data)
    sent = 0
    total = len(data)
    while sent < total:
        n = min(chunk_size, total - sent)
        _, wfds, _ = select.select([], [fd], [], 5.0)
        if not wfds:
            raise TimeoutError("Serial TX timed out")
        written = os.write(fd, view[sent : sent + n])
        sent += written
        time.sleep(written * 10.0 / 115200.0)


def patch_bench_cfg(payload: bytes, iters: int, seed: int | None) -> tuple[bytes, int | None]:
    idx = payload.find(CFG_MAGIC)
    if idx < 0:
        return payload, None  # non-PQC binary such as demo_hello.bin
    if payload.find(CFG_MAGIC, idx + 8) >= 0:
        raise ValueError("Duplicate CFG_MAGIC found in binary")
    buf = bytearray(payload)
    cur_iters, cur_lo, cur_hi = struct.unpack_from("<III", buf, idx + 8)
    used_seed = (cur_hi << 32) | cur_lo if seed is None else (seed & 0xFFFFFFFFFFFFFFFF)
    struct.pack_into("<III", buf, idx + 8, iters, used_seed & 0xFFFFFFFF, (used_seed >> 32) & 0xFFFFFFFF)
    return bytes(buf), used_seed


def run_one(fd, bin_path, iters, seed, idle_timeout, log_fh, load_addr=0x80000000):
    raw = bin_path.read_bytes()
    payload, used_seed = patch_bench_cfg(raw, iters, seed)
    crc = zlib.crc32(payload) & 0xFFFFFFFF
    frame = b"MYRV" + struct.pack("<III", load_addr, len(payload), crc) + payload

    termios.tcflush(fd, termios.TCIFLUSH)
    seed_str = f" iters={iters} seed=0x{used_seed:016x}" if used_seed is not None else ""
    hdr = f"\n>>> Uploading {bin_path.name} ({len(payload)} bytes,{seed_str} crc=0x{crc:08x})...\n"
    sys.stdout.write(hdr)
    sys.stdout.flush()
    if log_fh:
        log_fh.write(hdr)
        log_fh.flush()

    t0 = time.monotonic()
    write_all(fd, frame)

    buf = b""
    last_rx = time.monotonic()
    while True:
        rem = idle_timeout - (time.monotonic() - last_rx)
        if rem <= 0:
            return False, buf.decode(errors="replace")
        rfds, _, _ = select.select([fd], [], [], min(rem, 1.0))
        if not rfds:
            continue
        chunk = os.read(fd, 4096)
        if not chunk:
            raise OSError("Serial device disconnected")
        last_rx = time.monotonic()
        sys.stdout.buffer.write(chunk)
        sys.stdout.buffer.flush()
        if log_fh:
            log_fh.write(chunk.decode(errors="replace"))
            log_fh.flush()
        buf += chunk
        if b"[BOOT] APP RETURNED rc=0" in buf:
            dt = time.monotonic() - t0
            msg = f"[HOST] {bin_path.name} DONE in {dt:.2f}s\n"
            sys.stdout.write(msg)
            sys.stdout.flush()
            if log_fh:
                log_fh.write(msg)
                log_fh.flush()
            return True, buf.decode(errors="replace")
        if b"[BOOT] APP RETURNED rc=" in buf or b"[BOOT] CRC FAIL" in buf or b"[BOOT] ERR:" in buf:
            return False, buf.decode(errors="replace")


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("port", help="Serial device, e.g. /dev/ttyUSB0")
    ap.add_argument("--mode", choices=["hwkn", "hwk", "sw", "both", "all"], default="hwkn",
                    help="hwkn=HW-Keccak+NTT (default), hwk=HW-Keccak only, sw=pure SW, both=SW+HWK, all=SW+HWK+HWKN")
    ap.add_argument("--iters", type=int, default=1,
                    help="Iterations per algorithm (e.g. 100, 1000, 10000)")
    ap.add_argument("--random-seed", action="store_true",
                    help="Generate a fresh cryptographic 64-bit OS random seed for each algorithm")
    ap.add_argument("--seed", type=lambda s: int(s, 0), default=None,
                    help="Explicit 64-bit seed (hex/dec), e.g. 0x123456789abcdef0")
    ap.add_argument("--idle-timeout", type=float, default=600.0,
                    help="Seconds to wait without UART output before timing out (default 600s)")
    ap.add_argument("--log", default=None, help="Optional file path to save full benchmark log")
    ap.add_argument("--bins-dir", default=str(Path(__file__).resolve().parent / "pqc_bins"))
    ap.add_argument("--only", help="Optional substring filter, e.g. ml_kem_768")
    args = ap.parse_args()

    if args.mode == "sw":
        suite = SW_SUITE
    elif args.mode == "hwk":
        suite = HWK_SUITE
    elif args.mode == "hwkn":
        suite = HWKN_SUITE
    elif args.mode == "both":
        suite = SW_SUITE + HWK_SUITE
    else:
        suite = SW_SUITE + HWK_SUITE + HWKN_SUITE

    bins_dir = Path(args.bins_dir)
    log_fh = open(args.log, "w", encoding="utf-8") if args.log else None
    fd, prev = open_serial(args.port)
    passed = 0
    failed = 0
    try:
        for fname in suite:
            if args.only and args.only not in fname:
                continue
            path = bins_dir / fname
            if not path.exists():
                print(f"[SKIP] Missing {path}", file=sys.stderr)
                continue
            seed = int.from_bytes(os.urandom(8), "little") if args.random_seed else args.seed
            if seed == 0:
                seed = 1
            ok, _ = run_one(fd, path, args.iters, seed, args.idle_timeout, log_fh)
            if ok:
                passed += 1
            else:
                failed += 1
                print(f"[FAIL] {fname} did not return rc=0!", file=sys.stderr)
            time.sleep(0.1)
    finally:
        termios.tcsetattr(fd, termios.TCSANOW, prev)
        os.close(fd)
        if log_fh:
            log_fh.close()

    summary = f"\n=== PQC Hardware Suite ({args.mode}, iters={args.iters}) Summary: {passed} passed, {failed} failed ===\n"
    sys.stdout.write(summary)
    sys.exit(0 if failed == 0 and passed > 0 else 1)


if __name__ == "__main__":
    main()
