#ifndef MYRV_DSA_FAST_RV32_H
#define MYRV_DSA_FAST_RV32_H

#include <stddef.h>
#include <stdint.h>
#include "keccak_drv.h"
#include "ntt_drv.h"
#include "pqc_prof.h"

/* =========================================================================
 * Zero-RTL-Change RV32IM Optimizations for ML-DSA (44 / 65 / 87, FIPS 204):
 *   1. On-the-fly Matrix A sampling (eliminates 16-56 KB stack mat[K] & D$ thrash!)
 *   2. Triple-overlap CPU + KeccakSampler + NttAccel resident-slot pipelines
 *      (Slots 0..L-1 hold s1hat / y_ntt / z_ntt; Slot 7 holds cp; Slots 8..9 scratch/acc)
 *   3. Fused on-chip PWM1/PMAC1 + INTT_SCALE + ADDSUB (eliminates reduce/caddq/add/sub)
 *   4. Per-polynomial early rejection in Sign (z, w0, h, make_hint fused straight from NTT SRAM!)
 *   5. Fast register-accumulated bit-pack/unpack & fast public use_hint (skips a0 when hint==0!)
 *   6. Zero-malloc streaming direct-MMIO SHAKE256 for mu, c_tilde, and poly_challenge
 * ========================================================================= */

#define DSA_Q       8380417
#define DSA_Q_HALF  4190208
#define DSA_D       13

/* Center canonical x in [0, Q-1] into [-(Q-1)/2, (Q-1)/2] (branchless, 2 insns!) */
static inline int32_t dsa_center_q(int32_t x) {
  return x - (((DSA_Q_HALF - x) >> 31) & DSA_Q);
}

static inline int32_t dsa_decompose_g88(int32_t *a0, int32_t a) {
  int32_t a1 = (a + 127) >> 7;
  a1 = (a1 * 11275 + (1 << 23)) >> 24;
  a1 ^= ((43 - a1) >> 31) & a1;
  int32_t r0 = a - a1 * (2 * 95232);
  r0 -= ((DSA_Q_HALF - r0) >> 31) & DSA_Q;
  *a0 = r0;
  return a1;
}

static inline int32_t dsa_decompose_g32(int32_t *a0, int32_t a) {
  int32_t a1 = (a + 127) >> 7;
  a1 = (a1 * 1025 + (1 << 21)) >> 22;
  a1 &= 15;
  int32_t r0 = a - a1 * (2 * 261888);
  r0 -= ((DSA_Q_HALF - r0) >> 31) & DSA_Q;
  *a0 = r0;
  return a1;
}

/* Public Verify fast use_hint: skips a0 calculation on the ~96% zero-hint coefficients! */
static inline int32_t dsa_use_hint_fast(int32_t a, uint32_t hint, int gamma2_is_g32) {
  if (!gamma2_is_g32) {
    int32_t a1 = (a + 127) >> 7;
    a1 = (a1 * 11275 + (1 << 23)) >> 24;
    a1 ^= ((43 - a1) >> 31) & a1;
    if (hint == 0u) return a1;
    int32_t a0 = a - a1 * (2 * 95232);
    a0 -= ((DSA_Q_HALF - a0) >> 31) & DSA_Q;
    if (a0 > 0) return (a1 == 43) ? 0 : (a1 + 1);
    return (a1 == 0) ? 43 : (a1 - 1);
  } else {
    int32_t a1 = (a + 127) >> 7;
    a1 = (a1 * 1025 + (1 << 21)) >> 22;
    a1 &= 15;
    if (hint == 0u) return a1;
    int32_t a0 = a - a1 * (2 * 261888);
    a0 -= ((DSA_Q_HALF - a0) >> 31) & DSA_Q;
    if (a0 > 0) return (a1 + 1) & 15;
    return (a1 - 1) & 15;
  }
}

static inline uint32_t dsa_make_hint(int32_t a0, int32_t a1, int32_t gamma2) {
  if (a0 > gamma2 || a0 < -gamma2 || (a0 == -gamma2 && a1 != 0)) {
    return 1u;
  }
  return 0u;
}

/* =========================================================================
 * Register-Accumulated Bit-Pack / Unpack (eliminates aliased memory RMWs!)
 * ========================================================================= */

static inline void dsa_fast_polyeta_pack(uint8_t *r, const int32_t *a, uint32_t eta) {
  if (eta == 2u) {
    for (uint32_t i = 0u; i < 32u; ++i) {
      const int32_t *p = a + (i << 3);
      uint32_t t0 = (uint32_t)(2 - p[0]);
      uint32_t t1 = (uint32_t)(2 - p[1]);
      uint32_t t2 = (uint32_t)(2 - p[2]);
      uint32_t t3 = (uint32_t)(2 - p[3]);
      uint32_t t4 = (uint32_t)(2 - p[4]);
      uint32_t t5 = (uint32_t)(2 - p[5]);
      uint32_t t6 = (uint32_t)(2 - p[6]);
      uint32_t t7 = (uint32_t)(2 - p[7]);
      r[0] = (uint8_t)(t0 | (t1 << 3) | (t2 << 6));
      r[1] = (uint8_t)((t2 >> 2) | (t3 << 1) | (t4 << 4) | (t5 << 7));
      r[2] = (uint8_t)((t5 >> 1) | (t6 << 2) | (t7 << 5));
      r += 3;
    }
  } else {
    for (uint32_t i = 0u; i < 128u; ++i) {
      uint32_t t0 = (uint32_t)(4 - a[2u * i + 0u]);
      uint32_t t1 = (uint32_t)(4 - a[2u * i + 1u]);
      r[i] = (uint8_t)(t0 | (t1 << 4));
    }
  }
}

