#ifndef MYRV_NTT_DRV_H
#define MYRV_NTT_DRV_H

#include <stdint.h>

/* MMIO base for on-chip Crypto-Agile Universal NTT Accelerator (MyRvSocTop.scala) */
#define NTT_BASE          0x10020000u
#define NTT_CTRL_REG      ((volatile uint32_t *)(NTT_BASE + 0x0000u))
#define NTT_MOD_Q_REG     ((volatile uint32_t *)(NTT_BASE + 0x0004u))
#define NTT_MOD_QINV_REG  ((volatile uint32_t *)(NTT_BASE + 0x0008u))
#define NTT_CFG_REG       ((volatile uint32_t *)(NTT_BASE + 0x000Cu))
#define NTT_SCALE_F_REG   ((volatile uint32_t *)(NTT_BASE + 0x0010u))
#define NTT_TW_RAM        ((volatile uint32_t *)(NTT_BASE + 0x1000u))
#define NTT_POLY_RAM      ((volatile uint32_t *)(NTT_BASE + 0x4000u))

/* Operation codes */
#define NTT_OP_NTT        0u
#define NTT_OP_INTT       1u
#define NTT_OP_PWM1       2u
#define NTT_OP_PMAC1      3u
#define NTT_OP_PWM2       4u
#define NTT_OP_PMAC2      5u
#define NTT_OP_SCALE      6u
#define NTT_OP_ADDSUB     7u

#define NTT_CMD_SCALE_EN  (1u << 24)
#define NTT_CMD_SUB_EN    (1u << 25)

#define NTT_CFG_WORD(logN, sBeg, sEnd, pack16, normEn) \
  (((uint32_t)(logN) & 0xFu) |                         \
   (((uint32_t)(sBeg) & 0xFu) << 4) |                  \
   (((uint32_t)(sEnd) & 0xFu) << 8) |                  \
   (((uint32_t)(pack16) & 1u) << 12) |                 \
   (((uint32_t)(normEn) & 1u) << 13))

#define NTT_CMD_WORD(op, dst, srcA, srcB, flags) \
  (((uint32_t)(op) & 0x7u) |                     \
   (((uint32_t)(dst) & 0xFu) << 4) |             \
   (((uint32_t)(srcA) & 0xFu) << 8) |            \
   (((uint32_t)(srcB) & 0xFu) << 12) |           \
   ((uint32_t)(flags)))

/* Precomputed universal R = 2^32 Montgomery constants */
#define NTT_KEM_Q               3329u
#define NTT_KEM_QINV            0x94570CFFu /* -3329^{-1} mod 2^32 */
#define NTT_KEM_R16             2285u       /* 2^16 mod 3329 */
#define NTT_KEM_SCALE_INTT      304u        /* (128^{-1} * 2^48) mod 3329 -> matches PQClean invntt_tomont */
#define NTT_KEM_SCALE_BM        2293u       /* 2^48 mod 3329 -> converts 2^-32 PWM2 to PQClean 2^-16 */
#define NTT_KEM_SCALE_KG_TOMONT 2988u       /* 2^64 mod 3329 -> fused PWM2 + poly_tomont */
#define NTT_KEM_SCALE_ENC_INTT  2208u       /* (128^{-1} * 2^64) mod 3329 -> fused PWM2 + invntt_tomont */

#define NTT_DSA_Q          8380417u
#define NTT_DSA_QINV       0xFC7FDFFFu /* -8380417^{-1} mod 2^32 */
#define NTT_DSA_SCALE_INTT 41978u      /* (256^{-1} * 2^64) mod 8380417 -> matches PQClean invntt_tomont */

#define NTT_FALCON_Q             12289u
#define NTT_FALCON_QINV          0xF7002FFFu /* -12289^{-1} mod 2^32 */
#define NTT_FALCON_R16           4091u       /* 2^16 mod 12289 */
#define NTT_FALCON_R48           11227u      /* 2^48 mod 12289 -> Mont32(x, R48) = x * 2^16 mod q */
#define NTT_FALCON_SCALE_INTT_9  7510u       /* (512^{-1} * 2^32) mod 12289 */
#define NTT_FALCON_SCALE_INTT_10 3755u       /* (1024^{-1} * 2^32) mod 12289 */
#define NTT_FALCON_SCALE_VRFY_9  910u        /* (512^{-1} * 2^48) mod 12289 -> fused PWM1+INTT */
#define NTT_FALCON_SCALE_VRFY_10 455u        /* (1024^{-1} * 2^48) mod 12289 -> fused PWM1+INTT */

