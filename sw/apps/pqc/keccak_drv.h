#ifndef MYRV_KECCAK_DRV_H
#define MYRV_KECCAK_DRV_H

#include <stdint.h>

/* MMIO base for on-chip Keccak-f[1600] + Streaming Hardware Sampler (MyRvSocTop.scala) */
#define KECCAK_BASE           0x10010000u
#define KECCAK_STATE_REG      ((volatile uint32_t *)(KECCAK_BASE + 0x0000u)) /* 50 x 32-bit LE words */
#define KECCAK_CTRL_REG       ((volatile uint32_t *)(KECCAK_BASE + 0x00D0u)) /* W: bit0=start, bit1=clear; R: bit0=busy */
#define KECCAK_XOR_REG        ((volatile uint32_t *)(KECCAK_BASE + 0x0100u)) /* W: state[i] ^= wdata */

/* Crypto-Agile Hardware Sampler registers (0x0200..0x0208) & Output Buffer (0x1000..0x1FFC) */
#define KECCAK_SAMP_CTRL_REG  ((volatile uint32_t *)(KECCAK_BASE + 0x0200u))
#define KECCAK_SAMP_BOUND_REG ((volatile uint32_t *)(KECCAK_BASE + 0x0204u))
#define KECCAK_SAMP_MASK_REG  ((volatile uint32_t *)(KECCAK_BASE + 0x0208u))
#define KECCAK_SAMP_OUT_REG   ((volatile uint32_t *)(KECCAK_BASE + 0x1000u))

#define KECCAK_SAMP_UNIFORM   0u
#define KECCAK_SAMP_CBD2      1u
#define KECCAK_SAMP_CBD3      2u
#define KECCAK_SAMP_ETA2      3u
#define KECCAK_SAMP_ETA4      4u
#define KECCAK_SAMP_GAMMA1    5u

#define KECCAK_SAMP_CMD(mode, rate256, pack16, bits, targetN) \
  (((uint32_t)(mode) & 0x7u) |                                \
   (((uint32_t)(rate256) & 1u) << 3) |                        \
   (((uint32_t)(pack16) & 1u) << 4) |                         \
   (((uint32_t)(bits) & 0x1Fu) << 8) |                        \
   (((uint32_t)(targetN) & 0x7FFu) << 16))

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

/* Direct MMIO XOR-absorb + squeeze for one-shot SHAKE128/256 & SHA3-256/512:
 * Zero malloc, zero 200B RAM buffer, 1-cycle hw_clear, reads ONLY ceil(outlen/4) words! */
static inline void keccak_hw_xor_words_block(const uint8_t *in, uint32_t nwords) {
  volatile uint32_t *xorw = KECCAK_XOR_REG;
  if ((((uintptr_t)in) & 3u) == 0u) {
    const uint32_t *src = (const uint32_t *)(const void *)in;
    uint32_t i = 0u;
    while (i + 4u <= nwords) {
      xorw[i + 0u] = src[i + 0u];
      xorw[i + 1u] = src[i + 1u];
      xorw[i + 2u] = src[i + 2u];
      xorw[i + 3u] = src[i + 3u];
      i += 4u;
    }
    while (i < nwords) {
      xorw[i] = src[i];
      ++i;
    }
  } else {
    for (uint32_t i = 0u; i < nwords; ++i) {
      uint32_t p = i << 2;
      xorw[i] = (uint32_t)in[p] | ((uint32_t)in[p + 1u] << 8) |
                ((uint32_t)in[p + 2u] << 16) | ((uint32_t)in[p + 3u] << 24);
    }
  }
}