static inline void dsa_fast_polyeta_unpack(int32_t *r, const uint8_t *a, uint32_t eta) {
  if (eta == 2u) {
    for (uint32_t i = 0u; i < 32u; ++i) {
      uint32_t a0 = a[0], a1 = a[1], a2 = a[2];
      a += 3;
      int32_t *dst = r + (i << 3);
      dst[0] = 2 - (int32_t)(a0 & 7u);
      dst[1] = 2 - (int32_t)((a0 >> 3) & 7u);
      dst[2] = 2 - (int32_t)(((a0 >> 6) | (a1 << 2)) & 7u);
      dst[3] = 2 - (int32_t)((a1 >> 1) & 7u);
      dst[4] = 2 - (int32_t)((a1 >> 4) & 7u);
      dst[5] = 2 - (int32_t)(((a1 >> 7) | (a2 << 1)) & 7u);
      dst[6] = 2 - (int32_t)((a2 >> 2) & 7u);
      dst[7] = 2 - (int32_t)((a2 >> 5) & 7u);
    }
  } else {
    for (uint32_t i = 0u; i < 128u; ++i) {
      uint32_t b = a[i];
      r[2u * i + 0u] = 4 - (int32_t)(b & 15u);
      r[2u * i + 1u] = 4 - (int32_t)(b >> 4);
    }
  }
}

/* Unpack t1 directly shifted left by D=13 (fuses polyt1_unpack + poly_shiftl!) */
static inline void dsa_fast_polyt1_unpack_shiftl(int32_t *r, const uint8_t *a) {
  for (uint32_t i = 0u; i < 64u; ++i) {
    uint32_t a0 = a[0], a1 = a[1], a2 = a[2], a3 = a[3], a4 = a[4];
    a += 5;
    int32_t *dst = r + (i << 2);
    dst[0] = (int32_t)(((a0) | (a1 << 8)) & 0x3FFu) << DSA_D;
    dst[1] = (int32_t)(((a1 >> 2) | (a2 << 6)) & 0x3FFu) << DSA_D;
    dst[2] = (int32_t)(((a2 >> 4) | (a3 << 4)) & 0x3FFu) << DSA_D;
    dst[3] = (int32_t)(((a3 >> 6) | (a4 << 2)) & 0x3FFu) << DSA_D;
  }
}

static inline void dsa_fast_polyt0_unpack(int32_t *r, const uint8_t *a) {
  for (uint32_t i = 0u; i < 32u; ++i) {
    uint32_t b0 = a[0], b1 = a[1], b2 = a[2], b3 = a[3], b4 = a[4];
    uint32_t b5 = a[5], b6 = a[6], b7 = a[7], b8 = a[8], b9 = a[9];
    uint32_t b10 = a[10], b11 = a[11], b12 = a[12];
    a += 13;
    int32_t *dst = r + (i << 3);
    dst[0] = 4096 - (int32_t)((b0 | (b1 << 8)) & 0x1FFFu);
    dst[1] = 4096 - (int32_t)(((b1 >> 5) | (b2 << 3) | (b3 << 11)) & 0x1FFFu);
    dst[2] = 4096 - (int32_t)(((b3 >> 2) | (b4 << 6)) & 0x1FFFu);
    dst[3] = 4096 - (int32_t)(((b4 >> 7) | (b5 << 1) | (b6 << 9)) & 0x1FFFu);
    dst[4] = 4096 - (int32_t)(((b6 >> 4) | (b7 << 4) | (b8 << 12)) & 0x1FFFu);
    dst[5] = 4096 - (int32_t)(((b8 >> 1) | (b9 << 7)) & 0x1FFFu);
    dst[6] = 4096 - (int32_t)(((b9 >> 6) | (b10 << 2) | (b11 << 10)) & 0x1FFFu);
    dst[7] = 4096 - (int32_t)(((b11 >> 3) | (b12 << 5)) & 0x1FFFu);
  }
}

static inline void dsa_fast_polyz_pack(uint8_t *r, const int32_t *a, uint32_t gamma1) {
  if (gamma1 == (1u << 17)) {
    for (uint32_t i = 0u; i < 64u; ++i) {
      const int32_t *p = a + (i << 2);
      uint32_t t0 = (uint32_t)((1 << 17) - p[0]);
      uint32_t t1 = (uint32_t)((1 << 17) - p[1]);
      uint32_t t2 = (uint32_t)((1 << 17) - p[2]);
      uint32_t t3 = (uint32_t)((1 << 17) - p[3]);
      r[0] = (uint8_t)t0;
      r[1] = (uint8_t)(t0 >> 8);
      r[2] = (uint8_t)((t0 >> 16) | (t1 << 2));
      r[3] = (uint8_t)(t1 >> 6);
      r[4] = (uint8_t)((t1 >> 14) | (t2 << 4));
      r[5] = (uint8_t)(t2 >> 4);
      r[6] = (uint8_t)((t2 >> 12) | (t3 << 6));
      r[7] = (uint8_t)(t3 >> 2);
      r[8] = (uint8_t)(t3 >> 10);
      r += 9;
    }
  } else {
    for (uint32_t i = 0u; i < 128u; ++i) {
      uint32_t t0 = (uint32_t)((1 << 19) - a[2u * i + 0u]);
      uint32_t t1 = (uint32_t)((1 << 19) - a[2u * i + 1u]);
      r[0] = (uint8_t)t0;
      r[1] = (uint8_t)(t0 >> 8);
      r[2] = (uint8_t)((t0 >> 16) | (t1 << 4));
      r[3] = (uint8_t)(t1 >> 4);
      r[4] = (uint8_t)(t1 >> 12);
      r += 5;
    }
  }
}