#define NTT_PROFILE_NONE      0u
#define NTT_PROFILE_KEM       1u
#define NTT_PROFILE_DSA       2u
#define NTT_PROFILE_FALCON512 3u
#define NTT_PROFILE_FALCON1024 4u

extern uint32_t g_ntt_hw_profile;

/* =========================================================================
 * ML-KEM (Kyber, q = 3329, N = 256, 7-layer incomplete NTT, 16-bit packed I/O)
 * ========================================================================= */

static inline void ntt_hw_ensure_kem(const int16_t zetas[128]) {
  if (g_ntt_hw_profile == NTT_PROFILE_KEM) {
    return;
  }
  *NTT_MOD_Q_REG    = NTT_KEM_Q;
  *NTT_MOD_QINV_REG = NTT_KEM_QINV;
  *NTT_CFG_REG      = NTT_CFG_WORD(8u, 0u, 6u, 1u, 1u); /* N=256, stages 0..6, ioPack16=1, ioNormEn=1 */
  *NTT_SCALE_F_REG  = NTT_KEM_SCALE_INTT;

  /* Convert PQClean 16-bit Montgomery zetas (zeta * 2^16) to 32-bit Montgomery (zeta * 2^32) in [0, q-1] */
  volatile uint32_t *tw = NTT_TW_RAM;
  tw[0] = 0u;
  for (uint32_t k = 1u; k < 128u; ++k) {
    int32_t z = (int32_t)zetas[k];
    if (z < 0) z += (int32_t)NTT_KEM_Q;
    tw[k] = (uint32_t)(((uint32_t)z * NTT_KEM_R16) % NTT_KEM_Q);
  }
  g_ntt_hw_profile = NTT_PROFILE_KEM;
}

static inline void ntt_hw_kem_write_slot(uint32_t slot, const int16_t r[256]) {
  volatile uint32_t *dst = NTT_POLY_RAM + (slot << 7); /* 128 packed 32-bit words per 256-coeff slot */
  if ((((uintptr_t)r) & 3u) == 0u) {
    const uint32_t *src = (const uint32_t *)(const void *)r;
    for (uint32_t i = 0u; i < 128u; i += 4u) {
      dst[i + 0u] = src[i + 0u];
      dst[i + 1u] = src[i + 1u];
      dst[i + 2u] = src[i + 2u];
      dst[i + 3u] = src[i + 3u];
    }
  } else {
    for (uint32_t i = 0u; i < 128u; ++i) {
      uint32_t lo = (uint16_t)r[2u * i];
      uint32_t hi = (uint16_t)r[2u * i + 1u];
      dst[i] = lo | (hi << 16);
    }
  }
}

static inline void ntt_hw_kem_read_slot(uint32_t slot, int16_t r[256]) {
  volatile uint32_t *src = NTT_POLY_RAM + (slot << 7);
  if ((((uintptr_t)r) & 3u) == 0u) {
    uint32_t *dst = (uint32_t *)(void *)r;
    for (uint32_t i = 0u; i < 128u; i += 4u) {
      dst[i + 0u] = src[i + 0u];
      dst[i + 1u] = src[i + 1u];
      dst[i + 2u] = src[i + 2u];
      dst[i + 3u] = src[i + 3u];
    }
  } else {
    for (uint32_t i = 0u; i < 128u; ++i) {
      uint32_t w = src[i];
      r[2u * i]      = (int16_t)(w & 0xFFFFu);
      r[2u * i + 1u] = (int16_t)(w >> 16);
    }
  }
}

static inline void ntt_hw_kem_ntt(int16_t r[256], const int16_t zetas[128]) {
  ntt_hw_ensure_kem(zetas);
  ntt_hw_kem_write_slot(0u, r);
  *NTT_CTRL_REG = NTT_CMD_WORD(NTT_OP_NTT, 0u, 0u, 0u, 0u);
  ntt_hw_kem_read_slot(0u, r); /* 1st read auto-stalls until NTT completes */
}

static inline void ntt_hw_kem_invntt(int16_t r[256], const int16_t zetas[128]) {
  ntt_hw_ensure_kem(zetas);
  ntt_hw_kem_write_slot(0u, r);
  *NTT_SCALE_F_REG = NTT_KEM_SCALE_INTT;
  *NTT_CTRL_REG    = NTT_CMD_WORD(NTT_OP_INTT, 0u, 0u, 0u, NTT_CMD_SCALE_EN);
  ntt_hw_kem_read_slot(0u, r);
}

