#!/usr/bin/env bash
# Rebuild MyRvFpgaTop.sv and bootrom.mem for Single VU Prodigy (XCVU440 @ 100 MHz).
#
# Usage:
#   bash fpga/prodigy/regenerate.sh          # Default: 2-Wide InOrder + 16KB I$/D$ + SB + Prefetch + 512KB RAM
#   bash fpga/prodigy/regenerate.sh --ooo    # Optional: 2-Wide OoO (OooCore) + 16KB I$/D$ + SB + Prefetch + 512KB RAM
set -euo pipefail
cd "$(dirname "$0")/../.."

CORE_ARGS=(--width 2 --bp tournament)
MODE_LABEL="2-Wide InOrder"
if [[ "${1:-}" == "--ooo" ]]; then
  CORE_ARGS=(--ooo --bp tournament)
  MODE_LABEL="2-Wide OoO"
elif [[ -n "${1:-}" ]]; then
  echo "Usage: $0 [--ooo]" >&2
  exit 2
fi

d=fpga/prodigy
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT

echo "[regenerate] Building 16 KB BootROM firmware..."
flags=(-march=rv32im_zicsr -mabi=ilp32 -O2 -ffreestanding -Isw/common)
riscv64-unknown-elf-gcc "${flags[@]}" -nostdlib -Wl,--no-warn-rwx-segments \
  -T sw/fpga/bootrom/bootrom.ld \
  sw/fpga/bootrom/bootrom_crt0.S sw/common/runtime.c sw/fpga/bootrom/main.c \
  -lgcc -o "$out/bootrom.elf"
riscv64-unknown-elf-objcopy -O binary "$out/bootrom.elf" "$out/bootrom.bin"
size_bytes=$(wc -c < "$out/bootrom.bin")
echo "[regenerate] BootROM binary size: ${size_bytes} bytes (limit 16384)"
test "$size_bytes" -le 16384
python3 scripts/bin2hex.py "$out/bootrom.bin" "$out/bootrom.mem"

echo "[regenerate] Generating MyRvFpgaTop.sv ($MODE_LABEL, 16KB Cache, 512KB RAM, 16KB BootROM, 100MHz/115200)..."
mill myrv.run --fpga --target-dir "$out" \
  "${CORE_ARGS[@]}" --cache 16k --sb on --prefetch on \
  --ram-kb 512 --bootrom-kb 16 --uart-div 868 --init-hex bootrom.mem

grep -Fq '$readmemh("bootrom.mem"' "$out/MyRvFpgaTop.sv"

# Audit: ensure ZERO multi-write-port memories exist (prevents Vivado Synth 8-3391!)
if grep -Eq '\bW1_addr\b|\bRW1_addr\b' "$out/MyRvFpgaTop.sv"; then
  echo "[regenerate] ERROR: multi-write-port memory detected in MyRvFpgaTop.sv!" >&2
  exit 1
fi
echo "[regenerate] BRAM port audit PASS (all SRAMs are single-write / true dual-port R0+RW0)"

cp "$out/bootrom.mem" "$out/MyRvFpgaTop.sv" "$d/"
echo "[regenerate] Updated $d/bootrom.mem and $d/MyRvFpgaTop.sv"
