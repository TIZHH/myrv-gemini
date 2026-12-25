#ifndef MYRV_KEM_FAST_RV32_H
#define MYRV_KEM_FAST_RV32_H

#include <stddef.h>
#include <stdint.h>
#include "keccak_drv.h"
#include "ntt_drv.h"
#include "pqc_prof.h"

/* =========================================================================
 * Zero-RTL-Change RV32IM Optimizations for ML-KEM (512 / 768 / 1024):
 *   1. Single-instruction `mulhu` compression (replaces 64-bit soft mul)
 *   2. 32-bit packed dual-coeff loads/stores & branchless poly_frommsg/tomsg
 *   3. Word-level constant-time verify() & cmov()
 *   4. On-the-fly matrix A sampling (0 bytes RAM, 0 D$ thrashing)
 *   5. Triple-overlap CPU + KeccakSampler + NttAccel resident-slot pipelines
 *      (eliminates poly_add, poly_sub, poly_reduce, poly_tomont & hides codecs!)
 * ========================================================================= */

static inline uint32_t kem_rv32_mulhu(uint32_t a, uint32_t b) {
  return (uint32_t)(((uint64_t)a * (uint64_t)b) >> 32);
}

static inline uint32_t kem_norm_q(int16_t x) {
  int32_t u = (int32_t)x;
  u += (u >> 31) & 3329;
  return (uint32_t)u;
}

/* d=4 poly_compress (ML-KEM-512 / 768): 256 coeffs -> 128 bytes */
static inline void kem_fast_poly_compress_d4(uint8_t *r, const int16_t *a) {
  const uint32_t *ap = (const uint32_t *)(const void *)a;
  if ((((uintptr_t)a) & 3u) == 0u && (((uintptr_t)r) & 3u) == 0u) {
    uint32_t *rp = (uint32_t *)(void *)r;
    for (uint32_t i = 0u; i < 32u; ++i) {
      uint32_t out = 0u;
      for (uint32_t k = 0u; k < 4u; ++k) {
        uint32_t pair = ap[4u * i + k];
        uint32_t u0 = kem_norm_q((int16_t)(pair & 0xFFFFu));
        uint32_t u1 = kem_norm_q((int16_t)(pair >> 16));
        uint32_t t0 = ((((u0 << 4) + 1665u) * 80635u) >> 28) & 0xFu;
        uint32_t t1 = ((((u1 << 4) + 1665u) * 80635u) >> 28) & 0xFu;
        out |= (t0 | (t1 << 4)) << (k << 3);
      }
      rp[i] = out;
    }
  } else {
    for (uint32_t i = 0u; i < 128u; ++i) {
      uint32_t u0 = kem_norm_q(a[2u * i + 0u]);
      uint32_t u1 = kem_norm_q(a[2u * i + 1u]);
      uint32_t t0 = ((((u0 << 4) + 1665u) * 80635u) >> 28) & 0xFu;
      uint32_t t1 = ((((u1 << 4) + 1665u) * 80635u) >> 28) & 0xFu;
      r[i] = (uint8_t)(t0 | (t1 << 4));
    }
  }
}

/* d=5 poly_compress (ML-KEM-1024): 256 coeffs -> 160 bytes */
static inline void kem_fast_poly_compress_d5(uint8_t *r, const int16_t *a) {
  for (uint32_t i = 0u; i < 32u; ++i) {
    const int16_t *p = a + (i << 3);
    uint32_t t0 = ((((kem_norm_q(p[0]) << 5) + 1664u) * 40318u) >> 27) & 0x1Fu;
    uint32_t t1 = ((((kem_norm_q(p[1]) << 5) + 1664u) * 40318u) >> 27) & 0x1Fu;
    uint32_t t2 = ((((kem_norm_q(p[2]) << 5) + 1664u) * 40318u) >> 27) & 0x1Fu;
    uint32_t t3 = ((((kem_norm_q(p[3]) << 5) + 1664u) * 40318u) >> 27) & 0x1Fu;
    uint32_t t4 = ((((kem_norm_q(p[4]) << 5) + 1664u) * 40318u) >> 27) & 0x1Fu;
    uint32_t t5 = ((((kem_norm_q(p[5]) << 5) + 1664u) * 40318u) >> 27) & 0x1Fu;
    uint32_t t6 = ((((kem_norm_q(p[6]) << 5) + 1664u) * 40318u) >> 27) & 0x1Fu;
    uint32_t t7 = ((((kem_norm_q(p[7]) << 5) + 1664u) * 40318u) >> 27) & 0x1Fu;
    r[0] = (uint8_t)(t0 | (t1 << 5));
    r[1] = (uint8_t)((t1 >> 3) | (t2 << 2) | (t3 << 7));
    r[2] = (uint8_t)((t3 >> 1) | (t4 << 4));
    r[3] = (uint8_t)((t4 >> 4) | (t5 << 1) | (t6 << 6));
    r[4] = (uint8_t)((t6 >> 2) | (t7 << 3));
    r += 5;
  }
}

