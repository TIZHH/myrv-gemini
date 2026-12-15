#!/usr/bin/env python3
"""Read one Phase 7 result from a Linux serial port without third-party packages."""
import argparse
import os
import select
import sys
import termios
import time
import tty


def check(port, timeout):
    fd = os.open(port, os.O_RDONLY | os.O_NOCTTY | os.O_NONBLOCK)
    try:
        previous = termios.tcgetattr(fd)
        try:
            tty.setraw(fd, termios.TCSANOW)
            config = termios.tcgetattr(fd)
            config[2] &= ~(termios.CSTOPB | termios.CRTSCTS)
            config[2] |= termios.CLOCAL | termios.CREAD
            config[4] = config[5] = termios.B115200
            termios.tcsetattr(fd, termios.TCSANOW, config)
            termios.tcflush(fd, termios.TCIFLUSH)
            deadline = time.monotonic() + timeout
            data = b""
            while True:
                remaining = deadline - time.monotonic()
                if remaining <= 0 or not select.select([fd], [], [], remaining)[0]:
                    print("No Phase 7 result. Check port, B10 wiring, CLK6 and SW2.", file=sys.stderr)
                    return 2
                chunk = os.read(fd, 4096)
                if not chunk:
                    raise OSError("Serial device disconnected")
                sys.stdout.buffer.write(chunk)
                sys.stdout.buffer.flush()
                data += chunk
                if b"MyRV Phase7 FAIL\r\n" in data:
                    return 1
                if b"MyRV Phase7 OK\r\n" in data:
                    return 0
                data = data[-32:]
        finally:
            termios.tcsetattr(fd, termios.TCSANOW, previous)
    finally:
        os.close(fd)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("port", help="e.g. /dev/serial/by-id/...")
    parser.add_argument("--timeout", type=float, default=5.0)
    args = parser.parse_args()
    try:
        sys.exit(check(args.port, args.timeout))
    except (OSError, termios.error) as exc:
        parser.exit(2, f"{args.port}: {exc}\n")
