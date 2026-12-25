#!/usr/bin/env bash
# Build all 4 NIST PQC standards (FIPS 203 ML-KEM, FIPS 204 ML-DSA, FIPS 205 SLH-DSA, FIPS 206 FN-DSA/Falcon)
# in Pure-SW, HW-Keccak, and HW-Keccak+NTT modes + demo_hello.bin
# into fpga/prodigy/pqc_bins/ AND run x86 native golden reference verification!
set -euo pipefail
cd "$(dirname "$0")/../../.."

OUT_BIN="fpga/prodigy/pqc_bins"
TMP_DIR="sw/build/pqc"
mkdir -p "$OUT_BIN" "$TMP_DIR/host"

RV_CC="riscv64-unknown-elf-gcc"
RV_OBJCOPY="riscv64-unknown-elf-objcopy"
RV_SIZE="riscv64-unknown-elf-size"
RV_FLAGS=(-march=rv32im_zicsr -mabi=ilp32 -O2 -ffreestanding -nostdlib -fno-builtin
          -Wl,--no-warn-rwx-segments -DPQC_PROFILE
          -Isw/apps/pqc/freestanding_inc -Isw/common -Isw/apps/pqc -Isw/apps/pqc/pqclean/common)

echo "=== 1. Building demo_hello.bin ==="
"$RV_CC" -march=rv32im_zicsr -mabi=ilp32 -O2 -ffreestanding -nostdlib \
  -Wl,--no-warn-rwx-segments -Isw/common -T sw/fpga/fpga_ram512k.ld \
  sw/fpga/fpga_crt0.S sw/common/runtime.c sw/apps/hello_c/main.c -lgcc \
  -o "$TMP_DIR/demo_hello.elf"
"$RV_OBJCOPY" -O binary "$TMP_DIR/demo_hello.elf" "$OUT_BIN/demo_hello.bin"
"$RV_SIZE" "$TMP_DIR/demo_hello.elf"