static inline void keccak_hw_read_state_bytes(uint8_t *out, uint32_t len) {
  volatile uint32_t *st = KECCAK_STATE_REG;
  uint32_t nwords = len >> 2;
  if ((((uintptr_t)out) & 3u) == 0u) {
    uint32_t *dst = (uint32_t *)(void *)out;
    uint32_t i = 0u;
    while (i + 4u <= nwords) {
      dst[i + 0u] = st[i + 0u];
      dst[i + 1u] = st[i + 1u];
      dst[i + 2u] = st[i + 2u];
      dst[i + 3u] = st[i + 3u];
      i += 4u;
    }
    while (i < nwords) {
      dst[i] = st[i];
      ++i;
    }
  } else {
    for (uint32_t i = 0u; i < nwords; ++i) {
      uint32_t v = st[i];
      uint32_t p = i << 2;
      out[p + 0u] = (uint8_t)(v);
      out[p + 1u] = (uint8_t)(v >> 8);
      out[p + 2u] = (uint8_t)(v >> 16);
      out[p + 3u] = (uint8_t)(v >> 24);
    }
  }
  uint32_t rem = len & 3u;
  if (rem) {
    uint32_t v = st[nwords];
    uint32_t p = nwords << 2;
    for (uint32_t b = 0u; b < rem; ++b) {
      out[p + b] = (uint8_t)(v >> (b << 3));
    }
  }
}

static inline void keccak_hw_oneshot(uint8_t *out, uint32_t outlen,
                                     const uint8_t *in, uint32_t inlen,
                                     uint32_t rate, uint8_t domain) {
  uint32_t rate_words = rate >> 2;
  keccak_hw_clear();
  while (inlen >= rate) {
    keccak_hw_xor_words_block(in, rate_words);
    keccak_hw_start();
    in += rate;
    inlen -= rate;
  }
  uint32_t nwords = inlen >> 2;
  if (nwords) {
    keccak_hw_xor_words_block(in, nwords);
  }
  uint32_t rem = inlen & 3u;
  uint32_t tail = (uint32_t)domain << (rem << 3);
  uint32_t p = nwords << 2;
  for (uint32_t b = 0u; b < rem; ++b) {
    tail |= (uint32_t)in[p + b] << (b << 3);
  }
  KECCAK_XOR_REG[nwords] = tail;
  KECCAK_XOR_REG[rate_words - 1u] = 0x80000000u;

  while (outlen > 0u) {
    uint32_t chunk = (outlen < rate) ? outlen : rate;
    keccak_hw_start();
    keccak_hw_read_state_bytes(out, chunk);
    out += chunk;
    outlen -= chunk;
  }
}

/* Streaming multi-part SHAKE256 direct MMIO absorb (zero malloc, zero 200B RAM buffer!) */
static inline void keccak_hw_stream_absorb(const uint8_t *in, uint32_t len,
                                           uint32_t *pos_io, uint32_t rate) {
  uint32_t pos = *pos_io;
  volatile uint32_t *xorw = KECCAK_XOR_REG;
  while (len > 0u) {
    if ((pos & 3u) == 0u && len >= 4u) {
      uint32_t space = rate - pos;
      uint32_t chunk = (len < space) ? len : space;
      uint32_t nw = chunk >> 2;
      uint32_t wbase = pos >> 2;
      if ((((uintptr_t)in) & 3u) == 0u) {
        const uint32_t *src = (const uint32_t *)(const void *)in;
        for (uint32_t i = 0u; i < nw; ++i) {
          xorw[wbase + i] = src[i];
        }
      } else {
        for (uint32_t i = 0u; i < nw; ++i) {
          uint32_t p = i << 2;
          xorw[wbase + i] = (uint32_t)in[p] | ((uint32_t)in[p + 1u] << 8) |
                            ((uint32_t)in[p + 2u] << 16) | ((uint32_t)in[p + 3u] << 24);
        }
      }
      uint32_t done = nw << 2;
      in  += done;
      len -= done;
      pos += done;
    } else {
      xorw[pos >> 2] = (uint32_t)(*in++) << ((pos & 3u) << 3);
      --len;
      ++pos;
    }
    if (pos == rate) {
      keccak_hw_start();
      pos = 0u;
    }
  }
  *pos_io = pos;
}

static inline void keccak_hw_stream_finalize_squeeze(uint8_t *out, uint32_t outlen,
                                                     uint32_t pos, uint32_t rate, uint8_t domain) {
  KECCAK_XOR_REG[pos >> 2] = (uint32_t)domain << ((pos & 3u) << 3);
  KECCAK_XOR_REG[(rate >> 2) - 1u] = 0x80000000u;
  while (outlen > 0u) {
    uint32_t chunk = (outlen < rate) ? outlen : rate;
    keccak_hw_start();
    keccak_hw_read_state_bytes(out, chunk);
    out += chunk;
    outlen -= chunk;
  }
}

