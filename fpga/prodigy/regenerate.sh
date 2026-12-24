#!/usr/bin/env bash
# Rebuild bootrom.mem + MyRvFpgaTop.sv (In-Order) and/or MyRvFpgaTop_ooo.sv (Out-of-Order).
#
# Usage:
#   bash fpga/prodigy/regenerate.sh            # Rebuild BootROM + BOTH In-Order and OoO SV files
#   bash fpga/prodigy/regenerate.sh --inorder  # Rebuild BootROM + In-Order only
#   bash fpga/prodigy/regenerate.sh --ooo      # Rebuild BootROM + OoO only
set -euo pipefail
cd "$(dirname "$0")/../.."

DO_INORDER=1
DO_OOO=1
case "${1:-}" in
  "") ;;
  --inorder) DO_OOO=0 ;;
  --ooo)     DO_INORDER=0 ;;
  *) echo "Usage: $0 [--inorder|--ooo]" >&2; exit 2 ;;
esac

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
cp "$out/bootrom.mem" "$d/bootrom.mem"

emit_variant() {
  local label="$1"
  local dest="$2"
  shift 2
  local sub="$out/$label"
  mkdir -p "$sub"
  echo "[regenerate] Generating $dest ($label, 16KB Cache, 512KB RAM, 16KB BootROM, 100MHz/115200)..."
  mill myrv.run --fpga --target-dir "$sub" \
    "$@" --cache 16k --sb on --prefetch on \
    --ram-kb 512 --bootrom-kb 16 --uart-div 868 --init-hex bootrom.mem
  grep -Fq '$readmemh("bootrom.mem"' "$sub/MyRvFpgaTop.sv"
  if grep -Eq '\bW1_addr\b|\bRW1_addr\b' "$sub/MyRvFpgaTop.sv"; then
    echo "[regenerate] ERROR: multi-write-port memory detected in $dest!" >&2
    exit 1
  fi
  cp "$sub/MyRvFpgaTop.sv" "$d/$dest"
  echo "[regenerate] BRAM port audit PASS -> $d/$dest"
}

if [[ "$DO_INORDER" -eq 1 ]]; then
  emit_variant "2-Wide InOrder" "MyRvFpgaTop.sv" --width 2 --bp tournament
fi
if [[ "$DO_OOO" -eq 1 ]]; then
  emit_variant "2-Wide OoO" "MyRvFpgaTop_ooo.sv" --ooo --bp tournament
fi