/* d=4 poly_decompress (ML-KEM-512 / 768): 128 bytes -> 256 coeffs */
static inline void kem_fast_poly_decompress_d4(int16_t *r, const uint8_t *a) {
  if ((((uintptr_t)r) & 3u) == 0u && (((uintptr_t)a) & 3u) == 0u) {
    uint32_t *rp = (uint32_t *)(void *)r;
    const uint32_t *ap = (const uint32_t *)(const void *)a;
    for (uint32_t i = 0u; i < 32u; ++i) {
      uint32_t w = ap[i];
      uint32_t b0 = w & 0xFFu, b1 = (w >> 8) & 0xFFu, b2 = (w >> 16) & 0xFFu, b3 = w >> 24;
      rp[4u * i + 0u] = (((b0 & 15u) * 3329u + 8u) >> 4) | ((((b0 >> 4) * 3329u + 8u) >> 4) << 16);
      rp[4u * i + 1u] = (((b1 & 15u) * 3329u + 8u) >> 4) | ((((b1 >> 4) * 3329u + 8u) >> 4) << 16);
      rp[4u * i + 2u] = (((b2 & 15u) * 3329u + 8u) >> 4) | ((((b2 >> 4) * 3329u + 8u) >> 4) << 16);
      rp[4u * i + 3u] = (((b3 & 15u) * 3329u + 8u) >> 4) | ((((b3 >> 4) * 3329u + 8u) >> 4) << 16);
    }
  } else {
    for (uint32_t i = 0u; i < 128u; ++i) {
      uint32_t b = a[i];
      r[2u * i + 0u] = (int16_t)(((b & 15u) * 3329u + 8u) >> 4);
      r[2u * i + 1u] = (int16_t)(((b >> 4) * 3329u + 8u) >> 4);
    }
  }
}

/* d=5 poly_decompress (ML-KEM-1024): 160 bytes -> 256 coeffs */
static inline void kem_fast_poly_decompress_d5(int16_t *r, const uint8_t *a) {
  uint32_t *rp = (uint32_t *)(void *)r;
  for (uint32_t i = 0u; i < 32u; ++i) {
    uint32_t a0 = a[0], a1 = a[1], a2 = a[2], a3 = a[3], a4 = a[4];
    a += 5;
    uint32_t t0 = (a0) & 31u;
    uint32_t t1 = ((a0 >> 5) | (a1 << 3)) & 31u;
    uint32_t t2 = (a1 >> 2) & 31u;
    uint32_t t3 = ((a1 >> 7) | (a2 << 1)) & 31u;
    uint32_t t4 = ((a2 >> 4) | (a3 << 4)) & 31u;
    uint32_t t5 = (a3 >> 1) & 31u;
    uint32_t t6 = ((a3 >> 6) | (a4 << 2)) & 31u;
    uint32_t t7 = (a4 >> 3) & 31u;
    uint32_t c0 = (t0 * 3329u + 16u) >> 5;
    uint32_t c1 = (t1 * 3329u + 16u) >> 5;
    uint32_t c2 = (t2 * 3329u + 16u) >> 5;
    uint32_t c3 = (t3 * 3329u + 16u) >> 5;
    uint32_t c4 = (t4 * 3329u + 16u) >> 5;
    uint32_t c5 = (t5 * 3329u + 16u) >> 5;
    uint32_t c6 = (t6 * 3329u + 16u) >> 5;
    uint32_t c7 = (t7 * 3329u + 16u) >> 5;
    if ((((uintptr_t)r) & 3u) == 0u) {
      rp[4u * i + 0u] = c0 | (c1 << 16);
      rp[4u * i + 1u] = c2 | (c3 << 16);
      rp[4u * i + 2u] = c4 | (c5 << 16);
      rp[4u * i + 3u] = c6 | (c7 << 16);
    } else {
      r[8u * i + 0u] = (int16_t)c0; r[8u * i + 1u] = (int16_t)c1;
      r[8u * i + 2u] = (int16_t)c2; r[8u * i + 3u] = (int16_t)c3;
      r[8u * i + 4u] = (int16_t)c4; r[8u * i + 5u] = (int16_t)c5;
      r[8u * i + 6u] = (int16_t)c6; r[8u * i + 7u] = (int16_t)c7;
    }
  }
}