/* Load arbitrary-alignment little-endian bytes (multiple of 4) into KECCAK_STATE_REG */
static inline void keccak_hw_load_words(const uint8_t *src, uint32_t nwords) {
  volatile uint32_t *hw = KECCAK_STATE_REG;
  if ((((uintptr_t)src) & 3u) == 0u) {
    const uint32_t *w = (const uint32_t *)(const void *)src;
    for (uint32_t i = 0u; i < nwords; i += 4u) {
      hw[i + 0u] = w[i + 0u];
      hw[i + 1u] = w[i + 1u];
      hw[i + 2u] = w[i + 2u];
      hw[i + 3u] = w[i + 3u];
    }
  } else {
    for (uint32_t i = 0u; i < nwords; ++i) {
      uint32_t b0 = src[4u * i + 0u];
      uint32_t b1 = src[4u * i + 1u];
      uint32_t b2 = src[4u * i + 2u];
      uint32_t b3 = src[4u * i + 3u];
      hw[i] = b0 | (b1 << 8) | (b2 << 16) | (b3 << 24);
    }
  }
}

/* Read 256 packed 16-bit sampled coefficients (128 32-bit loads, auto-stalls until done) */
static inline void keccak_hw_read_samp16(int16_t coeffs[256]) {
  volatile uint32_t *src = KECCAK_SAMP_OUT_REG;
  if ((((uintptr_t)coeffs) & 3u) == 0u) {
    uint32_t *dst = (uint32_t *)(void *)coeffs;
    for (uint32_t i = 0u; i < 128u; i += 4u) {
      dst[i + 0u] = src[i + 0u];
      dst[i + 1u] = src[i + 1u];
      dst[i + 2u] = src[i + 2u];
      dst[i + 3u] = src[i + 3u];
    }
  } else {
    for (uint32_t i = 0u; i < 128u; ++i) {
      uint32_t v = src[i];
      coeffs[2u * i + 0u] = (int16_t)(v & 0xFFFFu);
      coeffs[2u * i + 1u] = (int16_t)(v >> 16);
    }
  }
}

/* Read 256 32-bit sampled coefficients (256 loads, auto-stalls until done) */
static inline void keccak_hw_read_samp32(int32_t coeffs[256]) {
  volatile uint32_t *src = KECCAK_SAMP_OUT_REG;
  for (uint32_t i = 0u; i < 256u; i += 4u) {
    coeffs[i + 0u] = (int32_t)src[i + 0u];
    coeffs[i + 1u] = (int32_t)src[i + 1u];
    coeffs[i + 2u] = (int32_t)src[i + 2u];
    coeffs[i + 3u] = (int32_t)src[i + 3u];
  }
}

/* =========================================================================
 * ML-KEM (Kyber) Hardware Samplers (Zero RAM buf[], Zero malloc, Zero branch misp!)
 * Supports both synchronous read and async launch (for CPU + Keccak + NTT overlap!)
 * ========================================================================= */

static inline void keccak_hw_start_kem_uniform(const uint8_t seed[32], uint8_t x, uint8_t y) {
  keccak_hw_clear();
  keccak_hw_load_words(seed, 8u);
  KECCAK_STATE_REG[8]  = (uint32_t)x | ((uint32_t)y << 8) | (0x1Fu << 16);
  KECCAK_STATE_REG[41] = 0x80000000u; /* SHAKE128 rate=168B pad bit */
  *KECCAK_SAMP_BOUND_REG = 3329u;
  *KECCAK_SAMP_MASK_REG  = 0xFFFu;
  *KECCAK_SAMP_CTRL_REG  = KECCAK_SAMP_CMD(KECCAK_SAMP_UNIFORM, 0u, 1u, 12u, 256u);
}

static inline void keccak_hw_start_kem_cbd(const uint8_t seed[32], uint8_t nonce, uint32_t eta) {
  keccak_hw_clear();
  keccak_hw_load_words(seed, 8u);
  KECCAK_STATE_REG[8]  = (uint32_t)nonce | (0x1Fu << 8);
  KECCAK_STATE_REG[33] = 0x80000000u; /* SHAKE256 rate=136B pad bit */
  uint32_t mode = (eta == 3u) ? KECCAK_SAMP_CBD3 : KECCAK_SAMP_CBD2;
  *KECCAK_SAMP_CTRL_REG = KECCAK_SAMP_CMD(mode, 1u, 1u, 0u, 256u);
}