/* Fused polyz_unpack + chknorm: returns 1 if norm >= bound, else 0! */
static inline int dsa_fast_polyz_unpack_chk(int32_t *r, const uint8_t *a,
                                            uint32_t gamma1, int32_t bound) {
  if (gamma1 == (1u << 17)) {
    for (uint32_t i = 0u; i < 64u; ++i) {
      uint32_t b0 = a[0], b1 = a[1], b2 = a[2], b3 = a[3], b4 = a[4];
      uint32_t b5 = a[5], b6 = a[6], b7 = a[7], b8 = a[8];
      a += 9;
      int32_t c0 = (1 << 17) - (int32_t)((b0 | (b1 << 8) | (b2 << 16)) & 0x3FFFFu);
      int32_t c1 = (1 << 17) - (int32_t)(((b2 >> 2) | (b3 << 6) | (b4 << 14)) & 0x3FFFFu);
      int32_t c2 = (1 << 17) - (int32_t)(((b4 >> 4) | (b5 << 4) | (b6 << 12)) & 0x3FFFFu);
      int32_t c3 = (1 << 17) - (int32_t)(((b6 >> 6) | (b7 << 2) | (b8 << 10)) & 0x3FFFFu);
      int32_t *dst = r + (i << 2);
      dst[0] = c0; dst[1] = c1; dst[2] = c2; dst[3] = c3;
      if ((c0 >= bound || c0 <= -bound) || (c1 >= bound || c1 <= -bound) ||
          (c2 >= bound || c2 <= -bound) || (c3 >= bound || c3 <= -bound)) {
        return 1;
      }
    }
  } else {
    for (uint32_t i = 0u; i < 128u; ++i) {
      uint32_t b0 = a[0], b1 = a[1], b2 = a[2], b3 = a[3], b4 = a[4];
      a += 5;
      int32_t c0 = (1 << 19) - (int32_t)((b0 | (b1 << 8) | (b2 << 16)) & 0xFFFFFu);
      int32_t c1 = (1 << 19) - (int32_t)(((b2 >> 4) | (b3 << 4) | (b4 << 12)) & 0xFFFFFu);
      r[2u * i + 0u] = c0;
      r[2u * i + 1u] = c1;
      if ((c0 >= bound || c0 <= -bound) || (c1 >= bound || c1 <= -bound)) {
        return 1;
      }
    }
  }
  return 0;
}

/* Fused power2round + pack t1 (10b) + pack t0 (13b) directly from NTT Slot 9! */
static inline void dsa_fast_slot_p2r_pack(uint8_t *pk_t1, uint8_t *sk_t0, uint32_t slot) {
  volatile uint32_t *src = NTT_POLY_RAM + (slot << 8);
  for (uint32_t i = 0u; i < 32u; ++i) {
    uint32_t t1[8], t0[8];
    for (uint32_t k = 0u; k < 8u; ++k) {
      int32_t a = (int32_t)src[(i << 3) + k]; /* already canonical [0, Q-1]! */
      int32_t a1 = (a + (1 << (DSA_D - 1)) - 1) >> DSA_D;
      int32_t a0 = a - (a1 << DSA_D);
      t1[k] = (uint32_t)a1;
      t0[k] = (uint32_t)(4096 - a0);
    }
    /* Pack 8 x 10-bit t1 -> 10 bytes */
    pk_t1[0] = (uint8_t)t1[0];
    pk_t1[1] = (uint8_t)((t1[0] >> 8) | (t1[1] << 2));
    pk_t1[2] = (uint8_t)((t1[1] >> 6) | (t1[2] << 4));
    pk_t1[3] = (uint8_t)((t1[2] >> 4) | (t1[3] << 6));
    pk_t1[4] = (uint8_t)(t1[3] >> 2);
    pk_t1[5] = (uint8_t)t1[4];
    pk_t1[6] = (uint8_t)((t1[4] >> 8) | (t1[5] << 2));
    pk_t1[7] = (uint8_t)((t1[5] >> 6) | (t1[6] << 4));
    pk_t1[8] = (uint8_t)((t1[6] >> 4) | (t1[7] << 6));
    pk_t1[9] = (uint8_t)(t1[7] >> 2);
    pk_t1 += 10;

    /* Pack 8 x 13-bit t0 -> 13 bytes */
    sk_t0[ 0] = (uint8_t)t0[0];
    sk_t0[ 1] = (uint8_t)((t0[0] >> 8) | (t0[1] << 5));
    sk_t0[ 2] = (uint8_t)(t0[1] >> 3);
    sk_t0[ 3] = (uint8_t)((t0[1] >> 11) | (t0[2] << 2));
    sk_t0[ 4] = (uint8_t)((t0[2] >> 6) | (t0[3] << 7));
    sk_t0[ 5] = (uint8_t)(t0[3] >> 1);
    sk_t0[ 6] = (uint8_t)((t0[3] >> 9) | (t0[4] << 4));
    sk_t0[ 7] = (uint8_t)(t0[4] >> 4);
    sk_t0[ 8] = (uint8_t)((t0[4] >> 12) | (t0[5] << 1));
    sk_t0[ 9] = (uint8_t)((t0[5] >> 7) | (t0[6] << 6));
    sk_t0[10] = (uint8_t)(t0[6] >> 2);
    sk_t0[11] = (uint8_t)((t0[6] >> 10) | (t0[7] << 3));
    sk_t0[12] = (uint8_t)(t0[7] >> 5);
    sk_t0 += 13;
  }
}