static inline void ntt_hw_kem_basemul_single(int16_t r[256], const int16_t a[256],
                                             const int16_t b[256], const int16_t zetas[128]) {
  ntt_hw_ensure_kem(zetas);
  ntt_hw_kem_write_slot(0u, a);
  ntt_hw_kem_write_slot(1u, b);
  *NTT_CTRL_REG    = NTT_CMD_WORD(NTT_OP_PWM2, 2u, 0u, 1u, 0u);
  *NTT_SCALE_F_REG = NTT_KEM_SCALE_BM;
  *NTT_CTRL_REG    = NTT_CMD_WORD(NTT_OP_SCALE, 2u, 2u, 0u, 0u);
  ntt_hw_kem_read_slot(2u, r);
}

/* Multi-slot fused polyvec_basemul_acc: accumulates all K pairs on-chip in Slot 2! */
static inline void ntt_hw_kem_basemul_acc(int16_t r[256], const int16_t *a_vec,
                                          const int16_t *b_vec, uint32_t k_len,
                                          const int16_t zetas[128]) {
  ntt_hw_ensure_kem(zetas);
  for (uint32_t i = 0u; i < k_len; ++i) {
    ntt_hw_kem_write_slot(0u, a_vec + (i << 8));
    ntt_hw_kem_write_slot(1u, b_vec + (i << 8));
    uint32_t op = (i == 0u) ? NTT_OP_PWM2 : NTT_OP_PMAC2;
    *NTT_CTRL_REG = NTT_CMD_WORD(op, 2u, 0u, 1u, 0u);
  }
  *NTT_SCALE_F_REG = NTT_KEM_SCALE_BM;
  *NTT_CTRL_REG    = NTT_CMD_WORD(NTT_OP_SCALE, 2u, 2u, 0u, 0u);
  ntt_hw_kem_read_slot(2u, r);
}

/* Direct Keccak Sampler BRAM -> NTT Poly SRAM transfer (zero RAM traffic, zero D$ miss!) */
static inline void ntt_hw_kem_load_from_keccak(uint32_t slot, volatile uint32_t *keccak_samp_out) {
  volatile uint32_t *dst = NTT_POLY_RAM + (slot << 7);
  for (uint32_t i = 0u; i < 128u; i += 4u) {
    uint32_t w0 = keccak_samp_out[i + 0u];
    uint32_t w1 = keccak_samp_out[i + 1u];
    uint32_t w2 = keccak_samp_out[i + 2u];
    uint32_t w3 = keccak_samp_out[i + 3u];
    dst[i + 0u] = w0;
    dst[i + 1u] = w1;
    dst[i + 2u] = w2;
    dst[i + 3u] = w3;
  }
}