/* d=10 single-poly compress (ML-KEM-512 / 768): 256 coeffs -> 320 bytes using single `mulhu`! */
static inline void kem_fast_poly_compress_d10(uint8_t *r, const int16_t *a) {
  if ((((uintptr_t)a) & 3u) == 0u) {
    const uint32_t *ap = (const uint32_t *)(const void *)a;
    for (uint32_t j = 0u; j < 64u; ++j) {
      uint32_t p0 = ap[2u * j + 0u];
      uint32_t p1 = ap[2u * j + 1u];
      uint32_t t0 = kem_rv32_mulhu((kem_norm_q((int16_t)(p0 & 0xFFFFu)) << 10) + 1665u, 1290167u) & 0x3FFu;
      uint32_t t1 = kem_rv32_mulhu((kem_norm_q((int16_t)(p0 >> 16))     << 10) + 1665u, 1290167u) & 0x3FFu;
      uint32_t t2 = kem_rv32_mulhu((kem_norm_q((int16_t)(p1 & 0xFFFFu)) << 10) + 1665u, 1290167u) & 0x3FFu;
      uint32_t t3 = kem_rv32_mulhu((kem_norm_q((int16_t)(p1 >> 16))     << 10) + 1665u, 1290167u) & 0x3FFu;
      r[0] = (uint8_t)(t0);
      r[1] = (uint8_t)((t0 >> 8) | (t1 << 2));
      r[2] = (uint8_t)((t1 >> 6) | (t2 << 4));
      r[3] = (uint8_t)((t2 >> 4) | (t3 << 6));
      r[4] = (uint8_t)(t3 >> 2);
      r += 5;
    }
  } else {
    for (uint32_t j = 0u; j < 64u; ++j) {
      const int16_t *p = a + (j << 2);
      uint32_t t0 = kem_rv32_mulhu((kem_norm_q(p[0]) << 10) + 1665u, 1290167u) & 0x3FFu;
      uint32_t t1 = kem_rv32_mulhu((kem_norm_q(p[1]) << 10) + 1665u, 1290167u) & 0x3FFu;
      uint32_t t2 = kem_rv32_mulhu((kem_norm_q(p[2]) << 10) + 1665u, 1290167u) & 0x3FFu;
      uint32_t t3 = kem_rv32_mulhu((kem_norm_q(p[3]) << 10) + 1665u, 1290167u) & 0x3FFu;
      r[0] = (uint8_t)(t0);
      r[1] = (uint8_t)((t0 >> 8) | (t1 << 2));
      r[2] = (uint8_t)((t1 >> 6) | (t2 << 4));
      r[3] = (uint8_t)((t2 >> 4) | (t3 << 6));
      r[4] = (uint8_t)(t3 >> 2);
      r += 5;
    }
  }
}

/* d=11 single-poly compress (ML-KEM-1024): 256 coeffs -> 352 bytes using single `mulhu`! */
static inline void kem_fast_poly_compress_d11(uint8_t *r, const int16_t *a) {
  for (uint32_t j = 0u; j < 32u; ++j) {
    const int16_t *p = a + (j << 3);
    uint32_t t0 = kem_rv32_mulhu((kem_norm_q(p[0]) << 11) + 1664u, 1290168u) & 0x7FFu;
    uint32_t t1 = kem_rv32_mulhu((kem_norm_q(p[1]) << 11) + 1664u, 1290168u) & 0x7FFu;
    uint32_t t2 = kem_rv32_mulhu((kem_norm_q(p[2]) << 11) + 1664u, 1290168u) & 0x7FFu;
    uint32_t t3 = kem_rv32_mulhu((kem_norm_q(p[3]) << 11) + 1664u, 1290168u) & 0x7FFu;
    uint32_t t4 = kem_rv32_mulhu((kem_norm_q(p[4]) << 11) + 1664u, 1290168u) & 0x7FFu;
    uint32_t t5 = kem_rv32_mulhu((kem_norm_q(p[5]) << 11) + 1664u, 1290168u) & 0x7FFu;
    uint32_t t6 = kem_rv32_mulhu((kem_norm_q(p[6]) << 11) + 1664u, 1290168u) & 0x7FFu;
    uint32_t t7 = kem_rv32_mulhu((kem_norm_q(p[7]) << 11) + 1664u, 1290168u) & 0x7FFu;
    r[ 0] = (uint8_t)(t0);
    r[ 1] = (uint8_t)((t0 >> 8) | (t1 << 3));
    r[ 2] = (uint8_t)((t1 >> 5) | (t2 << 6));
    r[ 3] = (uint8_t)(t2 >> 2);
    r[ 4] = (uint8_t)((t2 >> 10) | (t3 << 1));
    r[ 5] = (uint8_t)((t3 >> 7) | (t4 << 4));
    r[ 6] = (uint8_t)((t4 >> 4) | (t5 << 7));
    r[ 7] = (uint8_t)(t5 >> 1);
    r[ 8] = (uint8_t)((t5 >> 9) | (t6 << 2));
    r[ 9] = (uint8_t)((t6 >> 6) | (t7 << 5));
    r[10] = (uint8_t)(t7 >> 3);
    r += 11;
  }
}

/* d=10 single-poly decompress (ML-KEM-512 / 768): 320 bytes -> 256 coeffs */
static inline void kem_fast_poly_decompress_d10(int16_t *r, const uint8_t *a) {
  uint32_t *rp = (uint32_t *)(void *)r;
  int aligned = ((((uintptr_t)r) & 3u) == 0u);
  for (uint32_t j = 0u; j < 64u; ++j) {
    uint32_t a0 = a[0], a1 = a[1], a2 = a[2], a3 = a[3], a4 = a[4];
    a += 5;
    uint32_t c0 = (((a0 | (a1 << 8)) & 0x3FFu) * 3329u + 512u) >> 10;
    uint32_t c1 = ((((a1 >> 2) | (a2 << 6)) & 0x3FFu) * 3329u + 512u) >> 10;
    uint32_t c2 = ((((a2 >> 4) | (a3 << 4)) & 0x3FFu) * 3329u + 512u) >> 10;
    uint32_t c3 = ((((a3 >> 6) | (a4 << 2)) & 0x3FFu) * 3329u + 512u) >> 10;
    if (aligned) {
      rp[2u * j + 0u] = c0 | (c1 << 16);
      rp[2u * j + 1u] = c2 | (c3 << 16);
    } else {
      r[4u * j + 0u] = (int16_t)c0; r[4u * j + 1u] = (int16_t)c1;
      r[4u * j + 2u] = (int16_t)c2; r[4u * j + 3u] = (int16_t)c3;
    }
  }
}