/* Fused decompose + pack w1 directly from canonical [0, Q-1] w_buf (or NTT slot) */
static inline void dsa_fast_decompose_pack_w1(int32_t *w1_out, int32_t *w0_out,
                                              uint8_t *packed_w1, const int32_t *w_in,
                                              int gamma2_is_g32) {
  if (!gamma2_is_g32) {
    /* 6-bit w1 (4 coeffs -> 3 bytes, 192 bytes) */
    for (uint32_t i = 0u; i < 64u; ++i) {
      uint32_t base = i << 2;
      int32_t a0_0, a0_1, a0_2, a0_3;
      int32_t a1_0 = dsa_decompose_g88(&a0_0, w_in[base + 0u]);
      int32_t a1_1 = dsa_decompose_g88(&a0_1, w_in[base + 1u]);
      int32_t a1_2 = dsa_decompose_g88(&a0_2, w_in[base + 2u]);
      int32_t a1_3 = dsa_decompose_g88(&a0_3, w_in[base + 3u]);
      w1_out[base + 0u] = a1_0; w0_out[base + 0u] = a0_0;
      w1_out[base + 1u] = a1_1; w0_out[base + 1u] = a0_1;
      w1_out[base + 2u] = a1_2; w0_out[base + 2u] = a0_2;
      w1_out[base + 3u] = a1_3; w0_out[base + 3u] = a0_3;
      packed_w1[0] = (uint8_t)(a1_0 | (a1_1 << 6));
      packed_w1[1] = (uint8_t)((a1_1 >> 2) | (a1_2 << 4));
      packed_w1[2] = (uint8_t)((a1_2 >> 4) | (a1_3 << 2));
      packed_w1 += 3;
    }
  } else {
    /* 4-bit w1 (2 coeffs -> 1 byte, 128 bytes) */
    for (uint32_t i = 0u; i < 128u; ++i) {
      uint32_t base = i << 1;
      int32_t a0_0, a0_1;
      int32_t a1_0 = dsa_decompose_g32(&a0_0, w_in[base + 0u]);
      int32_t a1_1 = dsa_decompose_g32(&a0_1, w_in[base + 1u]);
      w1_out[base + 0u] = a1_0; w0_out[base + 0u] = a0_0;
      w1_out[base + 1u] = a1_1; w0_out[base + 1u] = a0_1;
      packed_w1[i] = (uint8_t)(a1_0 | (a1_1 << 4));
    }
  }
}

/* Fused Verify: read NTT Slot 9 -> fast use_hint -> pack w1 into buf! (ZERO w1 RAM!) */
static inline void dsa_fast_slot_use_hint_pack(uint8_t *packed_w1, uint32_t slot,
                                               const uint8_t h_bits[256], int gamma2_is_g32) {
  volatile uint32_t *src = NTT_POLY_RAM + (slot << 8);
  if (!gamma2_is_g32) {
    for (uint32_t i = 0u; i < 64u; ++i) {
      uint32_t base = i << 2;
      int32_t r0 = dsa_use_hint_fast((int32_t)src[base + 0u], h_bits[base + 0u], 0);
      int32_t r1 = dsa_use_hint_fast((int32_t)src[base + 1u], h_bits[base + 1u], 0);
      int32_t r2 = dsa_use_hint_fast((int32_t)src[base + 2u], h_bits[base + 2u], 0);
      int32_t r3 = dsa_use_hint_fast((int32_t)src[base + 3u], h_bits[base + 3u], 0);
      packed_w1[0] = (uint8_t)(r0 | (r1 << 6));
      packed_w1[1] = (uint8_t)((r1 >> 2) | (r2 << 4));
      packed_w1[2] = (uint8_t)((r2 >> 4) | (r3 << 2));
      packed_w1 += 3;
    }
  } else {
    for (uint32_t i = 0u; i < 128u; ++i) {
      uint32_t base = i << 1;
      int32_t r0 = dsa_use_hint_fast((int32_t)src[base + 0u], h_bits[base + 0u], 1);
      int32_t r1 = dsa_use_hint_fast((int32_t)src[base + 1u], h_bits[base + 1u], 1);
      packed_w1[i] = (uint8_t)(r0 | (r1 << 4));
    }
  }
}

/* Zero-malloc hardware SHAKE256 poly_challenge -> writes directly into c[256] */
static inline void dsa_fast_poly_challenge(int32_t c[256], const uint8_t *seed,
                                           uint32_t ctilde_bytes, uint32_t tau) {
  uint8_t buf[136] __attribute__((aligned(4)));
  uint32_t pos = 0u;
  keccak_hw_clear();
  keccak_hw_stream_absorb(seed, ctilde_bytes, &pos, 136u);
  KECCAK_XOR_REG[pos >> 2] = 0x1Fu << ((pos & 3u) << 3);
  KECCAK_XOR_REG[33] = 0x80000000u;
  keccak_hw_start();
  keccak_hw_read_state_bytes(buf, 136u);

  uint64_t signs = 0ULL;
  for (uint32_t i = 0u; i < 8u; ++i) {
    signs |= (uint64_t)buf[i] << (i << 3);
  }
  uint32_t bpos = 8u;
  for (uint32_t i = 0u; i < 256u; ++i) {
    c[i] = 0;
  }
  for (uint32_t i = 256u - tau; i < 256u; ++i) {
    uint32_t b;
    do {
      if (bpos >= 136u) {
        keccak_hw_start();
        keccak_hw_read_state_bytes(buf, 136u);
        bpos = 0u;
      }
      b = buf[bpos++];
    } while (b > i);
    c[i] = c[b];
    c[b] = 1 - 2 * (int32_t)(signs & 1ULL);
    signs >>= 1;
  }
}

/* =========================================================================
 * 1. Triple-Overlapped On-The-Fly Fused ML-DSA KeyGen
 *    Zero mat[K] RAM! Zero t1[K]/t0[K] RAM! All s1/s2/t1/t0 packing overlapped!
 * ========================================================================= */