static inline void keccak_hw_sample_kem_uniform(int16_t coeffs[256], const uint8_t seed[32],
                                                uint8_t x, uint8_t y) {
  keccak_hw_start_kem_uniform(seed, x, y);
  keccak_hw_read_samp16(coeffs);
}

static inline void keccak_hw_sample_kem_cbd(int16_t coeffs[256], const uint8_t seed[32],
                                            uint8_t nonce, uint32_t eta) {
  keccak_hw_start_kem_cbd(seed, nonce, eta);
  keccak_hw_read_samp16(coeffs);
}

/* =========================================================================
 * ML-DSA (Dilithium) Hardware Samplers (sync + async start for overlap!)
 * ========================================================================= */

static inline void keccak_hw_start_dsa_uniform(const uint8_t seed[32], uint16_t nonce) {
  keccak_hw_clear();
  keccak_hw_load_words(seed, 8u);
  KECCAK_STATE_REG[8]  = (uint32_t)nonce | (0x1Fu << 16);
  KECCAK_STATE_REG[41] = 0x80000000u; /* SHAKE128 rate=168B pad bit */
  *KECCAK_SAMP_BOUND_REG = 8380417u;
  *KECCAK_SAMP_MASK_REG  = 0x7FFFFFu;
  *KECCAK_SAMP_CTRL_REG  = KECCAK_SAMP_CMD(KECCAK_SAMP_UNIFORM, 0u, 0u, 24u, 256u);
}

static inline void keccak_hw_start_dsa_eta(const uint8_t seed[64], uint16_t nonce, uint32_t eta) {
  keccak_hw_clear();
  keccak_hw_load_words(seed, 16u);
  KECCAK_STATE_REG[16] = (uint32_t)nonce | (0x1Fu << 16);
  KECCAK_STATE_REG[33] = 0x80000000u; /* SHAKE256 rate=136B pad bit */
  uint32_t mode = (eta == 4u) ? KECCAK_SAMP_ETA4 : KECCAK_SAMP_ETA2;
  *KECCAK_SAMP_CTRL_REG = KECCAK_SAMP_CMD(mode, 1u, 0u, 0u, 256u);
}

static inline void keccak_hw_start_dsa_gamma1(const uint8_t seed[64], uint16_t nonce, uint32_t gamma1) {
  keccak_hw_clear();
  keccak_hw_load_words(seed, 16u);
  KECCAK_STATE_REG[16] = (uint32_t)nonce | (0x1Fu << 16);
  KECCAK_STATE_REG[33] = 0x80000000u; /* SHAKE256 rate=136B pad bit */
  uint32_t bits = (gamma1 == (1u << 17)) ? 18u : 20u;
  uint32_t mask = (gamma1 == (1u << 17)) ? 0x3FFFFu : 0xFFFFFu;
  *KECCAK_SAMP_BOUND_REG = gamma1;
  *KECCAK_SAMP_MASK_REG  = mask;
  *KECCAK_SAMP_CTRL_REG  = KECCAK_SAMP_CMD(KECCAK_SAMP_GAMMA1, 1u, 0u, bits, 256u);
}

static inline void keccak_hw_sample_dsa_uniform(int32_t coeffs[256], const uint8_t seed[32],
                                                uint16_t nonce) {
  keccak_hw_start_dsa_uniform(seed, nonce);
  keccak_hw_read_samp32(coeffs);
}

static inline void keccak_hw_sample_dsa_eta(int32_t coeffs[256], const uint8_t seed[64],
                                            uint16_t nonce, uint32_t eta) {
  keccak_hw_start_dsa_eta(seed, nonce, eta);
  keccak_hw_read_samp32(coeffs);
}

static inline void keccak_hw_sample_dsa_gamma1(int32_t coeffs[256], const uint8_t seed[64],
                                               uint16_t nonce, uint32_t gamma1) {
  keccak_hw_start_dsa_gamma1(seed, nonce, gamma1);
  keccak_hw_read_samp32(coeffs);
}

#endif
