#!/usr/bin/env bash
# Optional: rebuild the two tracked inputs from Phase 7. Not needed on Vivado host.
set -euo pipefail
cd "$(dirname "$0")/../.."
d=fpga/prodigy
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
flags=(-march=rv32im_zicsr -mabi=ilp32 -O2 -ffreestanding -Isw/common)
riscv64-unknown-elf-gcc "${flags[@]}" -Dmain=hello_main -c sw/apps/hello_c/main.c -o "$out/hello.o"
riscv64-unknown-elf-gcc "${flags[@]}" -nostdlib -Wl,--no-warn-rwx-segments -T "$d/bram.ld" \
  sw/common/crt0.S sw/common/runtime.c "$out/hello.o" "$d/serial_main.c" -lgcc -o "$out/fw.elf"
riscv64-unknown-elf-objcopy -O binary "$out/fw.elf" "$out/fw.bin"
test "$(wc -c < "$out/fw.bin")" -le 16384
python3 scripts/bin2hex.py "$out/fw.bin" "$out/hello.mem"
tohost=$(riscv64-unknown-elf-nm "$out/fw.elf" | awk '$3=="tohost" {print "0x"$1}')
test -n "$tohost"
mill myrv.run --fpga --target-dir "$out" --width 2 --bp bht2 --cache 2way \
  --uart-div 868 --tohost "$tohost" --init-hex hello.mem
grep -Fq '$readmemh("hello.mem"' "$out/MyRvFpgaTop.sv"
cp "$out/hello.mem" "$out/MyRvFpgaTop.sv" "$d/"