static inline void dsa_fast_keypair(uint8_t *pk, uint8_t *sk,
                                    uint32_t k_len, uint32_t l_len, uint32_t eta,
                                    uint32_t eta_packed, uint32_t pk_bytes,
                                    const int32_t zetas[256],
                                    int (*rng_fn)(uint8_t *, size_t)) {
  uint8_t seedbuf[128] __attribute__((aligned(4)));
  int32_t tmp[256]     __attribute__((aligned(4)));
  const uint8_t *rho      = seedbuf;
  const uint8_t *rhoprime = seedbuf + 32;
  const uint8_t *key      = seedbuf + 96;

  rng_fn(seedbuf, 32u);
  seedbuf[32] = (uint8_t)k_len;
  seedbuf[33] = (uint8_t)l_len;
  {
    PQC_PROF_KECCAK_ENTER();
    keccak_hw_oneshot(seedbuf, 128u, seedbuf, 34u, 136u, 0x1Fu);
    PQC_PROF_KECCAK_EXIT();
  }

  /* Copy rho -> pk[0..31] and rho, key -> sk[0..63] */
  for (uint32_t i = 0u; i < 32u; ++i) {
    pk[i] = rho[i];
    sk[i] = rho[i];
    sk[32u + i] = key[i];
  }
  uint8_t *sk_s1 = sk + 128u;
  uint8_t *sk_s2 = sk_s1 + l_len * eta_packed;
  uint8_t *sk_t0 = sk_s2 + k_len * eta_packed;
  uint8_t *pk_t1 = pk + 32u;

  /* Start s1[0] async while ensuring NTT DSA profile */
  keccak_hw_start_dsa_eta(rhoprime, 0u, eta);
  ntt_hw_ensure_dsa(zetas);

  /* Sample s1[0..L-1] -> resident Slots 0..L-1 (in-place NTT) & overlap polyeta_pack! */
  for (uint32_t j = 0u; j < l_len; ++j) {
    ntt_hw_dsa_load_from_keccak_tee(j, tmp, KECCAK_SAMP_OUT_REG);
    if (j + 1u < l_len) {
      keccak_hw_start_dsa_eta(rhoprime, (uint16_t)(j + 1u), eta);
    } else {
      keccak_hw_start_dsa_uniform(rho, 0u); /* mat[0][0] */
    }
    ntt_hw_launch_ntt(j);
    /* Hide polyeta_pack(s1[j]) behind 1100-cycle OP_NTT(j)! */
    dsa_fast_polyeta_pack(sk_s1 + j * eta_packed, tmp, eta);
  }

  /* On-the-fly t1[i] = INTT(sum_j mat[i][j] * s1hat[j]) + s2[i] -> fused power2round + pack! */
  for (uint32_t i = 0u; i < k_len; ++i) {
    for (uint32_t j = 0u; j < l_len; ++j) {
      ntt_hw_dsa_load_from_keccak(8u, KECCAK_SAMP_OUT_REG);
      if (j + 1u < l_len) {
        keccak_hw_start_dsa_uniform(rho, (uint16_t)((i << 8) + (j + 1u)));
      } else {
        keccak_hw_start_dsa_eta(rhoprime, (uint16_t)(l_len + i), eta); /* s2[i] */
      }
      ntt_hw_launch_pwm1(9u, 8u, j, j > 0u);
    }
    ntt_hw_launch_intt_scale(9u, NTT_DSA_SCALE_INTT);
    /* Tee-read s2[i] into RAM tmp AND NTT Slot 8! */
    ntt_hw_dsa_load_from_keccak_tee(8u, tmp, KECCAK_SAMP_OUT_REG);
    if (i + 1u < k_len) {
      keccak_hw_start_dsa_uniform(rho, (uint16_t)((i + 1u) << 8)); /* mat[i+1][0] */
    }
    ntt_hw_launch_add(9u, 9u, 8u);
    /* Hide polyeta_pack(s2[i]) behind 768-cycle OP_ADDSUB! */
    dsa_fast_polyeta_pack(sk_s2 + i * eta_packed, tmp, eta);
    /* Read Slot 9 directly into fused power2round + pack_pk(t1) + pack_sk(t0)! */
    dsa_fast_slot_p2r_pack(pk_t1 + i * 320u, sk_t0 + i * 416u, 9u);
  }

  /* tr = SHAKE256(pk, 64) written directly into sk[64..127]! */
  {
    PQC_PROF_KECCAK_ENTER();
    keccak_hw_oneshot(sk + 64u, 64u, pk, pk_bytes, 136u, 0x1Fu);
    PQC_PROF_KECCAK_EXIT();
  }

#ifdef PQC_PROFILE
  g_prof_ntt_calls += l_len + k_len * 2u;
#endif
}

/* =========================================================================
 * 2. Triple-Overlapped On-The-Fly Fused ML-DSA Sign (with per-poly early reject!)
 *    Zero mat[K] RAM (saves 16-56 KB D$ thrash!), zero h[K] RAM, zero z=y copy!
 * ========================================================================= */
