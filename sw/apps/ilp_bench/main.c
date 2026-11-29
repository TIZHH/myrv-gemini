#include "../../common/runtime.h"

/* ============================================================
 * High-ILP Superscalar Microbenchmark (4 Independent ALU Chains)
 *
 * Designed to measure peak Instruction-Level Parallelism (ILP):
 *   - On a 1-wide scalar pipeline, IPC is strictly bounded <= 1.000.
 *   - On our 2-wide asymmetric superscalar core (DualIssueCore),
 *     independent ALU operations pair across Pipe 0 + Pipe 1 to break IPC > 1.0!
 * ============================================================ */

int main(void) {
  uint32_t a = 0x13579bdfu;
  uint32_t b = 0x2468ace0u;
  uint32_t c = 0xfedcba98u;
  uint32_t d = 0x01234567u;

  uint32_t cyc0  = rd_mcycle();
  uint32_t inst0 = rd_minstret();

  for (int i = 0; i < 400; ++i) {
    /* Four independent dependency chains -> rich ILP for 2-wide ALU pairing */
    a = (a ^ (a << 7)) + 0x9e3779b9u;
    b = (b ^ (b >> 5)) + 0x7f4a7c15u;
    c = (c ^ (c << 3)) + 0x6a09e667u;
    d = (d ^ (d >> 9)) + 0xbb67ae85u;

    a = (a ^ (a >> 11)) + b;
    c = (c ^ (c << 13)) + d;
    b = (b ^ (b << 5))  + 17u;
    d = (d ^ (d >> 7))  + 31u;
  }

  uint32_t cyc1  = rd_mcycle();
  uint32_t inst1 = rd_minstret();

  uint32_t cyc  = cyc1 - cyc0;
  uint32_t inst = inst1 - inst0;
  uint32_t ipc  = (cyc > 0) ? (inst * 1000u) / cyc : 0;
  uint32_t chk  = a ^ b ^ c ^ d;

  uart_puts("[ilp_bench] chk="); uart_put_hex(chk); uart_puts("\n");
  uart_puts("  Cycles          : "); uart_put_dec(cyc); uart_puts("\n");
  uart_puts("  Instructions    : "); uart_put_dec(inst); uart_puts("\n");
  uart_puts("  IPC (x1000)     : "); uart_put_dec(ipc); uart_puts("\n");

  if (chk != 0x9461a275u) return 1;
  return 0;
}
