#include <stddef.h>
#include <stdint.h>
#include "randombytes.h"

/* Deterministic xorshift64* DRBG so x86 host and MyRV FPGA produce identical bit-for-bit vectors */
static uint64_t g_rng_state = 0x20261224CAFEBABEULL;

void pqc_rng_seed(uint64_t seed) {
  g_rng_state = seed ? seed : 0x20261224CAFEBABEULL;
}

static uint64_t xorshift64star(void) {
  uint64_t x = g_rng_state;
  x ^= x >> 12;
  x ^= x << 25;
  x ^= x >> 27;
  g_rng_state = x;
  return x * 0x2545F4914F6CDD1DULL;
}

int randombytes(uint8_t *out, size_t outlen) {
  while (outlen > 0) {
    uint64_t v = xorshift64star();
    size_t take = (outlen < 8) ? outlen : 8;
    for (size_t i = 0; i < take; ++i) {
      *out++ = (uint8_t)(v >> (8 * i));
    }
    outlen -= take;
  }
  return 0;
}