/* d=11 single-poly decompress (ML-KEM-1024): 352 bytes -> 256 coeffs */
static inline void kem_fast_poly_decompress_d11(int16_t *r, const uint8_t *a) {
  uint32_t *rp = (uint32_t *)(void *)r;
  int aligned = ((((uintptr_t)r) & 3u) == 0u);
  for (uint32_t j = 0u; j < 32u; ++j) {
    uint32_t a0 = a[0], a1 = a[1], a2 = a[2], a3 = a[3], a4 = a[4];
    uint32_t a5 = a[5], a6 = a[6], a7 = a[7], a8 = a[8], a9 = a[9], a10 = a[10];
    a += 11;
    uint32_t c0 = (((a0 | (a1 << 8)) & 0x7FFu) * 3329u + 1024u) >> 11;
    uint32_t c1 = ((((a1 >> 3) | (a2 << 5)) & 0x7FFu) * 3329u + 1024u) >> 11;
    uint32_t c2 = ((((a2 >> 6) | (a3 << 2) | (a4 << 10)) & 0x7FFu) * 3329u + 1024u) >> 11;
    uint32_t c3 = ((((a4 >> 1) | (a5 << 7)) & 0x7FFu) * 3329u + 1024u) >> 11;
    uint32_t c4 = ((((a5 >> 4) | (a6 << 4)) & 0x7FFu) * 3329u + 1024u) >> 11;
    uint32_t c5 = ((((a6 >> 7) | (a7 << 1) | (a8 << 9)) & 0x7FFu) * 3329u + 1024u) >> 11;
    uint32_t c6 = ((((a8 >> 2) | (a9 << 6)) & 0x7FFu) * 3329u + 1024u) >> 11;
    uint32_t c7 = ((((a9 >> 5) | (a10 << 3)) & 0x7FFu) * 3329u + 1024u) >> 11;
    if (aligned) {
      rp[4u * j + 0u] = c0 | (c1 << 16);
      rp[4u * j + 1u] = c2 | (c3 << 16);
      rp[4u * j + 2u] = c4 | (c5 << 16);
      rp[4u * j + 3u] = c6 | (c7 << 16);
    } else {
      r[8u * j + 0u] = (int16_t)c0; r[8u * j + 1u] = (int16_t)c1;
      r[8u * j + 2u] = (int16_t)c2; r[8u * j + 3u] = (int16_t)c3;
      r[8u * j + 4u] = (int16_t)c4; r[8u * j + 5u] = (int16_t)c5;
      r[8u * j + 6u] = (int16_t)c6; r[8u * j + 7u] = (int16_t)c7;
    }
  }
}

/* 12-bit packed poly_tobytes: 256 coeffs -> 384 bytes (packed 32-bit loads + stores!) */
static inline void kem_fast_poly_tobytes(uint8_t *r, const int16_t *a) {
  if ((((uintptr_t)a) & 3u) == 0u && (((uintptr_t)r) & 3u) == 0u) {
    const uint32_t *ap = (const uint32_t *)(const void *)a;
    uint32_t *rp = (uint32_t *)(void *)r;
    /* Process 8 coeffs (4 input words) -> 12 bytes (3 output words) per iteration! */
    for (uint32_t i = 0u; i < 32u; ++i) {
      uint32_t p0 = ap[4u * i + 0u];
      uint32_t p1 = ap[4u * i + 1u];
      uint32_t p2 = ap[4u * i + 2u];
      uint32_t p3 = ap[4u * i + 3u];
      uint32_t t0 = kem_norm_q((int16_t)(p0 & 0xFFFFu));
      uint32_t t1 = kem_norm_q((int16_t)(p0 >> 16));
      uint32_t t2 = kem_norm_q((int16_t)(p1 & 0xFFFFu));
      uint32_t t3 = kem_norm_q((int16_t)(p1 >> 16));
      uint32_t t4 = kem_norm_q((int16_t)(p2 & 0xFFFFu));
      uint32_t t5 = kem_norm_q((int16_t)(p2 >> 16));
      uint32_t t6 = kem_norm_q((int16_t)(p3 & 0xFFFFu));
      uint32_t t7 = kem_norm_q((int16_t)(p3 >> 16));
      rp[3u * i + 0u] = t0 | (t1 << 12) | (t2 << 24);
      rp[3u * i + 1u] = (t2 >> 8) | (t3 << 4) | (t4 << 16) | (t5 << 28);
      rp[3u * i + 2u] = (t5 >> 4) | (t6 << 8) | (t7 << 20);
    }
  } else {
    for (uint32_t i = 0u; i < 128u; ++i) {
      uint32_t t0 = kem_norm_q(a[2u * i + 0u]);
      uint32_t t1 = kem_norm_q(a[2u * i + 1u]);
      r[3u * i + 0u] = (uint8_t)(t0);
      r[3u * i + 1u] = (uint8_t)((t0 >> 8) | (t1 << 4));
      r[3u * i + 2u] = (uint8_t)(t1 >> 4);
    }
  }
}

