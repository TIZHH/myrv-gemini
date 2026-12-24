#ifndef MYRV_KECCAK_DRV_H
#define MYRV_KECCAK_DRV_H

#include <stdint.h>

/* MMIO base for on-chip Keccak-f[1600] hardware accelerator (MyRvSocTop.scala) */
#define KECCAK_BASE        0x10010000u
#define KECCAK_STATE_REG   ((volatile uint32_t *)(KECCAK_BASE + 0x000u)) /* 50 x 32-bit LE words */
#define KECCAK_CTRL_REG    ((volatile uint32_t *)(KECCAK_BASE + 0x0D0u)) /* W: bit0=start, bit1=clear; R: bit0=busy */
#define KECCAK_XOR_REG     ((volatile uint32_t *)(KECCAK_BASE + 0x100u)) /* W: state[i] ^= wdata */

static inline void keccak_hw_clear(void) {
  *KECCAK_CTRL_REG = 2u;
}

static inline void keccak_hw_start(void) {
  *KECCAK_CTRL_REG = 1u;
}

static inline void keccak_hw_wait(void) {
  while ((*KECCAK_CTRL_REG) & 1u) {}
}

/**
  * Hardware-accelerated Keccak-f[1600] permutation.
  *
  * Copies 25 x 64-bit lanes (50 x 32-bit LE words) into MMIO state registers,
  * triggers the 24-cycle hardware round engine, and reads back the permuted state.
  * Hardware automatically stalls the first STATE read until round 23 finishes
  * (zero polling loop overhead!).
  */
static inline void keccak_hw_permute(uint64_t state[25]) {
  volatile uint32_t *hw = KECCAK_STATE_REG;
  uint32_t          *s  = (uint32_t *)(void *)state;

  for (int i = 0; i < 50; i += 5) {
    hw[i + 0] = s[i + 0];
    hw[i + 1] = s[i + 1];
    hw[i + 2] = s[i + 2];
    hw[i + 3] = s[i + 3];
    hw[i + 4] = s[i + 4];
  }

  *KECCAK_CTRL_REG = 1u;

  for (int i = 0; i < 50; i += 5) {
    s[i + 0] = hw[i + 0];
    s[i + 1] = hw[i + 1];
    s[i + 2] = hw[i + 2];
    s[i + 3] = hw[i + 3];
    s[i + 4] = hw[i + 4];
  }
}

#endif
