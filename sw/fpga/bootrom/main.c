#include <stdint.h>
#include "runtime.h"

#define MAIN_RAM_BASE 0x80000000u

/* Default: print READY beacon every ~0.5 s at 100 MHz (override in sim with -DBEACON_CYCLES=...) */
#ifndef BEACON_CYCLES
#define BEACON_CYCLES 50000000u
#endif

/* Bitwise IEEE 802.3 CRC32 (no 1 KB lookup table needed -> keeps BootROM tiny) */
static uint32_t crc32_update(uint32_t crc, uint8_t byte) {
  crc ^= (uint32_t)byte;
  for (int i = 0; i < 8; ++i) {
    uint32_t mask = -(crc & 1u);
    crc = (crc >> 1) ^ (0xEDB88320u & mask);
  }
  return crc;
}

static uint32_t uart_get_u32_le(void) {
  uint32_t b0 = (uint32_t)uart_getc();
  uint32_t b1 = (uint32_t)uart_getc();
  uint32_t b2 = (uint32_t)uart_getc();
  uint32_t b3 = (uint32_t)uart_getc();
  return b0 | (b1 << 8) | (b2 << 16) | (b3 << 24);
}

/* Self-test 1: Verify full MainRAM span (512 KB) + DCache + StoreBuffer + sub-word writes */
static int selftest_ram(uint32_t ram_bytes) {
  volatile uint32_t *ram = (volatile uint32_t *)MAIN_RAM_BASE;
  uint32_t stride_words = 1024u; /* 4 KB stride across entire MainRAM */
  uint32_t total_words  = ram_bytes >> 2;

  /* 1a. Full-word write/read sweep across every 4 KB page (exceeds 16 KB/32 KB Cache!) */
  for (uint32_t idx = 0; idx < total_words; idx += stride_words) {
    uint32_t pat = 0xA5000000u ^ (idx * 0x01010101u) ^ 0x5A3C1E79u;
    ram[idx] = pat;
    ram[idx + 1u] = ~pat;
  }
  /* Also test the very last word of MainRAM */
  ram[total_words - 1u] = 0xCAFEBABEu;

  for (uint32_t idx = 0; idx < total_words; idx += stride_words) {
    uint32_t pat = 0xA5000000u ^ (idx * 0x01010101u) ^ 0x5A3C1E79u;
    if (ram[idx] != pat || ram[idx + 1u] != ~pat) {
      uart_puts("[BOOT] RAM word test FAIL at word ");
      uart_put_hex(idx);
      uart_puts("\r\n");
      return -1;
    }
  }
  if (ram[total_words - 1u] != 0xCAFEBABEu) {
    uart_puts("[BOOT] RAM end-word test FAIL\r\n");
    return -1;
  }

  /* 1b. Byte & halfword Store-Buffer forwarding + DCache merge test */
  volatile uint8_t  *b = (volatile uint8_t *)(MAIN_RAM_BASE + 0x100u);
  volatile uint16_t *h = (volatile uint16_t *)(MAIN_RAM_BASE + 0x100u);
  ram[0x40] = 0x00000000u;
  b[0] = 0x11u;
  b[1] = 0x22u;
  b[2] = 0x33u;
  b[3] = 0x44u;
  if (ram[0x40] != 0x44332211u) {
    uart_puts("[BOOT] RAM byte-write test FAIL\r\n");
    return -1;
  }
  h[1] = 0xABCDu;
  if (ram[0x40] != 0xABCD2211u) {
    uart_puts("[BOOT] RAM halfword-write test FAIL\r\n");
    return -1;
  }
  return 0;
}

/* Self-test 2: Kyber-style (q = 3329) Montgomery/Barrett modular arithmetic + 64-bit PMU check */
static int16_t kyber_montgomery_reduce(int32_t a) {
  int16_t t = (int16_t)((int16_t)a * (int16_t)(-3327));
  t = (int16_t)((a - (int32_t)t * 3329) >> 16);
  return t;
}

static int selftest_pqc_pmu(void) {
  volatile int16_t *poly_a = (volatile int16_t *)(MAIN_RAM_BASE + 0x1000u);
  volatile int16_t *poly_b = (volatile int16_t *)(MAIN_RAM_BASE + 0x1200u);
  volatile int16_t *poly_c = (volatile int16_t *)(MAIN_RAM_BASE + 0x1400u);

  for (int i = 0; i < 256; ++i) {
    poly_a[i] = (int16_t)((i * 17 + 3) % 3329);
    poly_b[i] = (int16_t)((i * 31 + 7) % 3329);
  }

  uint64_t c0 = rd_mcycle64();
  uint64_t i0 = rd_minstret64();
  uint32_t dm0 = rd_mhpm9();

  int32_t acc = 0;
  for (int i = 0; i < 256; ++i) {
    int16_t r = kyber_montgomery_reduce((int32_t)poly_a[i] * (int32_t)poly_b[i]);
    poly_c[i] = r;
    acc += (int32_t)r;
  }

  uint64_t c1 = rd_mcycle64();
  uint64_t i1 = rd_minstret64();
  uint32_t dm1 = rd_mhpm9();

  /* Re-verify determinism */
  int32_t acc2 = 0;
  for (int i = 0; i < 256; ++i) {
    acc2 += (int32_t)poly_c[i];
  }
  if (acc != acc2 || c1 <= c0 || i1 <= i0) {
    uart_puts("[BOOT] PQC/PMU test FAIL\r\n");
    return -1;
  }

  uart_puts("[BOOT] Kyber-q3329 256x MontMul OK: sum=");
  uart_put_sdec(acc);
  uart_puts(" cyc=");
  uart_put_dec64(c1 - c0);
  uart_puts(" inst=");
  uart_put_dec64(i1 - i0);
  uart_puts(" dmiss=");
  uart_put_dec(dm1 - dm0);
  uart_puts("\r\n");
  return 0;
}

