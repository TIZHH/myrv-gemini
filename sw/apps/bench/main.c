#include "../../common/runtime.h"

/* ============================================================
 * Microarchitecture Benchmark Suite for MyRV-Gemini
 *
 * Kernels:
 *   1. 12x12 Integer Matrix Multiply (RV32M mul + nested loops + loads/stores)
 *   2. QuickSort on 96 elements (branch-heavy + recursion/RAS!)
 *   3. CRC32 + Division Mix (loop branches + bit ops + RV32M div/rem)
 * ============================================================ */

static uint32_t lcg_state = 0x12345678u;
static uint32_t next_rand(void) {
  lcg_state = lcg_state * 1664525u + 1013904223u;
  return lcg_state;
}

/* Kernel 1: 12x12 Matrix Multiply */
#define MAT_N 12
static int32_t matA[MAT_N][MAT_N];
static int32_t matB[MAT_N][MAT_N];
static int32_t matC[MAT_N][MAT_N];

static uint32_t bench_matmul(void) {
  for (int i = 0; i < MAT_N; ++i) {
    for (int j = 0; j < MAT_N; ++j) {
      matA[i][j] = (int32_t)((i * 7 + j * 3 - 25));
      matB[i][j] = (int32_t)((i * 5 - j * 11 + 17));
    }
  }
  for (int i = 0; i < MAT_N; ++i) {
    for (int j = 0; j < MAT_N; ++j) {
      int32_t sum = 0;
      for (int k = 0; k < MAT_N; ++k) {
        sum += matA[i][k] * matB[k][j];
      }
      matC[i][j] = sum;
    }
  }
  uint32_t checksum = 0;
  for (int i = 0; i < MAT_N; ++i) {
    for (int j = 0; j < MAT_N; ++j) {
      checksum = (checksum * 33u) ^ (uint32_t)matC[i][j];
    }
  }
  return checksum;
}

/* Kernel 2: Recursive QuickSort (exercises branches + call/ret RAS + D-Cache) */
#define SORT_N 96
static int32_t sort_arr[SORT_N];

static void quicksort(int32_t* a, int lo, int hi) {
  if (lo >= hi) return;
  int32_t pivot = a[(lo + hi) >> 1];
  int i = lo, j = hi;
  while (i <= j) {
    while (a[i] < pivot) i++;
    while (a[j] > pivot) j--;
    if (i <= j) {
      int32_t tmp = a[i];
      a[i] = a[j];
      a[j] = tmp;
      i++;
      j--;
    }
  }
  if (lo < j) quicksort(a, lo, j);
  if (i < hi) quicksort(a, i, hi);
}

static int bench_qsort(void) {
  for (int i = 0; i < SORT_N; ++i) {
    sort_arr[i] = (int32_t)(next_rand() & 0xFFFFu) - 32768;
  }
  quicksort(sort_arr, 0, SORT_N - 1);
  for (int i = 0; i < SORT_N - 1; ++i) {
    if (sort_arr[i] > sort_arr[i + 1]) return 0;
  }
  return 1;
}

/* Kernel 3: Bitwise CRC32 + RV32M div/rem mix */
static uint32_t bench_crc_div(void) {
  uint32_t crc = 0xFFFFFFFFu;
  for (uint32_t i = 0; i < 64; ++i) {
    uint32_t byte = (i * 37u + 13u) & 0xFFu;
    crc ^= byte;
    for (int b = 0; b < 8; ++b) {
      if (crc & 1u) {
        crc = (crc >> 1) ^ 0xEDB88320u;
      } else {
        crc >>= 1;
      }
    }
  }
  uint32_t acc = 0;
  for (uint32_t d = 3; d < 25; ++d) {
    acc += (crc / d) ^ (crc % d);
  }
  return (~crc) ^ acc;
}

static void print_pmu_report(
    uint32_t cyc, uint32_t inst,
    uint32_t br, uint32_t mispred,
    uint32_t lu_stall, uint32_t mdu_stall, uint32_t mem_stall,
    uint32_t ic_miss, uint32_t dc_miss) {
  uint32_t ipc_x1000 = (cyc > 0) ? (inst * 1000u) / cyc : 0;
  uint32_t bp_acc_x10 = (br > 0) ? ((br - mispred) * 1000u) / br : 1000;

  uart_puts("================ MyRV PMU Report ================\n");
  uart_puts("  Cycles          : "); uart_put_dec(cyc); uart_puts("\n");
  uart_puts("  Instructions    : "); uart_put_dec(inst); uart_puts("\n");
  uart_puts("  IPC (x1000)     : "); uart_put_dec(ipc_x1000); uart_puts("\n");
  uart_puts("  Branches/Jumps  : "); uart_put_dec(br); uart_puts("\n");
  uart_puts("  Mispredictions  : "); uart_put_dec(mispred);
  uart_puts(" (acc="); uart_put_dec(bp_acc_x10 / 10u); uart_putc('.');
  uart_put_dec(bp_acc_x10 % 10u); uart_puts("%)\n");
  uart_puts("  Load-Use Stalls : "); uart_put_dec(lu_stall); uart_puts("\n");
  uart_puts("  MDU Stalls      : "); uart_put_dec(mdu_stall); uart_puts("\n");
  uart_puts("  Mem/Cache Stalls: "); uart_put_dec(mem_stall); uart_puts("\n");
  uart_puts("  ICache Misses   : "); uart_put_dec(ic_miss); uart_puts("\n");
  uart_puts("  DCache Misses   : "); uart_put_dec(dc_miss); uart_puts("\n");
  uart_puts("=================================================\n");
}

int main(void) {
  uint32_t c0 = rd_mcycle();
  uint32_t i0 = rd_minstret();
  uint32_t b0 = rd_mhpm3();
  uint32_t m0 = rd_mhpm4();
  uint32_t l0 = rd_mhpm5();
  uint32_t u0 = rd_mhpm6();
  uint32_t s0 = rd_mhpm7();
  uint32_t ic0 = rd_mhpm8();
  uint32_t dc0 = rd_mhpm9();

  uint32_t mm_chk  = bench_matmul();
  int      qs_ok   = bench_qsort();
  uint32_t crc_chk = bench_crc_div();

  uint32_t c1 = rd_mcycle();
  uint32_t i1 = rd_minstret();
  uint32_t b1 = rd_mhpm3();
  uint32_t m1 = rd_mhpm4();
  uint32_t l1 = rd_mhpm5();
  uint32_t u1 = rd_mhpm6();
  uint32_t s1 = rd_mhpm7();
  uint32_t ic1 = rd_mhpm8();
  uint32_t dc1 = rd_mhpm9();

  uart_puts("[bench] matmul_chk="); uart_put_hex(mm_chk);
  uart_puts(" qsort="); uart_put_dec((uint32_t)qs_ok);
  uart_puts(" crc_chk="); uart_put_hex(crc_chk);
  uart_puts("\n");

  print_pmu_report(c1 - c0, i1 - i0, b1 - b0, m1 - m0,
                   l1 - l0, u1 - u0, s1 - s0, ic1 - ic0, dc1 - dc0);

  if (!qs_ok) return 1;
  if (mm_chk != 0xcf93c2a0u) return 2;
  if (crc_chk != 0x0450ecf4u) return 3;
  return 0;
}