static inline int dsa_fast_sign(uint8_t *sig, size_t *siglen,
                                const uint8_t *m, size_t mlen,
                                const uint8_t *ctx, size_t ctxlen,
                                const uint8_t *sk,
                                uint32_t k_len, uint32_t l_len, uint32_t eta,
                                uint32_t eta_packed, uint32_t tau, int32_t beta,
                                uint32_t gamma1, int32_t gamma2, int gamma2_is_g32,
                                uint32_t omega, uint32_t ctilde_bytes,
                                uint32_t polyw1_bytes, uint32_t polyz_bytes,
                                uint32_t sig_bytes,
                                const int32_t zetas[256],
                                int (*rng_fn)(uint8_t *, size_t)) {
  if (ctxlen > 255u) return -1;

  uint8_t seedbuf[256] __attribute__((aligned(4)));
  int32_t s1[7][256]   __attribute__((aligned(4)));
  int32_t s2[8][256]   __attribute__((aligned(4)));
  int32_t t0[8][256]   __attribute__((aligned(4)));
  int32_t y[7][256]    __attribute__((aligned(4)));
  int32_t z[7][256]    __attribute__((aligned(4)));
  int32_t w1[8][256]   __attribute__((aligned(4)));
  int32_t w0[8][256]   __attribute__((aligned(4)));
  int32_t w_tmp[256]   __attribute__((aligned(4)));
  int32_t cp[256]      __attribute__((aligned(4)));
  uint8_t h_packed[96] __attribute__((aligned(4))); /* OMEGA + K <= 84 */

  uint8_t *rho      = seedbuf;       /* 32 */
  uint8_t *tr       = seedbuf + 32;  /* 64 */
  uint8_t *key      = seedbuf + 96;  /* 32 */
  uint8_t *rnd      = seedbuf + 128; /* 32 */
  uint8_t *mu       = seedbuf + 160; /* 64 */
  uint8_t *rhoprime = seedbuf + 224; /* 64 (actually fits in seedbuf[288]) */
  /* Wait: 224+64 = 288 -> use a separate aligned rhoprime[64]! */
  uint8_t rhoprime_buf[64] __attribute__((aligned(4)));
  rhoprime = rhoprime_buf;

  for (uint32_t i = 0u; i < 32u; ++i) { rho[i] = sk[i]; key[i] = sk[32u + i]; }
  for (uint32_t i = 0u; i < 64u; ++i) { tr[i]  = sk[64u + i]; }

  /* mu = SHAKE256(tr || 0 || ctxlen || ctx || m) via direct-MMIO stream! */
  {
    uint8_t hdr[2] = { 0u, (uint8_t)ctxlen };
    uint32_t pos = 0u;
    PQC_PROF_KECCAK_ENTER();
    keccak_hw_clear();
    keccak_hw_stream_absorb(tr, 64u, &pos, 136u);
    keccak_hw_stream_absorb(hdr, 2u, &pos, 136u);
    if (ctxlen) keccak_hw_stream_absorb(ctx, (uint32_t)ctxlen, &pos, 136u);
    if (mlen)   keccak_hw_stream_absorb(m, (uint32_t)mlen, &pos, 136u);
    keccak_hw_stream_finalize_squeeze(mu, 64u, pos, 136u, 0x1Fu);
    PQC_PROF_KECCAK_EXIT();
  }

  rng_fn(rnd, 32u);
  /* rhoprime = SHAKE256(key || rnd || mu, 64) */
  PQC_PROF_KECCAK_ENTER();
  keccak_hw_oneshot(rhoprime, 64u, key, 128u, 136u, 0x1Fu);
  PQC_PROF_KECCAK_EXIT();

  /* Unpack s1, s2, t0 and NTT them with overlapped unpack + OP_NTT! */
  const uint8_t *sk_s1 = sk + 128u;
  const uint8_t *sk_s2 = sk_s1 + l_len * eta_packed;
  const uint8_t *sk_t0 = sk_s2 + k_len * eta_packed;
  ntt_hw_ensure_dsa(zetas);

  dsa_fast_polyeta_unpack(s1[0], sk_s1, eta);
  for (uint32_t j = 0u; j < l_len; ++j) {
    ntt_hw_dsa_write_slot(8u, s1[j]);
    ntt_hw_launch_ntt(8u);
    if (j + 1u < l_len) dsa_fast_polyeta_unpack(s1[j + 1u], sk_s1 + (j + 1u) * eta_packed, eta);
    else                dsa_fast_polyeta_unpack(s2[0], sk_s2, eta);
    ntt_hw_dsa_read_slot(8u, s1[j]);
  }
  for (uint32_t i = 0u; i < k_len; ++i) {
    ntt_hw_dsa_write_slot(8u, s2[i]);
    ntt_hw_launch_ntt(8u);
    if (i + 1u < k_len) dsa_fast_polyeta_unpack(s2[i + 1u], sk_s2 + (i + 1u) * eta_packed, eta);
    else                dsa_fast_polyt0_unpack(t0[0], sk_t0);
    ntt_hw_dsa_read_slot(8u, s2[i]);
  }
  for (uint32_t i = 0u; i < k_len; ++i) {
    ntt_hw_dsa_write_slot(8u, t0[i]);
    ntt_hw_launch_ntt(8u);
    if (i + 1u < k_len) dsa_fast_polyt0_unpack(t0[i + 1u], sk_t0 + (i + 1u) * 416u);
    ntt_hw_dsa_read_slot(8u, t0[i]);
  }

  uint16_t nonce = 0u;
  int32_t z_bound  = (int32_t)gamma1 - beta;
  int32_t w0_bound = gamma2 - beta;

rej:
  /* 1. Sample y[0..L-1] -> tee into y[j] & resident Slots 0..L-1 (in-place NTT)! */
  keccak_hw_start_dsa_gamma1(rhoprime, (uint16_t)(l_len * nonce), gamma1);
  for (uint32_t j = 0u; j < l_len; ++j) {
    ntt_hw_dsa_load_from_keccak_tee(j, y[j], KECCAK_SAMP_OUT_REG);
    if (j + 1u < l_len) {
      keccak_hw_start_dsa_gamma1(rhoprime, (uint16_t)(l_len * nonce + j + 1u), gamma1);
    } else {
      keccak_hw_start_dsa_uniform(rho, 0u); /* mat[0][0] */
    }
    ntt_hw_launch_ntt(j);
  }
  ++nonce;

  /* 2. On-the-fly w = INTT(mat * y_ntt), overlapped with mat sampling & decompose+pack_w1! */
  for (uint32_t i = 0u; i < k_len; ++i) {
    for (uint32_t j = 0u; j < l_len; ++j) {
      ntt_hw_dsa_load_from_keccak(8u, KECCAK_SAMP_OUT_REG);
      if (j + 1u < l_len) {
        keccak_hw_start_dsa_uniform(rho, (uint16_t)((i << 8) + (j + 1u)));
      } else if (i + 1u < k_len) {
        keccak_hw_start_dsa_uniform(rho, (uint16_t)((i + 1u) << 8));
      }
      ntt_hw_launch_pwm1(9u, 8u, j, j > 0u);
      if (i > 0u && j == 0u) {
        /* Decompose + pack previous row w_tmp into w1[i-1], w0[i-1], sig[] hidden behind PWM1! */
        dsa_fast_decompose_pack_w1(w1[i - 1u], w0[i - 1u],
                                   sig + (i - 1u) * polyw1_bytes, w_tmp, gamma2_is_g32);
      }
    }
    ntt_hw_launch_intt_scale(9u, NTT_DSA_SCALE_INTT);
    ntt_hw_dsa_read_slot(9u, w_tmp);
  }
  dsa_fast_decompose_pack_w1(w1[k_len - 1u], w0[k_len - 1u],
                             sig + (k_len - 1u) * polyw1_bytes, w_tmp, gamma2_is_g32);

  /* 3. Challenge c_tilde = SHAKE256(mu || packed_w1) + poly_challenge -> NTT in Slot 7! */
  {
    uint32_t pos = 0u;
    PQC_PROF_KECCAK_ENTER();
    keccak_hw_clear();
    keccak_hw_stream_absorb(mu, 64u, &pos, 136u);
    keccak_hw_stream_absorb(sig, k_len * polyw1_bytes, &pos, 136u);
    keccak_hw_stream_finalize_squeeze(sig, ctilde_bytes, pos, 136u, 0x1Fu);
    dsa_fast_poly_challenge(cp, sig, ctilde_bytes, tau);
    PQC_PROF_KECCAK_EXIT();
  }
  ntt_hw_dsa_write_slot(7u, cp);
  ntt_hw_launch_ntt(7u);

  /* 4. Fused z[j] = y[j] + INTT(cp * s1[j]) + chknorm with PER-POLY EARLY REJECT! */
  for (uint32_t j = 0u; j < l_len; ++j) {
    ntt_hw_dsa_write_slot(8u, s1[j]);
    ntt_hw_launch_pwm1(9u, 7u, 8u, 0u);
    ntt_hw_launch_intt_scale(9u, NTT_DSA_SCALE_INTT);
    volatile uint32_t *src = NTT_POLY_RAM + (9u << 8);
    int32_t *yj = y[j];
    int32_t *zj = z[j];
    for (uint32_t idx = 0u; idx < 256u; ++idx) {
      int32_t cs = dsa_center_q((int32_t)src[idx]);
      int32_t zv = yj[idx] + cs;
      zj[idx] = zv;
      int32_t t = zv >> 31;
      if ((zv - (t & (zv << 1))) >= z_bound) {
        goto rej;
      }
    }
  }

  /* 5. Fused w0[i] -= INTT(cp * s2[i]) + chknorm with PER-POLY EARLY REJECT! */
  for (uint32_t i = 0u; i < k_len; ++i) {
    ntt_hw_dsa_write_slot(8u, s2[i]);
    ntt_hw_launch_pwm1(9u, 7u, 8u, 0u);
    ntt_hw_launch_intt_scale(9u, NTT_DSA_SCALE_INTT);
    volatile uint32_t *src = NTT_POLY_RAM + (9u << 8);
    int32_t *w0i = w0[i];
    for (uint32_t idx = 0u; idx < 256u; ++idx) {
      int32_t cs = dsa_center_q((int32_t)src[idx]);
      int32_t v  = w0i[idx] - cs;
      w0i[idx] = v;
      int32_t t = v >> 31;
      if ((v - (t & (v << 1))) >= w0_bound) {
        goto rej;
      }
    }
  }

  /* 6. Fused h[i] = INTT(cp * t0[i]) + chknorm(gamma2) + make_hint + pack hint indices! */
  for (uint32_t i = 0u; i < omega + k_len; ++i) h_packed[i] = 0u;
  uint32_t h_cnt = 0u;
  for (uint32_t i = 0u; i < k_len; ++i) {
    ntt_hw_dsa_write_slot(8u, t0[i]);
    ntt_hw_launch_pwm1(9u, 7u, 8u, 0u);
    ntt_hw_launch_intt_scale(9u, NTT_DSA_SCALE_INTT);
    volatile uint32_t *src = NTT_POLY_RAM + (9u << 8);
    int32_t *w0i = w0[i];
    int32_t *w1i = w1[i];
    for (uint32_t idx = 0u; idx < 256u; ++idx) {
      int32_t hv = dsa_center_q((int32_t)src[idx]);
      int32_t t = hv >> 31;
      if ((hv - (t & (hv << 1))) >= gamma2) {
        goto rej;
      }
      if (dsa_make_hint(w0i[idx] + hv, w1i[idx], gamma2)) {
        if (h_cnt >= omega) goto rej;
        h_packed[h_cnt++] = (uint8_t)idx;
      }
    }
    h_packed[omega + i] = (uint8_t)h_cnt;
  }

  /* 7. Pack signature: sig[0..ctilde-1] already holds c_tilde! */
  uint8_t *sig_z = sig + ctilde_bytes;
  for (uint32_t j = 0u; j < l_len; ++j) {
    dsa_fast_polyz_pack(sig_z + j * polyz_bytes, z[j], gamma1);
  }
  uint8_t *sig_h = sig_z + l_len * polyz_bytes;
  for (uint32_t i = 0u; i < omega + k_len; ++i) {
    sig_h[i] = h_packed[i];
  }
  *siglen = sig_bytes;
#ifdef PQC_PROFILE
  g_prof_ntt_calls += l_len + 2u * k_len + (uint32_t)nonce * (l_len + 2u * k_len + 1u);
#endif
  return 0;
}