/* Async NTT slot command launchers (for triple CPU + Keccak + NTT overlap) */
static inline void ntt_hw_launch_ntt(uint32_t slot) {
  *NTT_CTRL_REG = NTT_CMD_WORD(NTT_OP_NTT, slot, slot, 0u, 0u);
}
static inline void ntt_hw_launch_pwm2(uint32_t dst, uint32_t srcA, uint32_t srcB, uint32_t is_acc) {
  *NTT_CTRL_REG = NTT_CMD_WORD(is_acc ? NTT_OP_PMAC2 : NTT_OP_PWM2, dst, srcA, srcB, 0u);
}
static inline void ntt_hw_launch_pwm1(uint32_t dst, uint32_t srcA, uint32_t srcB, uint32_t is_acc) {
  *NTT_CTRL_REG = NTT_CMD_WORD(is_acc ? NTT_OP_PMAC1 : NTT_OP_PWM1, dst, srcA, srcB, 0u);
}
/* Direct Keccak Sampler BRAM -> NTT Poly SRAM (32-bit ML-DSA mode, zero RAM traffic!) */
static inline void ntt_hw_dsa_load_from_keccak(uint32_t slot, volatile uint32_t *keccak_samp_out) {
  volatile uint32_t *dst = NTT_POLY_RAM + (slot << 8);
  for (uint32_t i = 0u; i < 256u; i += 4u) {
    uint32_t w0 = keccak_samp_out[i + 0u];
    uint32_t w1 = keccak_samp_out[i + 1u];
    uint32_t w2 = keccak_samp_out[i + 2u];
    uint32_t w3 = keccak_samp_out[i + 3u];
    dst[i + 0u] = w0;
    dst[i + 1u] = w1;
    dst[i + 2u] = w2;
    dst[i + 3u] = w3;
  }
}
/* Tee copy: reads Keccak Sampler once -> writes BOTH RAM array AND NTT Poly SRAM! */
static inline void ntt_hw_dsa_load_from_keccak_tee(uint32_t slot, int32_t *ram_dst,
                                                   volatile uint32_t *keccak_samp_out) {
  volatile uint32_t *dst = NTT_POLY_RAM + (slot << 8);
  for (uint32_t i = 0u; i < 256u; i += 4u) {
    uint32_t w0 = keccak_samp_out[i + 0u];
    uint32_t w1 = keccak_samp_out[i + 1u];
    uint32_t w2 = keccak_samp_out[i + 2u];
    uint32_t w3 = keccak_samp_out[i + 3u];
    ram_dst[i + 0u] = (int32_t)w0;
    ram_dst[i + 1u] = (int32_t)w1;
    ram_dst[i + 2u] = (int32_t)w2;
    ram_dst[i + 3u] = (int32_t)w3;
    dst[i + 0u] = w0;
    dst[i + 1u] = w1;
    dst[i + 2u] = w2;
    dst[i + 3u] = w3;
  }
}
static inline void ntt_hw_launch_scale(uint32_t slot, uint32_t scale_f) {
  *NTT_SCALE_F_REG = scale_f;
  *NTT_CTRL_REG    = NTT_CMD_WORD(NTT_OP_SCALE, slot, slot, 0u, 0u);
}
static inline void ntt_hw_launch_intt_scale(uint32_t slot, uint32_t scale_f) {
  *NTT_SCALE_F_REG = scale_f;
  *NTT_CTRL_REG    = NTT_CMD_WORD(NTT_OP_INTT, slot, slot, 0u, NTT_CMD_SCALE_EN);
}
static inline void ntt_hw_launch_add(uint32_t dst, uint32_t srcA, uint32_t srcB) {
  *NTT_CTRL_REG = NTT_CMD_WORD(NTT_OP_ADDSUB, dst, srcA, srcB, 0u);
}
static inline void ntt_hw_launch_sub(uint32_t dst, uint32_t srcA, uint32_t srcB) {
  *NTT_CTRL_REG = NTT_CMD_WORD(NTT_OP_ADDSUB, dst, srcA, srcB, NTT_CMD_SUB_EN);
}

/* =========================================================================
 * ML-DSA (Dilithium, q = 8380417, N = 256, 8-layer complete NTT, 32-bit I/O)
 * ========================================================================= */

static inline void ntt_hw_ensure_dsa(const int32_t zetas[256]) {
  if (g_ntt_hw_profile == NTT_PROFILE_DSA) {
    return;
  }
  *NTT_MOD_Q_REG    = NTT_DSA_Q;
  *NTT_MOD_QINV_REG = NTT_DSA_QINV;
  *NTT_CFG_REG      = NTT_CFG_WORD(8u, 0u, 7u, 0u, 1u); /* N=256, stages 0..7, ioPack16=0, ioNormEn=1 */
  *NTT_SCALE_F_REG  = NTT_DSA_SCALE_INTT;

  /* PQClean Dilithium zetas are ALREADY in 32-bit Montgomery domain (zeta * 2^32 mod q) */
  volatile uint32_t *tw = NTT_TW_RAM;
  tw[0] = 0u;
  for (uint32_t k = 1u; k < 256u; ++k) {
    int32_t z = zetas[k];
    if (z < 0) z += (int32_t)NTT_DSA_Q;
    tw[k] = (uint32_t)z;
  }
  g_ntt_hw_profile = NTT_PROFILE_DSA;
}

static inline void ntt_hw_dsa_write_slot(uint32_t slot, const int32_t a[256]) {
  volatile uint32_t *dst = NTT_POLY_RAM + (slot << 8); /* 256 32-bit words per slot */
  for (uint32_t i = 0u; i < 256u; i += 4u) {
    dst[i + 0u] = (uint32_t)a[i + 0u];
    dst[i + 1u] = (uint32_t)a[i + 1u];
    dst[i + 2u] = (uint32_t)a[i + 2u];
    dst[i + 3u] = (uint32_t)a[i + 3u];
  }
}