for v in 512 768 1024; do
  name="ml_kem_${v}"
  src="sw/apps/pqc/pqclean/ml-kem-${v}"
  echo "=== Building ${name} (SW + HW-Keccak + HW-Keccak+NTT + x86 Golden) ==="
  "$RV_CC" "${RV_FLAGS[@]}" -DKEM_VARIANT="${v}" -I"$src" -T sw/fpga/fpga_ram512k.ld \
    sw/fpga/fpga_crt0.S sw/common/runtime.c \
    sw/apps/pqc/pqc_libc.c sw/apps/pqc/pqc_randombytes.c \
    sw/apps/pqc/pqclean/common/fips202.c "$src"/*.c \
    sw/apps/pqc/bench_kem.c -lgcc -o "$TMP_DIR/${name}.elf"
  "$RV_OBJCOPY" -O binary "$TMP_DIR/${name}.elf" "$OUT_BIN/${name}.bin"

  "$RV_CC" "${RV_FLAGS[@]}" -DUSE_HW_KECCAK -DKEM_VARIANT="${v}" -I"$src" -T sw/fpga/fpga_ram512k.ld \
    sw/fpga/fpga_crt0.S sw/common/runtime.c \
    sw/apps/pqc/pqc_libc.c sw/apps/pqc/pqc_randombytes.c \
    sw/apps/pqc/pqclean/common/fips202.c "$src"/*.c \
    sw/apps/pqc/bench_kem.c -lgcc -o "$TMP_DIR/${name}_hwk.elf"
  "$RV_OBJCOPY" -O binary "$TMP_DIR/${name}_hwk.elf" "$OUT_BIN/${name}_hwk.bin"

  "$RV_CC" "${RV_FLAGS[@]}" -DUSE_HW_KECCAK -DUSE_HW_SAMPLER -DUSE_HW_NTT -DKEM_VARIANT="${v}" -I"$src" -T sw/fpga/fpga_ram512k.ld \
    sw/fpga/fpga_crt0.S sw/common/runtime.c \
    sw/apps/pqc/pqc_libc.c sw/apps/pqc/pqc_randombytes.c \
    sw/apps/pqc/pqclean/common/fips202.c "$src"/*.c \
    sw/apps/pqc/bench_kem.c -lgcc -o "$TMP_DIR/${name}_hwkn.elf"
  "$RV_OBJCOPY" -O binary "$TMP_DIR/${name}_hwkn.elf" "$OUT_BIN/${name}_hwkn.bin"
  "$RV_SIZE" "$TMP_DIR/${name}.elf" "$TMP_DIR/${name}_hwk.elf" "$TMP_DIR/${name}_hwkn.elf"

  gcc -O2 -DHOST_BENCH -DKEM_VARIANT="${v}" -Isw/apps/pqc -Isw/apps/pqc/pqclean/common -I"$src" \
    sw/apps/pqc/pqc_randombytes.c sw/apps/pqc/pqclean/common/fips202.c "$src"/*.c \
    sw/apps/pqc/bench_kem.c -o "$TMP_DIR/host/${name}"
  "$TMP_DIR/host/${name}"
done

for v in 44 65 87; do
  name="ml_dsa_${v}"
  src="sw/apps/pqc/pqclean/ml-dsa-${v}"
  echo "=== Building ${name} (SW + HW-Keccak + HW-Keccak+NTT + x86 Golden) ==="
  "$RV_CC" "${RV_FLAGS[@]}" -DDSA_VARIANT="${v}" -I"$src" -T sw/fpga/fpga_ram512k.ld \
    sw/fpga/fpga_crt0.S sw/common/runtime.c \
    sw/apps/pqc/pqc_libc.c sw/apps/pqc/pqc_randombytes.c \
    sw/apps/pqc/pqclean/common/fips202.c "$src"/*.c \
    sw/apps/pqc/bench_dsa.c -lgcc -o "$TMP_DIR/${name}.elf"
  "$RV_OBJCOPY" -O binary "$TMP_DIR/${name}.elf" "$OUT_BIN/${name}.bin"

  "$RV_CC" "${RV_FLAGS[@]}" -DUSE_HW_KECCAK -DDSA_VARIANT="${v}" -I"$src" -T sw/fpga/fpga_ram512k.ld \
    sw/fpga/fpga_crt0.S sw/common/runtime.c \
    sw/apps/pqc/pqc_libc.c sw/apps/pqc/pqc_randombytes.c \
    sw/apps/pqc/pqclean/common/fips202.c "$src"/*.c \
    sw/apps/pqc/bench_dsa.c -lgcc -o "$TMP_DIR/${name}_hwk.elf"
  "$RV_OBJCOPY" -O binary "$TMP_DIR/${name}_hwk.elf" "$OUT_BIN/${name}_hwk.bin"

  "$RV_CC" "${RV_FLAGS[@]}" -DUSE_HW_KECCAK -DUSE_HW_SAMPLER -DUSE_HW_NTT -DDSA_VARIANT="${v}" -I"$src" -T sw/fpga/fpga_ram512k.ld \
    sw/fpga/fpga_crt0.S sw/common/runtime.c \
    sw/apps/pqc/pqc_libc.c sw/apps/pqc/pqc_randombytes.c \
    sw/apps/pqc/pqclean/common/fips202.c "$src"/*.c \
    sw/apps/pqc/bench_dsa.c -lgcc -o "$TMP_DIR/${name}_hwkn.elf"
  "$RV_OBJCOPY" -O binary "$TMP_DIR/${name}_hwkn.elf" "$OUT_BIN/${name}_hwkn.bin"
  "$RV_SIZE" "$TMP_DIR/${name}.elf" "$TMP_DIR/${name}_hwk.elf" "$TMP_DIR/${name}_hwkn.elf"

  gcc -O2 -DHOST_BENCH -DDSA_VARIANT="${v}" -Isw/apps/pqc -Isw/apps/pqc/pqclean/common -I"$src" \
    sw/apps/pqc/pqc_randombytes.c sw/apps/pqc/pqclean/common/fips202.c "$src"/*.c \
    sw/apps/pqc/bench_dsa.c -o "$TMP_DIR/host/${name}"
  "$TMP_DIR/host/${name}"
done

# FIPS 205: SLH-DSA (SPHINCS+-SHAKE-128f-simple) — Pure-SW + HW-Keccak (zero RTL edits)
{
  name="slh_dsa_128f"
  src="sw/apps/pqc/pqclean/slh-dsa-128f"
  echo "=== Building ${name} (SW + HW-Keccak + x86 Golden) ==="
  "$RV_CC" "${RV_FLAGS[@]}" -I"$src" -T sw/fpga/fpga_ram512k.ld \
    sw/fpga/fpga_crt0.S sw/common/runtime.c \
    sw/apps/pqc/pqc_libc.c sw/apps/pqc/pqc_randombytes.c \
    sw/apps/pqc/pqclean/common/fips202.c "$src"/*.c \
    sw/apps/pqc/bench_slh.c -lgcc -o "$TMP_DIR/${name}.elf"
  "$RV_OBJCOPY" -O binary "$TMP_DIR/${name}.elf" "$OUT_BIN/${name}.bin"

  "$RV_CC" "${RV_FLAGS[@]}" -DUSE_HW_KECCAK -I"$src" -T sw/fpga/fpga_ram512k.ld \
    sw/fpga/fpga_crt0.S sw/common/runtime.c \
    sw/apps/pqc/pqc_libc.c sw/apps/pqc/pqc_randombytes.c \
    sw/apps/pqc/pqclean/common/fips202.c "$src"/*.c \
    sw/apps/pqc/bench_slh.c -lgcc -o "$TMP_DIR/${name}_hwk.elf"
  "$RV_OBJCOPY" -O binary "$TMP_DIR/${name}_hwk.elf" "$OUT_BIN/${name}_hwk.bin"
  "$RV_SIZE" "$TMP_DIR/${name}.elf" "$TMP_DIR/${name}_hwk.elf"

  gcc -O2 -DHOST_BENCH -Isw/apps/pqc -Isw/apps/pqc/pqclean/common -I"$src" \
    sw/apps/pqc/pqc_randombytes.c sw/apps/pqc/pqclean/common/fips202.c "$src"/*.c \
    sw/apps/pqc/bench_slh.c -o "$TMP_DIR/host/${name}"
  "$TMP_DIR/host/${name}"
}

# FIPS 206: FN-DSA (Falcon-512 / Falcon-1024) — Pure-SW + HW-Keccak + HW-Keccak+NTT (zero RTL edits)
for v in 512 1024; do
  name="falcon_${v}"
  src="sw/apps/pqc/pqclean/falcon-${v}"
  echo "=== Building ${name} (SW + HW-Keccak + HW-Keccak+NTT + x86 Golden) ==="
  "$RV_CC" "${RV_FLAGS[@]}" -DFALCON_VARIANT="${v}" -I"$src" -T sw/fpga/fpga_ram512k.ld \
    sw/fpga/fpga_crt0.S sw/common/runtime.c \
    sw/apps/pqc/pqc_libc.c sw/apps/pqc/pqc_randombytes.c \
    sw/apps/pqc/pqclean/common/fips202.c "$src"/*.c \
    sw/apps/pqc/bench_falcon.c -lgcc -o "$TMP_DIR/${name}.elf"
  "$RV_OBJCOPY" -O binary "$TMP_DIR/${name}.elf" "$OUT_BIN/${name}.bin"

  "$RV_CC" "${RV_FLAGS[@]}" -DUSE_HW_KECCAK -DFALCON_VARIANT="${v}" -I"$src" -T sw/fpga/fpga_ram512k.ld \
    sw/fpga/fpga_crt0.S sw/common/runtime.c \
    sw/apps/pqc/pqc_libc.c sw/apps/pqc/pqc_randombytes.c \
    sw/apps/pqc/pqclean/common/fips202.c "$src"/*.c \
    sw/apps/pqc/bench_falcon.c -lgcc -o "$TMP_DIR/${name}_hwk.elf"
  "$RV_OBJCOPY" -O binary "$TMP_DIR/${name}_hwk.elf" "$OUT_BIN/${name}_hwk.bin"

  "$RV_CC" "${RV_FLAGS[@]}" -DUSE_HW_KECCAK -DUSE_HW_NTT -DFALCON_VARIANT="${v}" -I"$src" -T sw/fpga/fpga_ram512k.ld \
    sw/fpga/fpga_crt0.S sw/common/runtime.c \
    sw/apps/pqc/pqc_libc.c sw/apps/pqc/pqc_randombytes.c \
    sw/apps/pqc/pqclean/common/fips202.c "$src"/*.c \
    sw/apps/pqc/bench_falcon.c -lgcc -o "$TMP_DIR/${name}_hwkn.elf"
  "$RV_OBJCOPY" -O binary "$TMP_DIR/${name}_hwkn.elf" "$OUT_BIN/${name}_hwkn.bin"
  "$RV_SIZE" "$TMP_DIR/${name}.elf" "$TMP_DIR/${name}_hwk.elf" "$TMP_DIR/${name}_hwkn.elf"

  gcc -O2 -DHOST_BENCH -DFALCON_VARIANT="${v}" -Isw/apps/pqc -Isw/apps/pqc/pqclean/common -I"$src" \
    sw/apps/pqc/pqc_randombytes.c sw/apps/pqc/pqclean/common/fips202.c "$src"/*.c \
    sw/apps/pqc/bench_falcon.c -o "$TMP_DIR/host/${name}"
  "$TMP_DIR/host/${name}"
done

ls -lh "$OUT_BIN"/*.bin