/* 12-bit packed poly_frombytes: 384 bytes -> 256 coeffs (32-bit loads + stores!) */
static inline void kem_fast_poly_frombytes(int16_t *r, const uint8_t *a) {
  if ((((uintptr_t)r) & 3u) == 0u && (((uintptr_t)a) & 3u) == 0u) {
    uint32_t *rp = (uint32_t *)(void *)r;
    const uint32_t *ap = (const uint32_t *)(const void *)a;
    /* Process 3 input words (12 bytes) -> 4 output words (8 coeffs) per iteration! */
    for (uint32_t i = 0u; i < 32u; ++i) {
      uint32_t w0 = ap[3u * i + 0u];
      uint32_t w1 = ap[3u * i + 1u];
      uint32_t w2 = ap[3u * i + 2u];
      uint32_t t0 = w0 & 0xFFFu;
      uint32_t t1 = (w0 >> 12) & 0xFFFu;
      uint32_t t2 = ((w0 >> 24) | (w1 << 8)) & 0xFFFu;
      uint32_t t3 = (w1 >> 4) & 0xFFFu;
      uint32_t t4 = (w1 >> 16) & 0xFFFu;
      uint32_t t5 = ((w1 >> 28) | (w2 << 4)) & 0xFFFu;
      uint32_t t6 = (w2 >> 8) & 0xFFFu;
      uint32_t t7 = (w2 >> 20) & 0xFFFu;
      rp[4u * i + 0u] = t0 | (t1 << 16);
      rp[4u * i + 1u] = t2 | (t3 << 16);
      rp[4u * i + 2u] = t4 | (t5 << 16);
      rp[4u * i + 3u] = t6 | (t7 << 16);
    }
  } else {
    for (uint32_t i = 0u; i < 128u; ++i) {
      uint32_t b0 = a[3u * i + 0u], b1 = a[3u * i + 1u], b2 = a[3u * i + 2u];
      r[2u * i + 0u] = (int16_t)((b0 | (b1 << 8)) & 0xFFFu);
      r[2u * i + 1u] = (int16_t)(((b1 >> 4) | (b2 << 4)) & 0xFFFu);
    }
  }
}

/* Branchless constant-time poly_frommsg (ZERO cmov_int16 calls, 32-bit packed writes!) */
static inline void kem_fast_poly_frommsg(int16_t *r, const uint8_t msg[32]) {
  if ((((uintptr_t)r) & 3u) == 0u) {
    uint32_t *rp = (uint32_t *)(void *)r;
    for (uint32_t i = 0u; i < 32u; ++i) {
      uint32_t m = msg[i];
      uint32_t c0 = (uint32_t)(-(int32_t)((m >> 0) & 1u)) & 1665u;
      uint32_t c1 = (uint32_t)(-(int32_t)((m >> 1) & 1u)) & 1665u;
      uint32_t c2 = (uint32_t)(-(int32_t)((m >> 2) & 1u)) & 1665u;
      uint32_t c3 = (uint32_t)(-(int32_t)((m >> 3) & 1u)) & 1665u;
      uint32_t c4 = (uint32_t)(-(int32_t)((m >> 4) & 1u)) & 1665u;
      uint32_t c5 = (uint32_t)(-(int32_t)((m >> 5) & 1u)) & 1665u;
      uint32_t c6 = (uint32_t)(-(int32_t)((m >> 6) & 1u)) & 1665u;
      uint32_t c7 = (uint32_t)(-(int32_t)((m >> 7) & 1u)) & 1665u;
      rp[4u * i + 0u] = c0 | (c1 << 16);
      rp[4u * i + 1u] = c2 | (c3 << 16);
      rp[4u * i + 2u] = c4 | (c5 << 16);
      rp[4u * i + 3u] = c6 | (c7 << 16);
    }
  } else {
    for (uint32_t i = 0u; i < 32u; ++i) {
      uint32_t m = msg[i];
      for (uint32_t j = 0u; j < 8u; ++j) {
        r[8u * i + j] = (int16_t)(-(int32_t)((m >> j) & 1u) & 1665);
      }
    }
  }
}