static inline void ntt_hw_dsa_read_slot(uint32_t slot, int32_t a[256]) {
  volatile uint32_t *src = NTT_POLY_RAM + (slot << 8);
  for (uint32_t i = 0u; i < 256u; i += 4u) {
    a[i + 0u] = (int32_t)src[i + 0u];
    a[i + 1u] = (int32_t)src[i + 1u];
    a[i + 2u] = (int32_t)src[i + 2u];
    a[i + 3u] = (int32_t)src[i + 3u];
  }
}

static inline void ntt_hw_dsa_ntt(int32_t a[256], const int32_t zetas[256]) {
  ntt_hw_ensure_dsa(zetas);
  ntt_hw_dsa_write_slot(0u, a);
  *NTT_CTRL_REG = NTT_CMD_WORD(NTT_OP_NTT, 0u, 0u, 0u, 0u);
  ntt_hw_dsa_read_slot(0u, a);
}

static inline void ntt_hw_dsa_invntt(int32_t a[256], const int32_t zetas[256]) {
  ntt_hw_ensure_dsa(zetas);
  ntt_hw_dsa_write_slot(0u, a);
  *NTT_CTRL_REG = NTT_CMD_WORD(NTT_OP_INTT, 0u, 0u, 0u, NTT_CMD_SCALE_EN);
  ntt_hw_dsa_read_slot(0u, a);
}

static inline void ntt_hw_dsa_pwm(int32_t c[256], const int32_t a[256],
                                  const int32_t b[256], const int32_t zetas[256]) {
  ntt_hw_ensure_dsa(zetas);
  ntt_hw_dsa_write_slot(0u, a);
  ntt_hw_dsa_write_slot(1u, b);
  *NTT_CTRL_REG = NTT_CMD_WORD(NTT_OP_PWM1, 2u, 0u, 1u, 0u);
  ntt_hw_dsa_read_slot(2u, c);
}

static inline void ntt_hw_dsa_pwm_acc(int32_t w[256], const int32_t *u_vec,
                                      const int32_t *v_vec, uint32_t l_len,
                                      const int32_t zetas[256]) {
  ntt_hw_ensure_dsa(zetas);
  for (uint32_t i = 0u; i < l_len; ++i) {
    ntt_hw_dsa_write_slot(0u, u_vec + (i << 8));
    ntt_hw_dsa_write_slot(1u, v_vec + (i << 8));
    uint32_t op = (i == 0u) ? NTT_OP_PWM1 : NTT_OP_PMAC1;
    *NTT_CTRL_REG = NTT_CMD_WORD(op, 2u, 0u, 1u, 0u);
  }
  ntt_hw_dsa_read_slot(2u, w);
}

/* Multi-slot fused matrix-vector multiply: loads vector v[0..L-1] ONCE into Slots 0..L-1! */
static inline void ntt_hw_dsa_matrix_pwm(int32_t *t_vec, const int32_t *mat_flat,
                                         const int32_t *v_vec, uint32_t k_len, uint32_t l_len,
                                         const int32_t zetas[256]) {
  ntt_hw_ensure_dsa(zetas);
  /* Cache entire vector v in Slots 0..L-1 (L <= 7) */
  for (uint32_t j = 0u; j < l_len; ++j) {
    ntt_hw_dsa_write_slot(j, v_vec + (j << 8));
  }
  for (uint32_t i = 0u; i < k_len; ++i) {
    const int32_t *row = mat_flat + ((i * l_len) << 8);
    for (uint32_t j = 0u; j < l_len; ++j) {
      ntt_hw_dsa_write_slot(8u, row + (j << 8));
      uint32_t op = (j == 0u) ? NTT_OP_PWM1 : NTT_OP_PMAC1;
      *NTT_CTRL_REG = NTT_CMD_WORD(op, 9u, 8u, j, 0u);
    }
    ntt_hw_dsa_read_slot(9u, t_vec + (i << 8));
  }
}

/* Multi-slot fused poly * polyvec: loads scalar poly a ONCE into Slot 0! */
static inline void ntt_hw_dsa_poly_vec_pwm(int32_t *r_vec, const int32_t a[256],
                                           const int32_t *v_vec, uint32_t len,
                                           const int32_t zetas[256]) {
  ntt_hw_ensure_dsa(zetas);
  ntt_hw_dsa_write_slot(0u, a);
  for (uint32_t i = 0u; i < len; ++i) {
    ntt_hw_dsa_write_slot(1u, v_vec + (i << 8));
    *NTT_CTRL_REG = NTT_CMD_WORD(NTT_OP_PWM1, 2u, 0u, 1u, 0u);
    ntt_hw_dsa_read_slot(2u, r_vec + (i << 8));
  }
}

