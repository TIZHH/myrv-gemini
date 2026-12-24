#!/usr/bin/env python3
"""Upload a compiled RISC-V raw binary (.bin) to MyRV PQC-SoC v2 BootROM over 115200 8N1 UART.

Protocol (little-endian):
  Magic  : b"MYRV" (4 bytes)
  Addr   : uint32  (default 0x80000000)
  Length : uint32  (payload byte count)
  CRC32  : uint32  (standard IEEE 802.3 zlib.crc32)
  Payload: <Length> raw bytes

Zero third-party Python dependencies (uses stdlib termios/select/zlib only).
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


def open_serial(port):
    fd = os.open(port, os.O_RDWR | os.O_NOCTTY | os.O_NONBLOCK)
    previous = termios.tcgetattr(fd)
    tty.setraw(fd, termios.TCSANOW)
    cfg = termios.tcgetattr(fd)
    cfg[2] &= ~(termios.CSTOPB | termios.CRTSCTS)
    cfg[2] |= termios.CLOCAL | termios.CREAD
    cfg[4] = cfg[5] = termios.B115200
    termios.tcsetattr(fd, termios.TCSANOW, cfg)
    termios.tcflush(fd, termios.TCIOFLUSH)
    return fd, previous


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
        # Pace slightly so 64-byte RX FIFO never overflows even at full 115200 burst
        time.sleep(written * 10.0 / 115200.0)


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("port", help="Serial device, e.g. /dev/ttyUSB0")
    ap.add_argument("binary", help="Compiled raw .bin file (linked at 0x80000000)")
    ap.add_argument("--addr", type=lambda s: int(s, 0), default=0x80000000, help="Load/entry address")
    ap.add_argument("--listen", type=float, default=10.0, help="Seconds to stream UART output after upload")
    args = ap.parse_args()

    payload = Path(args.binary).read_bytes()
    crc = zlib.crc32(payload) & 0xFFFFFFFF
    frame = b"MYRV" + struct.pack("<III", args.addr, len(payload), crc) + payload

    print(f"[uart_load] Sending {args.binary} ({len(payload)} bytes, addr=0x{args.addr:08x}, crc=0x{crc:08x}) -> {args.port}")
    fd, prev = open_serial(args.port)
    try:
        t0 = time.monotonic()
        write_all(fd, frame)
        dt = time.monotonic() - t0
        print(f"[uart_load] Sent {len(frame)} bytes in {dt:.2f}s. Streaming board UART output ({args.listen}s)...\n")

        deadline = time.monotonic() + args.listen
        while True:
            rem = deadline - time.monotonic()
            if rem <= 0:
                break
            rfds, _, _ = select.select([fd], [], [], rem)
            if not rfds:
                break
            chunk = os.read(fd, 4096)
            if not chunk:
                break
            sys.stdout.buffer.write(chunk)
            sys.stdout.buffer.flush()
    finally:
        termios.tcsetattr(fd, termios.TCSANOW, prev)
        os.close(fd)


if __name__ == "__main__":
    main()