/* Register-accumulated poly_tomsg (32-bit packed loads, eliminates 256 RAM RMWs!) */
static inline void kem_fast_poly_tomsg(uint8_t msg[32], const int16_t *a) {
  if ((((uintptr_t)a) & 3u) == 0u) {
    const uint32_t *ap = (const uint32_t *)(const void *)a;
    for (uint32_t i = 0u; i < 32u; ++i) {
      uint32_t p0 = ap[4u * i + 0u];
      uint32_t p1 = ap[4u * i + 1u];
      uint32_t p2 = ap[4u * i + 2u];
      uint32_t p3 = ap[4u * i + 3u];
      uint32_t b = 0u;
      b |= (((((uint32_t)(uint16_t)(p0 & 0xFFFFu) << 1) + 1665u) * 80635u) >> 28 & 1u) << 0;
      b |= (((((uint32_t)(uint16_t)(p0 >> 16)     << 1) + 1665u) * 80635u) >> 28 & 1u) << 1;
      b |= (((((uint32_t)(uint16_t)(p1 & 0xFFFFu) << 1) + 1665u) * 80635u) >> 28 & 1u) << 2;
      b |= (((((uint32_t)(uint16_t)(p1 >> 16)     << 1) + 1665u) * 80635u) >> 28 & 1u) << 3;
      b |= (((((uint32_t)(uint16_t)(p2 & 0xFFFFu) << 1) + 1665u) * 80635u) >> 28 & 1u) << 4;
      b |= (((((uint32_t)(uint16_t)(p2 >> 16)     << 1) + 1665u) * 80635u) >> 28 & 1u) << 5;
      b |= (((((uint32_t)(uint16_t)(p3 & 0xFFFFu) << 1) + 1665u) * 80635u) >> 28 & 1u) << 6;
      b |= (((((uint32_t)(uint16_t)(p3 >> 16)     << 1) + 1665u) * 80635u) >> 28 & 1u) << 7;
      msg[i] = (uint8_t)b;
    }
  } else {
    for (uint32_t i = 0u; i < 32u; ++i) {
      uint32_t b = 0u;
      for (uint32_t j = 0u; j < 8u; ++j) {
        uint32_t t = (uint32_t)(uint16_t)a[8u * i + j];
        t = (((t << 1) + 1665u) * 80635u) >> 28;
        b |= (t & 1u) << j;
      }
      msg[i] = (uint8_t)b;
    }
  }
}

/* Constant-time word-level verify() (4x faster on RV32!) */
static inline int kem_fast_verify(const uint8_t *a, const uint8_t *b, size_t len) {
  uint32_t r = 0u;
  size_t i = 0u;
  if (((((uintptr_t)a) | ((uintptr_t)b)) & 3u) == 0u) {
    const uint32_t *wa = (const uint32_t *)(const void *)a;
    const uint32_t *wb = (const uint32_t *)(const void *)b;
    size_t nw = len >> 2;
    for (size_t w = 0u; w < nw; ++w) {
      r |= wa[w] ^ wb[w];
    }
    i = nw << 2;
  }
  for (; i < len; ++i) {
    r |= (uint32_t)(a[i] ^ b[i]);
  }
  return (int)((-(uint64_t)r) >> 63);
}

/* Constant-time word-level cmov() with compiler barrier preventing secret branch */
static inline void kem_fast_cmov(uint8_t *r, const uint8_t *x, size_t len, uint8_t b) {
  uint32_t cond = (uint32_t)(b & 1u);
  __asm__ volatile("" : "+r"(cond));
  uint32_t mask32 = -cond;
  size_t i = 0u;
  if (((((uintptr_t)r) | ((uintptr_t)x)) & 3u) == 0u) {
    uint32_t *wr = (uint32_t *)(void *)r;
    const uint32_t *wx = (const uint32_t *)(const void *)x;
    size_t nw = len >> 2;
    for (size_t w = 0u; w < nw; ++w) {
      wr[w] ^= mask32 & (wr[w] ^ wx[w]);
    }
    i = nw << 2;
  }
  uint8_t mask8 = (uint8_t)mask32;
  for (; i < len; ++i) {
    r[i] ^= mask8 & (r[i] ^ x[i]);
  }
}

/* =========================================================================
 * Triple-Overlapped On-The-Fly Fused IND-CPA KeyGen / Enc / Dec
 * ========================================================================= */