/* =========================================================================
 * 3. Triple-Overlapped On-The-Fly Fused ML-DSA Verify
 *    Zero mat[K] RAM! Zero z[L] RAM! Zero t1[K] RAM! Zero w1[K] RAM!
 * ========================================================================= */
static inline int dsa_fast_verify(const uint8_t *sig, size_t siglen,
                                  const uint8_t *m, size_t mlen,
                                  const uint8_t *ctx, size_t ctxlen,
                                  const uint8_t *pk,
                                  uint32_t k_len, uint32_t l_len,
                                  uint32_t tau, int32_t beta,
                                  uint32_t gamma1, int gamma2_is_g32,
                                  uint32_t omega, uint32_t ctilde_bytes,
                                  uint32_t polyw1_bytes, uint32_t polyz_bytes,
                                  uint32_t pk_bytes, uint32_t sig_bytes,
                                  const int32_t zetas[256]) {
  if (ctxlen > 255u || siglen != sig_bytes) return -1;

  uint8_t mu[64]       __attribute__((aligned(4)));
  uint8_t c2[64]       __attribute__((aligned(4)));
  uint8_t buf[8 * 192] __attribute__((aligned(4)));
  uint8_t h_bits[8][256];
  int32_t tmp[256]     __attribute__((aligned(4)));

  const uint8_t *rho   = pk;
  const uint8_t *pk_t1 = pk + 32u;
  const uint8_t *sig_c = sig;
  const uint8_t *sig_z = sig + ctilde_bytes;
  const uint8_t *sig_h = sig_z + l_len * polyz_bytes;

  /* 1. Validate & decode hint h into compact 1-byte flags h_bits[K][256] (2 KB vs 8 KB!) */
  {
    uint32_t k = 0u;
    for (uint32_t i = 0u; i < k_len; ++i) {
      for (uint32_t j = 0u; j < 256u; ++j) h_bits[i][j] = 0u;
      uint32_t end = sig_h[omega + i];
      if (end < k || end > omega) return -1;
      for (uint32_t j = k; j < end; ++j) {
        if (j > k && sig_h[j] <= sig_h[j - 1u]) return -1;
        h_bits[i][sig_h[j]] = 1u;
      }
      k = end;
    }
    for (uint32_t j = k; j < omega; ++j) {
      if (sig_h[j] != 0u) return -1;
    }
  }

  /* 2. Unpack z[0..L-1] + chknorm -> resident Slots 0..L-1 (in-place NTT overlapped!) */
  int32_t z_bound = (int32_t)gamma1 - beta;
  ntt_hw_ensure_dsa(zetas);
  if (dsa_fast_polyz_unpack_chk(tmp, sig_z, gamma1, z_bound)) return -1;
  for (uint32_t j = 0u; j < l_len; ++j) {
    ntt_hw_dsa_write_slot(j, tmp);
    ntt_hw_launch_ntt(j);
    if (j + 1u < l_len) {
      if (dsa_fast_polyz_unpack_chk(tmp, sig_z + (j + 1u) * polyz_bytes, gamma1, z_bound)) {
        return -1;
      }
    }
  }

  /* 3. Compute mu = SHAKE256(SHAKE256(pk, 64) || 0 || ctxlen || ctx || m) & poly_challenge(cp) */
  {
    uint8_t hdr[2] = { 0u, (uint8_t)ctxlen };
    uint32_t pos = 0u;
    PQC_PROF_KECCAK_ENTER();
    keccak_hw_oneshot(mu, 64u, pk, pk_bytes, 136u, 0x1Fu);
    keccak_hw_clear();
    keccak_hw_stream_absorb(mu, 64u, &pos, 136u);
    keccak_hw_stream_absorb(hdr, 2u, &pos, 136u);
    if (ctxlen) keccak_hw_stream_absorb(ctx, (uint32_t)ctxlen, &pos, 136u);
    if (mlen)   keccak_hw_stream_absorb(m, (uint32_t)mlen, &pos, 136u);
    keccak_hw_stream_finalize_squeeze(mu, 64u, pos, 136u, 0x1Fu);
    dsa_fast_poly_challenge(tmp, sig_c, ctilde_bytes, tau);
    PQC_PROF_KECCAK_EXIT();
  }
  /* Load cp -> Slot 7, launch NTT(7) while starting mat[0][0] sampling in parallel! */
  ntt_hw_dsa_write_slot(7u, tmp);
  keccak_hw_start_dsa_uniform(rho, 0u);
  ntt_hw_launch_ntt(7u);

  /* 4. On-the-fly w1[i] = INTT(sum_j mat[i][j]*z[j] - cp*(t1[i]<<D)) -> fused use_hint+pack! */
  for (uint32_t i = 0u; i < k_len; ++i) {
    for (uint32_t j = 0u; j < l_len; ++j) {
      ntt_hw_dsa_load_from_keccak(8u, KECCAK_SAMP_OUT_REG);
      if (j + 1u < l_len) {
        keccak_hw_start_dsa_uniform(rho, (uint16_t)((i << 8) + (j + 1u)));
      } else if (i + 1u < k_len) {
        keccak_hw_start_dsa_uniform(rho, (uint16_t)((i + 1u) << 8));
      }
      ntt_hw_launch_pwm1(9u, 8u, j, j > 0u);
      if (j == 0u) {
        /* Unpack t1[i] << D hidden behind row i's first PWM1! */
        dsa_fast_polyt1_unpack_shiftl(tmp, pk_t1 + i * 320u);
      }
    }
    /* Compute cp * NTT(t1[i] << D) in Slot 8, subtract from Slot 9, INTT+scale on-chip! */
    ntt_hw_dsa_write_slot(8u, tmp);
    ntt_hw_launch_ntt(8u);
    ntt_hw_launch_pwm1(8u, 7u, 8u, 0u);
    ntt_hw_launch_sub(9u, 9u, 8u);
    ntt_hw_launch_intt_scale(9u, NTT_DSA_SCALE_INTT);
    /* Fused fast use_hint + polyw1_pack straight from Slot 9! */
    dsa_fast_slot_use_hint_pack(buf + i * polyw1_bytes, 9u, h_bits[i], gamma2_is_g32);
  }

  /* 5. Recompute c2 = SHAKE256(mu || packed_w1) and compare with sig_c */
  {
    uint32_t pos = 0u;
    PQC_PROF_KECCAK_ENTER();
    keccak_hw_clear();
    keccak_hw_stream_absorb(mu, 64u, &pos, 136u);
    keccak_hw_stream_absorb(buf, k_len * polyw1_bytes, &pos, 136u);
    keccak_hw_stream_finalize_squeeze(c2, ctilde_bytes, pos, 136u, 0x1Fu);
    PQC_PROF_KECCAK_EXIT();
  }
  for (uint32_t i = 0u; i < ctilde_bytes; ++i) {
    if (sig_c[i] != c2[i]) return -1;
  }

#ifdef PQC_PROFILE
  g_prof_ntt_calls += l_len + 1u + k_len * 3u;
#endif
  return 0;
}

#endif
