#include "../../common/runtime.h"

/* ============================================================
 * Cache Associativity Conflict-Miss Microbenchmark
 *
 * Two arrays spaced exactly 1024 bytes apart (1 KB):
 *   - On a 1 KB Direct-Mapped D-Cache (64 sets x 1 way x 16B),
 *     arr_a[i] and arr_b[i] map to the EXACT SAME set -> conflict thrashing!
 *   - On a 1 KB 2-Way Set-Associative D-Cache (32 sets x 2 ways x 16B),
 *     both lines coexist simultaneously in the two ways -> near-zero misses!
 * ============================================================ */

static volatile uint32_t buf[512] __attribute__((aligned(1024)));

int main(void) {
  volatile uint32_t* arr_a = &buf[0];    /* offset 0x000 */
  volatile uint32_t* arr_b = &buf[256];  /* offset 0x400 = +1024 bytes! */

  /* Initialize arrays */
  for (uint32_t i = 0; i < 64; ++i) {
    arr_a[i] = i * 3u + 1u;
    arr_b[i] = i * 5u + 7u;
  }

  uint32_t c0  = rd_mcycle();
  uint32_t i0  = rd_minstret();
  uint32_t s0  = rd_mhpm7();
  uint32_t ic0 = rd_mhpm8();
  uint32_t dc0 = rd_mhpm9();

  uint32_t acc = 0;
  for (int rep = 0; rep < 8; ++rep) {
    for (int i = 0; i < 64; ++i) {
      uint32_t a = arr_a[i];
      uint32_t b = arr_b[i];
      acc += a + b;
      arr_a[i] = a + 1u;
      arr_b[i] = b + 2u;
    }
  }

  uint32_t c1  = rd_mcycle();
  uint32_t i1  = rd_minstret();
  uint32_t s1  = rd_mhpm7();
  uint32_t ic1 = rd_mhpm8();
  uint32_t dc1 = rd_mhpm9();

  uint32_t cyc  = c1 - c0;
  uint32_t inst = i1 - i0;
  uint32_t ipc  = (cyc > 0) ? (inst * 1000u) / cyc : 0;

  uart_puts("[cache_bench] acc="); uart_put_hex(acc); uart_puts("\n");
  uart_puts("  Cycles          : "); uart_put_dec(cyc); uart_puts("\n");
  uart_puts("  Instructions    : "); uart_put_dec(inst); uart_puts("\n");
  uart_puts("  IPC (x1000)     : "); uart_put_dec(ipc); uart_puts("\n");
  uart_puts("  Mem/Cache Stalls: "); uart_put_dec(s1 - s0); uart_puts("\n");
  uart_puts("  ICache Misses   : "); uart_put_dec(ic1 - ic0); uart_puts("\n");
  uart_puts("  DCache Misses   : "); uart_put_dec(dc1 - dc0); uart_puts("\n");

  /* Expected closed-form sum:
   * rep=0: sum_{i=0..63} (8i + 8) = 8*(63*64/2) + 8*64 = 16640
   * each rep adds 3*64 = 192 per pass -> sum_{r=0..7} (16640 + 192*r) = 138496 = 0x21d00
   */
  if (acc != 138496u) return 1;
  return 0;
}