/* =========================================================================
 * FN-DSA / Falcon (q = 12289, N = 512 or 1024, complete NTT, 16-bit packed I/O)
 * Zero RTL changes: reconfigures the exact same universal NttAccel at runtime!
 * ========================================================================= */

static inline void ntt_hw_ensure_falcon(uint32_t logn, const uint16_t *gmb) {
  uint32_t target = (logn == 9u) ? NTT_PROFILE_FALCON512 : NTT_PROFILE_FALCON1024;
  if (g_ntt_hw_profile == target) {
    return;
  }
  uint32_t n = 1u << logn;
  *NTT_MOD_Q_REG    = NTT_FALCON_Q;
  *NTT_MOD_QINV_REG = NTT_FALCON_QINV;
  *NTT_CFG_REG      = NTT_CFG_WORD(logn, 0u, logn - 1u, 1u, 1u); /* N=512/1024, ioPack16=1, ioNormEn=1 */
  *NTT_SCALE_F_REG  = (logn == 9u) ? NTT_FALCON_SCALE_INTT_9 : NTT_FALCON_SCALE_INTT_10;

  /* Convert Falcon 16-bit Montgomery GMb[k] = (g^rev(k) * 2^16) to 32-bit Montgomery (g^rev(k) * 2^32) */
  volatile uint32_t *tw = NTT_TW_RAM;
  tw[0] = 0u;
  for (uint32_t k = 1u; k < n; ++k) {
    tw[k] = ((uint32_t)gmb[k] * NTT_FALCON_R16) % NTT_FALCON_Q;
  }
  g_ntt_hw_profile = target;
}

static inline void ntt_hw_falcon_write_slot(uint32_t slot, const uint16_t *a, uint32_t logn) {
  uint32_t words = 1u << (logn - 1u); /* 256 words (N=512) or 512 words (N=1024) */
  volatile uint32_t *dst = NTT_POLY_RAM + (slot << (logn - 1u));
  if ((((uintptr_t)a) & 3u) == 0u) {
    const uint32_t *src = (const uint32_t *)(const void *)a;
    for (uint32_t i = 0u; i < words; i += 4u) {
      dst[i + 0u] = src[i + 0u];
      dst[i + 1u] = src[i + 1u];
      dst[i + 2u] = src[i + 2u];
      dst[i + 3u] = src[i + 3u];
    }
  } else {
    for (uint32_t i = 0u; i < words; ++i) {
      uint32_t lo = a[2u * i];
      uint32_t hi = a[2u * i + 1u];
      dst[i] = lo | (hi << 16);
    }
  }
}

static inline void ntt_hw_falcon_read_slot(uint32_t slot, uint16_t *a, uint32_t logn) {
  uint32_t words = 1u << (logn - 1u);
  volatile uint32_t *src = NTT_POLY_RAM + (slot << (logn - 1u));
  if ((((uintptr_t)a) & 3u) == 0u) {
    uint32_t *dst = (uint32_t *)(void *)a;
    for (uint32_t i = 0u; i < words; i += 4u) {
      dst[i + 0u] = src[i + 0u];
      dst[i + 1u] = src[i + 1u];
      dst[i + 2u] = src[i + 2u];
      dst[i + 3u] = src[i + 3u];
    }
  } else {
    for (uint32_t i = 0u; i < words; ++i) {
      uint32_t w = src[i];
      a[2u * i]      = (uint16_t)(w & 0xFFFFu);
      a[2u * i + 1u] = (uint16_t)(w >> 16);
    }
  }
}

static inline void ntt_hw_falcon_ntt(uint16_t *a, uint32_t logn, const uint16_t *gmb) {
  ntt_hw_ensure_falcon(logn, gmb);
  ntt_hw_falcon_write_slot(0u, a, logn);
  *NTT_CTRL_REG = NTT_CMD_WORD(NTT_OP_NTT, 0u, 0u, 0u, 0u);
  ntt_hw_falcon_read_slot(0u, a, logn);
}

