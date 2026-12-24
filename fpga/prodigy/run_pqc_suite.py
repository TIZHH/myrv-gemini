#!/usr/bin/env python3
"""Run NIST PQC benchmarks (Pure-SW and/or HW-Keccak) back-to-back on MyRV FPGA over UART."""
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

SW_SUITE = [
    ("demo_hello.bin",  5.0),
    ("ml_kem_512.bin",  10.0),
    ("ml_kem_768.bin",  10.0),
    ("ml_kem_1024.bin", 10.0),
    ("ml_dsa_44.bin",   15.0),
    ("ml_dsa_65.bin",   20.0),
    ("ml_dsa_87.bin",   25.0),
]

HWK_SUITE = [
    ("ml_kem_512_hwk.bin",  10.0),
    ("ml_kem_768_hwk.bin",  10.0),
    ("ml_kem_1024_hwk.bin", 10.0),
    ("ml_dsa_44_hwk.bin",   15.0),
    ("ml_dsa_65_hwk.bin",   20.0),
    ("ml_dsa_87_hwk.bin",   25.0),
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


def run_one(fd, bin_path, timeout, load_addr=0x80000000):
    payload = bin_path.read_bytes()
    crc = zlib.crc32(payload) & 0xFFFFFFFF
    frame = b"MYRV" + struct.pack("<III", load_addr, len(payload), crc) + payload

    termios.tcflush(fd, termios.TCIFLUSH)
    print(f"\n>>> Uploading {bin_path.name} ({len(payload)} bytes, crc=0x{crc:08x})...", flush=True)
    write_all(fd, frame)

    buf = b""
    deadline = time.monotonic() + timeout
    while True:
        rem = deadline - time.monotonic()
        if rem <= 0:
            return False, buf.decode(errors="replace")
        rfds, _, _ = select.select([fd], [], [], rem)
        if not rfds:
            return False, buf.decode(errors="replace")
        chunk = os.read(fd, 4096)
        if not chunk:
            raise OSError("Serial device disconnected")
        sys.stdout.buffer.write(chunk)
        sys.stdout.buffer.flush()
        buf += chunk
        if b"[BOOT] APP RETURNED rc=0" in buf:
            return True, buf.decode(errors="replace")
        if b"[BOOT] APP RETURNED rc=" in buf or b"[BOOT] CRC FAIL" in buf or b"[BOOT] ERR:" in buf:
            return False, buf.decode(errors="replace")


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("port", help="Serial device, e.g. /dev/ttyUSB0")
    ap.add_argument("--mode", choices=["hwk", "sw", "both"], default="hwk",
                    help="hwk=HW-Keccak accelerated (default), sw=pure software, both=side-by-side")
    ap.add_argument("--bins-dir", default=str(Path(__file__).resolve().parent / "pqc_bins"))
    ap.add_argument("--only", help="Optional substring filter, e.g. ml_kem_768")
    args = ap.parse_args()

    if args.mode == "sw":
        suite = SW_SUITE
    elif args.mode == "hwk":
        suite = HWK_SUITE
    else:
        suite = SW_SUITE + HWK_SUITE

    bins_dir = Path(args.bins_dir)
    fd, prev = open_serial(args.port)
    passed = 0
    failed = 0
    try:
        for fname, timeout in suite:
            if args.only and args.only not in fname:
                continue
            path = bins_dir / fname
            if not path.exists():
                print(f"[SKIP] Missing {path}", file=sys.stderr)
                continue
            ok, _ = run_one(fd, path, timeout)
            if ok:
                passed += 1
            else:
                failed += 1
                print(f"[FAIL] {fname} did not return rc=0!", file=sys.stderr)
            time.sleep(0.1)
    finally:
        termios.tcsetattr(fd, termios.TCSANOW, prev)
        os.close(fd)

    print(f"\n=== PQC Hardware Suite ({args.mode}) Summary: {passed} passed, {failed} failed ===")
    sys.exit(0 if failed == 0 and passed > 0 else 1)


if __name__ == "__main__":
    main()