static inline void kem_fast_indcpa_keypair(uint8_t *pk, uint8_t *sk, const uint8_t coins[32],
                                           uint32_t k_len, uint32_t eta1, const int16_t zetas[128]) {
  uint8_t buf[64] __attribute__((aligned(4)));
  int16_t tmp[256] __attribute__((aligned(4)));
  int16_t sk_prev[256] __attribute__((aligned(4)));
  const uint8_t *publicseed = buf;
  const uint8_t *noiseseed  = buf + 32;

  for (uint32_t i = 0u; i < 32u; ++i) buf[i] = coins[i];
  buf[32] = (uint8_t)k_len;
  PQC_PROF_KECCAK_ENTER();
  keccak_hw_oneshot(buf, 64u, buf, 33u, 72u, 0x06u); /* SHA3-512 (rate=72B, domain=0x06) */
  PQC_PROF_KECCAK_EXIT();

  /* Start CBD(skpv[0]) asynchronously while ensuring NTT profile */
  keccak_hw_start_kem_cbd(noiseseed, 0u, eta1);
  ntt_hw_ensure_kem(zetas);

  /* Sample skpv[0..K-1], NTT in-place in resident Slots 0..K-1, and overlap pack_sk! */
  for (uint32_t j = 0u; j < k_len; ++j) {
    ntt_hw_kem_load_from_keccak(j, KECCAK_SAMP_OUT_REG);
    /* Launch next Keccak sample in parallel with NTT(skpv[j]) */
    if (j + 1u < k_len) {
      keccak_hw_start_kem_cbd(noiseseed, (uint8_t)(j + 1u), eta1);
    } else {
      keccak_hw_start_kem_uniform(publicseed, 0u, 0u); /* a[0][0]: x=j=0, y=i=0 */
    }
    ntt_hw_launch_ntt(j);
    if (j > 0u) {
      /* Pack previous skpv[j-1] into sk[] while NTT(skpv[j]) & Keccak run in parallel! */
      kem_fast_poly_tobytes(sk + (j - 1u) * 384u, sk_prev);
    }
    ntt_hw_kem_read_slot(j, sk_prev);
  }
  /* Pack last skpv[K-1] while Keccak samples a[0][0]! */
  kem_fast_poly_tobytes(sk + (k_len - 1u) * 384u, sk_prev);

  /* On-the-fly matrix-vector multiply: A[i][j] NEVER touches RAM!
   * pkpv[i] = SCALE(2^64, sum_j PWM2(A[i][j], skpv[j])) + NTT(e[i]) in canonical [0, q-1]! */
  for (uint32_t i = 0u; i < k_len; ++i) {
    for (uint32_t j = 0u; j < k_len; ++j) {
      ntt_hw_kem_load_from_keccak(8u, KECCAK_SAMP_OUT_REG);
      if (j + 1u < k_len) {
        keccak_hw_start_kem_uniform(publicseed, (uint8_t)(j + 1u), (uint8_t)i);
      } else {
        keccak_hw_start_kem_cbd(noiseseed, (uint8_t)(k_len + i), eta1); /* e[i] */
      }
      ntt_hw_launch_pwm2(9u, 8u, j, j > 0u);
      if (i > 0u && j == 0u) {
        /* Pack previous pkpv[i-1] into pk[] completely hidden behind 1664-cycle PWM2! */
        kem_fast_poly_tobytes(pk + (i - 1u) * 384u, tmp);
      }
    }
    ntt_hw_launch_scale(9u, NTT_KEM_SCALE_KG_TOMONT); /* fuses poly_tomont! */
    ntt_hw_kem_load_from_keccak(8u, KECCAK_SAMP_OUT_REG); /* e[i] already ready! */
    if (i + 1u < k_len) {
      keccak_hw_start_kem_uniform(publicseed, 0u, (uint8_t)(i + 1u)); /* a[i+1][0] */
    }
    ntt_hw_launch_ntt(8u);
    ntt_hw_launch_add(9u, 9u, 8u);
    ntt_hw_kem_read_slot(9u, tmp);
  }
  /* Pack final pkpv[K-1] + copy publicseed */
  kem_fast_poly_tobytes(pk + (k_len - 1u) * 384u, tmp);
  uint8_t *pk_seed = pk + k_len * 384u;
  for (uint32_t i = 0u; i < 32u; ++i) pk_seed[i] = publicseed[i];

#ifdef PQC_PROFILE
  g_prof_ntt_calls += (k_len * 2u) + k_len;
#endif
}

