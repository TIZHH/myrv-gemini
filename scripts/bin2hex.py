#!/usr/bin/env python3
"""Convert a raw little-endian RISC-V binary into a 32-bit word $readmemh hex file."""

import struct
import sys
from pathlib import Path

if len(sys.argv) != 3:
    print("Usage: bin2hex.py <in.bin> <out.hex>", file=sys.stderr)
    sys.exit(2)

data = Path(sys.argv[1]).read_bytes()
# Pad to 4-byte boundary
if len(data) % 4 != 0:
    data += b"\x00" * (4 - (len(data) % 4))

words = [f"{w:08x}" for (w,) in struct.iter_unpack("<I", data)]
# Pad up to 4096 words (16 KB BRAM) with zeros so $readmemh initializes every slot cleanly
while len(words) < 4096:
    words.append("00000000")

Path(sys.argv[2]).write_text("\n".join(words[:4096]) + "\n")
print(f"[bin2hex] Wrote {len(data)//4} firmware words (padded to 4096) -> {sys.argv[2]}")