static inline void ntt_hw_falcon_invntt(uint16_t *a, uint32_t logn, const uint16_t *gmb) {
  ntt_hw_ensure_falcon(logn, gmb);
  ntt_hw_falcon_write_slot(0u, a, logn);
  *NTT_SCALE_F_REG = (logn == 9u) ? NTT_FALCON_SCALE_INTT_9 : NTT_FALCON_SCALE_INTT_10;
  *NTT_CTRL_REG    = NTT_CMD_WORD(NTT_OP_INTT, 0u, 0u, 0u, NTT_CMD_SCALE_EN);
  ntt_hw_falcon_read_slot(0u, a, logn);
}

static inline void ntt_hw_falcon_tomonty(uint16_t *a, uint32_t logn, const uint16_t *gmb) {
  ntt_hw_ensure_falcon(logn, gmb);
  ntt_hw_falcon_write_slot(0u, a, logn);
  *NTT_SCALE_F_REG = NTT_FALCON_R48;
  *NTT_CTRL_REG    = NTT_CMD_WORD(NTT_OP_SCALE, 0u, 0u, 0u, 0u);
  ntt_hw_falcon_read_slot(0u, a, logn);
}

/* Fused to_ntt_monty: single host->NttAccel->host round-trip for NTT + *2^16 */
static inline void ntt_hw_falcon_ntt_tomonty(uint16_t *h, uint32_t logn, const uint16_t *gmb) {
  ntt_hw_ensure_falcon(logn, gmb);
  ntt_hw_falcon_write_slot(0u, h, logn);
  *NTT_CTRL_REG    = NTT_CMD_WORD(NTT_OP_NTT, 0u, 0u, 0u, 0u);
  *NTT_SCALE_F_REG = NTT_FALCON_R48;
  *NTT_CTRL_REG    = NTT_CMD_WORD(NTT_OP_SCALE, 0u, 0u, 0u, 0u);
  ntt_hw_falcon_read_slot(0u, h, logn);
}

static inline void ntt_hw_falcon_pwm(uint16_t *f, const uint16_t *g, uint32_t logn, const uint16_t *gmb) {
  ntt_hw_ensure_falcon(logn, gmb);
  ntt_hw_falcon_write_slot(0u, f, logn);
  ntt_hw_falcon_write_slot(1u, g, logn);
  *NTT_CTRL_REG    = NTT_CMD_WORD(NTT_OP_PWM1, 0u, 0u, 1u, 0u);
  *NTT_SCALE_F_REG = NTT_FALCON_R48;
  *NTT_CTRL_REG    = NTT_CMD_WORD(NTT_OP_SCALE, 0u, 0u, 0u, 0u);
  ntt_hw_falcon_read_slot(0u, f, logn);
}

/* Fused on-chip Falcon verification core:
 *   tt = INTT(NTT(s2 mod q) * h * 2^-16) - c0  (mod q)
 * Executes ALL 5 polynomial steps inside NttAccel with ZERO intermediate CPU traffic! */
static inline void ntt_hw_falcon_verify_fused(uint16_t *tt, const int16_t *s2,
                                              const uint16_t *h, const uint16_t *c0,
                                              uint32_t logn, const uint16_t *gmb) {
  ntt_hw_ensure_falcon(logn, gmb);
  /* ioNormEn=1 automatically reduces signed int16_t s2 into canonical [0, q-1]! */
  ntt_hw_falcon_write_slot(0u, (const uint16_t *)s2, logn);
  *NTT_CTRL_REG    = NTT_CMD_WORD(NTT_OP_NTT, 0u, 0u, 0u, 0u);
  ntt_hw_falcon_write_slot(1u, h, logn);
  *NTT_CTRL_REG    = NTT_CMD_WORD(NTT_OP_PWM1, 0u, 0u, 1u, 0u);
  *NTT_SCALE_F_REG = (logn == 9u) ? NTT_FALCON_SCALE_VRFY_9 : NTT_FALCON_SCALE_VRFY_10;
  *NTT_CTRL_REG    = NTT_CMD_WORD(NTT_OP_INTT, 0u, 0u, 0u, NTT_CMD_SCALE_EN);
  ntt_hw_falcon_write_slot(1u, c0, logn);
  *NTT_CTRL_REG    = NTT_CMD_WORD(NTT_OP_ADDSUB, 0u, 0u, 1u, NTT_CMD_SUB_EN);
  ntt_hw_falcon_read_slot(0u, tt, logn);
}

#endif