static inline void kem_fast_indcpa_enc(uint8_t *c, const uint8_t m[32], const uint8_t *pk,
                                       const uint8_t coins[32], uint32_t k_len,
                                       uint32_t eta1, uint32_t eta2, int du11,
                                       const int16_t zetas[128]) {
  int16_t pkpv[4][256] __attribute__((aligned(4)));
  int16_t k_poly[256]  __attribute__((aligned(4)));
  int16_t b_prev[256]  __attribute__((aligned(4)));
  uint8_t seed[32]     __attribute__((aligned(4)));
  const uint8_t *pk_seed = pk + k_len * 384u;
  for (uint32_t i = 0u; i < 32u; ++i) seed[i] = pk_seed[i];

  /* Start CBD(sp[0]) while CPU runs poly_frommsg(k) + ntt_hw_ensure_kem! */
  keccak_hw_start_kem_cbd(coins, 0u, eta1);
  kem_fast_poly_frommsg(k_poly, m);
  ntt_hw_ensure_kem(zetas);

  /* Load sp[0..K-1] into resident Slots 0..K-1, NTT in-place, and hide poly_frombytes(pkpv)! */
  for (uint32_t j = 0u; j < k_len; ++j) {
    ntt_hw_kem_load_from_keccak(j, KECCAK_SAMP_OUT_REG);
    if (j + 1u < k_len) {
      keccak_hw_start_kem_cbd(coins, (uint8_t)(j + 1u), eta1);
    } else {
      keccak_hw_start_kem_uniform(seed, 0u, 0u); /* at[0][0]: x=i=0, y=j=0 */
    }
    ntt_hw_launch_ntt(j);
    /* Hide unpack_pk(pkpv[j]) behind 1000-cycle OP_NTT(sp[j])! */
    kem_fast_poly_frombytes(pkpv[j], pk + j * 384u);
  }

  uint32_t comp_stride = du11 ? 352u : 320u;

  /* On-the-fly b[i] = INTT_scale(sum_j at[i][j] * sp[j]) + ep[i], hide compress(b[i-1])! */
  for (uint32_t i = 0u; i < k_len; ++i) {
    for (uint32_t j = 0u; j < k_len; ++j) {
      ntt_hw_kem_load_from_keccak(8u, KECCAK_SAMP_OUT_REG);
      if (j + 1u < k_len) {
        keccak_hw_start_kem_uniform(seed, (uint8_t)i, (uint8_t)(j + 1u)); /* transposed: x=i, y=j+1 */
      } else {
        keccak_hw_start_kem_cbd(coins, (uint8_t)(k_len + i), eta2); /* ep[i] */
      }
      ntt_hw_launch_pwm2(9u, 8u, j, j > 0u);
      if (i > 0u && j == 0u) {
        /* Compress previous b[i-1] hidden behind 1664-cycle PWM2! */
        if (du11) kem_fast_poly_compress_d11(c + (i - 1u) * comp_stride, b_prev);
        else      kem_fast_poly_compress_d10(c + (i - 1u) * comp_stride, b_prev);
      }
    }
    ntt_hw_launch_intt_scale(9u, NTT_KEM_SCALE_ENC_INTT);
    ntt_hw_kem_load_from_keccak(8u, KECCAK_SAMP_OUT_REG); /* ep[i] */
    if (i + 1u < k_len) {
      keccak_hw_start_kem_uniform(seed, (uint8_t)(i + 1u), 0u); /* at[i+1][0] */
    } else {
      keccak_hw_start_kem_cbd(coins, (uint8_t)(2u * k_len), eta2); /* epp */
    }
    ntt_hw_launch_add(9u, 9u, 8u);
    ntt_hw_kem_read_slot(9u, b_prev);
  }

  /* Compute v = INTT_scale(sum_j pkpv[j] * sp[j]) + epp + k; hide final b[K-1] compress! */
  for (uint32_t j = 0u; j < k_len; ++j) {
    ntt_hw_kem_write_slot(8u, pkpv[j]);
    ntt_hw_launch_pwm2(9u, 8u, j, j > 0u);
    if (j == 0u) {
      if (du11) kem_fast_poly_compress_d11(c + (k_len - 1u) * comp_stride, b_prev);
      else      kem_fast_poly_compress_d10(c + (k_len - 1u) * comp_stride, b_prev);
    }
  }
  ntt_hw_launch_intt_scale(9u, NTT_KEM_SCALE_ENC_INTT);
  ntt_hw_kem_load_from_keccak(8u, KECCAK_SAMP_OUT_REG); /* epp */
  ntt_hw_launch_add(9u, 9u, 8u);
  ntt_hw_kem_write_slot(8u, k_poly);
  ntt_hw_launch_add(9u, 9u, 8u);
  ntt_hw_kem_read_slot(9u, b_prev);

  if (du11) kem_fast_poly_compress_d5(c + k_len * comp_stride, b_prev);
  else      kem_fast_poly_compress_d4(c + k_len * comp_stride, b_prev);

#ifdef PQC_PROFILE
  g_prof_ntt_calls += k_len + (k_len + 1u) * 2u;
#endif
}

static inline void kem_fast_indcpa_dec(uint8_t m[32], const uint8_t *c, const uint8_t *sk,
                                       uint32_t k_len, int du11, const int16_t zetas[128]) {
  int16_t b_tmp[256]  __attribute__((aligned(4)));
  int16_t sk_tmp[256] __attribute__((aligned(4)));
  int16_t v_poly[256] __attribute__((aligned(4)));
  uint32_t comp_stride = du11 ? 352u : 320u;

  ntt_hw_ensure_kem(zetas);
  if (du11) kem_fast_poly_decompress_d11(b_tmp, c);
  else      kem_fast_poly_decompress_d10(b_tmp, c);

  /* Overlap unpack_sk(skpv[j]) with NTT(b[j]), and unpack b[j+1]/v with PWM2/PMAC2! */
  for (uint32_t j = 0u; j < k_len; ++j) {
    ntt_hw_kem_write_slot(0u, b_tmp);
    ntt_hw_launch_ntt(0u);
    kem_fast_poly_frombytes(sk_tmp, sk + j * 384u);
    ntt_hw_kem_write_slot(1u, sk_tmp);
    ntt_hw_launch_pwm2(2u, 1u, 0u, j > 0u);
    if (j + 1u < k_len) {
      if (du11) kem_fast_poly_decompress_d11(b_tmp, c + (j + 1u) * comp_stride);
      else      kem_fast_poly_decompress_d10(b_tmp, c + (j + 1u) * comp_stride);
    } else {
      if (du11) kem_fast_poly_decompress_d5(v_poly, c + k_len * comp_stride);
      else      kem_fast_poly_decompress_d4(v_poly, c + k_len * comp_stride);
    }
  }
  ntt_hw_launch_intt_scale(2u, NTT_KEM_SCALE_ENC_INTT);
  ntt_hw_kem_write_slot(1u, v_poly);
  ntt_hw_launch_sub(2u, 1u, 2u); /* mp = v - INTT(skpv * NTT(b)) in [0, q-1]! */
  ntt_hw_kem_read_slot(2u, b_tmp);
  kem_fast_poly_tomsg(m, b_tmp);

#ifdef PQC_PROFILE
  g_prof_ntt_calls += k_len + 2u;
#endif
}

#endif