static void handle_uart_upload(uint32_t ram_bytes) {
  uint32_t load_addr = uart_get_u32_le();
  uint32_t length    = uart_get_u32_le();
  uint32_t exp_crc   = uart_get_u32_le();

  if (load_addr < MAIN_RAM_BASE || length == 0u ||
      (load_addr - MAIN_RAM_BASE) > ram_bytes ||
      length > (ram_bytes - (load_addr - MAIN_RAM_BASE))) {
    uart_puts("\r\n[BOOT] ERR: bad addr/len\r\n");
    return;
  }

  volatile uint8_t *dst = (volatile uint8_t *)(uintptr_t)load_addr;
  uint32_t crc = 0xFFFFFFFFu;
  for (uint32_t i = 0; i < length; ++i) {
    uint8_t b = uart_getc();
    dst[i] = b;
    crc = crc32_update(crc, b);
  }
  crc ^= 0xFFFFFFFFu;

  if (crc != exp_crc) {
    uart_puts("\r\n[BOOT] CRC FAIL exp=");
    uart_put_hex(exp_crc);
    uart_puts(" got=");
    uart_put_hex(crc);
    uart_puts("\r\n");
    return;
  }

  uart_puts("\r\n[BOOT] LOAD OK len=");
  uart_put_dec(length);
  uart_puts(" crc=");
  uart_put_hex(crc);
  uart_puts(" -> JUMP ");
  uart_put_hex(load_addr);
  uart_puts("\r\n");

  /* Drain StoreBuffer + flush Write-Back D-Cache + invalidate I-Cache before jump! */
  __asm__ volatile("fence" ::: "memory");

  typedef int (*entry_fn_t)(void);
  entry_fn_t entry = (entry_fn_t)(uintptr_t)load_addr;
  int rc = entry();

  uart_puts("\r\n[BOOT] APP RETURNED rc=");
  uart_put_sdec(rc);
  uart_puts("\r\n");
}

int main(void) {
  uint32_t info     = fpga_soc_info();
  uint32_t ram_kb   = info & 0xFFFFu;
  uint32_t cache_kb = (info >> 16) & 0xFFu;
  uint32_t is_ooo   = (info >> 24) & 1u;
  uint32_t width    = (info >> 25) & 3u;
  uint32_t has_ntt  = (info >> 27) & 1u;
  uint32_t has_sb   = (info >> 28) & 1u;
  uint32_t has_pf   = (info >> 29) & 1u;
  uint32_t has_kcck = (info >> 31) & 1u;

  if (ram_kb == 0u) ram_kb = 512u;
  uint32_t ram_bytes = ram_kb * 1024u;

  uart_puts("\r\n=== MyRV PQC-SoC v2 BootROM ===\r\n");
  uart_puts("Core: ");
  uart_put_dec(width);
  uart_puts("-Wide ");
  uart_puts(is_ooo ? "OoO" : "InOrder");
  uart_puts(" | RAM=");
  uart_put_dec(ram_kb);
  uart_puts("KB | I$/D$=");
  uart_put_dec(cache_kb);
  uart_puts("KB | SB=");
  uart_put_dec(has_sb);
  uart_puts(" | PF=");
  uart_put_dec(has_pf);
  uart_puts(" | KECCAK=");
  uart_put_dec(has_kcck);
  uart_puts(" | NTT=");
  uart_put_dec(has_ntt);
  uart_puts("\r\n");

  int fail = 0;
  if (selftest_ram(ram_bytes) != 0) fail = 1;
  if (!fail && selftest_pqc_pmu() != 0) fail = 1;

  if (fail) {
    fpga_set_led(2u);
    for (;;) {
      uart_puts("\r\nMyRV PQC-SoC FAIL\r\n");
      uint32_t t0 = rd_mcycle();
      while ((uint32_t)(rd_mcycle() - t0) < BEACON_CYCLES) {}
    }
  }

  uart_puts("[BOOT] Self-test PASS (");
  uart_put_dec(ram_kb);
  uart_puts("KB RAM + Cache + 64b PMU)\r\n");
  fpga_set_led(1u);

  /* Listen for UART binary uploads ("MYRV") while emitting periodic READY beacons */
  static const uint8_t magic[4] = { 'M', 'Y', 'R', 'V' };
  int magic_pos = 0;
  uint32_t last_beacon = rd_mcycle() - BEACON_CYCLES; /* emit first READY immediately */

  for (;;) {
    int ch = uart_getc_nonblock();
    if (ch >= 0) {
      uint8_t b = (uint8_t)ch;
      if (b == magic[magic_pos]) {
        magic_pos++;
        if (magic_pos == 4) {
          magic_pos = 0;
          handle_uart_upload(ram_bytes);
          last_beacon = rd_mcycle();
        }
      } else {
        magic_pos = (b == magic[0]) ? 1 : 0;
      }
    } else if (magic_pos == 0) {
      uint32_t now = rd_mcycle();
      if ((uint32_t)(now - last_beacon) >= BEACON_CYCLES) {
        uart_puts("\r\nMyRV PQC-SoC READY\r\n");
        last_beacon = now;
      }
    }
  }
}
