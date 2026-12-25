#include <stddef.h>
#include <stdint.h>
#include <string.h>
#include "api.h"
#include "randombytes.h"
#include "pqc_prof.h"

extern void pqc_rng_seed(uint64_t seed);

#if DSA_VARIANT == 44
#define DSA_NAME       "ML-DSA-44 (Dilithium2, FIPS 204)"
#define DSA_PK_BYTES   PQCLEAN_MLDSA44_CLEAN_CRYPTO_PUBLICKEYBYTES
#define DSA_SK_BYTES   PQCLEAN_MLDSA44_CLEAN_CRYPTO_SECRETKEYBYTES
#define DSA_SIG_BYTES  PQCLEAN_MLDSA44_CLEAN_CRYPTO_BYTES
#define dsa_keypair    PQCLEAN_MLDSA44_CLEAN_crypto_sign_keypair
#define dsa_signature  PQCLEAN_MLDSA44_CLEAN_crypto_sign_signature
#define dsa_verify     PQCLEAN_MLDSA44_CLEAN_crypto_sign_verify
#elif DSA_VARIANT == 65
#define DSA_NAME       "ML-DSA-65 (Dilithium3, FIPS 204)"
#define DSA_PK_BYTES   PQCLEAN_MLDSA65_CLEAN_CRYPTO_PUBLICKEYBYTES
#define DSA_SK_BYTES   PQCLEAN_MLDSA65_CLEAN_CRYPTO_SECRETKEYBYTES
#define DSA_SIG_BYTES  PQCLEAN_MLDSA65_CLEAN_CRYPTO_BYTES
#define dsa_keypair    PQCLEAN_MLDSA65_CLEAN_crypto_sign_keypair
#define dsa_signature  PQCLEAN_MLDSA65_CLEAN_crypto_sign_signature
#define dsa_verify     PQCLEAN_MLDSA65_CLEAN_crypto_sign_verify
#elif DSA_VARIANT == 87
#define DSA_NAME       "ML-DSA-87 (Dilithium5, FIPS 204)"
#define DSA_PK_BYTES   PQCLEAN_MLDSA87_CLEAN_CRYPTO_PUBLICKEYBYTES
#define DSA_SK_BYTES   PQCLEAN_MLDSA87_CLEAN_CRYPTO_SECRETKEYBYTES
#define DSA_SIG_BYTES  PQCLEAN_MLDSA87_CLEAN_CRYPTO_BYTES
#define dsa_keypair    PQCLEAN_MLDSA87_CLEAN_crypto_sign_keypair
#define dsa_signature  PQCLEAN_MLDSA87_CLEAN_crypto_sign_signature
#define dsa_verify     PQCLEAN_MLDSA87_CLEAN_crypto_sign_verify
#else
#error "Define DSA_VARIANT=44|65|87"
#endif

static uint8_t g_pk[DSA_PK_BYTES];
static uint8_t g_sk[DSA_SK_BYTES];
static uint8_t g_sig[DSA_SIG_BYTES];
static uint8_t g_msg[32] = "MyRV-Gemini PQC FPGA Test Msg!!";

static uint32_t crc32_bytes(const uint8_t *data, size_t len) {
  uint32_t crc = 0xFFFFFFFFu;
  for (size_t i = 0; i < len; ++i) {
    crc ^= data[i];
    for (int b = 0; b < 8; ++b) {
      uint32_t mask = -(crc & 1u);
      crc = (crc >> 1) ^ (0xEDB88320u & mask);
    }
  }
  return crc ^ 0xFFFFFFFFu;
}

#ifdef HOST_BENCH
#include <stdio.h>
int main(void) {
  size_t siglen = 0;
  pqc_rng_seed(0x8877665544332211ULL);
  if (dsa_keypair(g_pk, g_sk) != 0) return 1;
  if (dsa_signature(g_sig, &siglen, g_msg, sizeof(g_msg), g_sk) != 0) return 2;
  if (dsa_verify(g_sig, siglen, g_msg, sizeof(g_msg), g_pk) != 0) return 3;
  uint32_t c_pk  = crc32_bytes(g_pk, DSA_PK_BYTES);
  uint32_t c_sig = crc32_bytes(g_sig, siglen);
  g_sig[0] ^= 0x01u;
  if (dsa_verify(g_sig, siglen, g_msg, sizeof(g_msg), g_pk) == 0) return 4;
  printf("[HOST %s] PASS | siglen=%zu pk_crc=0x%08x sig_crc=0x%08x\n",
         DSA_NAME, siglen, c_pk, c_sig);
  return 0;
}
#else
#include "runtime.h"

/* Host-patchable runtime config block embedded in .data (run_pqc_suite.py --iters / --random-seed) */
typedef struct {
  uint32_t magic0;   /* 0x43464731 ("1GFC") */
  uint32_t magic1;   /* 0x50514342 ("BCQP") */
  uint32_t iters;    /* default 1; patch to e.g. 10000 before UART upload */
  uint32_t seed_lo;  /* low 32 bits of 64-bit PRNG seed */
  uint32_t seed_hi;  /* high 32 bits of 64-bit PRNG seed */
} bench_cfg_t;

static volatile bench_cfg_t g_bench_cfg __attribute__((used)) = {
  0x43464731u, 0x50514342u, 1u, 0x44332211u, 0x88776655u
};

typedef struct {
  uint64_t cyc;
  uint64_t inst;
  uint32_t br;
  uint32_t misp;
  uint32_t icm;
  uint32_t dcm;
  uint64_t k_cyc;
  uint32_t k_calls;
  uint64_t n_cyc;
  uint32_t n_calls;
} pmu_snap_t;

typedef struct {
  uint64_t cyc_sum;
  uint64_t cyc_min;
  uint64_t cyc_max;
  uint64_t inst_sum;
  uint64_t misp_sum;
  uint64_t icm_sum;
  uint64_t dcm_sum;
  uint64_t k_cyc_sum;
  uint64_t k_calls_sum;
  uint64_t n_cyc_sum;
  uint64_t n_calls_sum;
} pmu_acc_t;

static void acc_init(pmu_acc_t *a) {
  memset(a, 0, sizeof(*a));
  a->cyc_min = ~0ULL;
}

static void acc_add(pmu_acc_t *a, const pmu_snap_t *s) {
  a->cyc_sum     += s->cyc;
  if (s->cyc < a->cyc_min) a->cyc_min = s->cyc;
  if (s->cyc > a->cyc_max) a->cyc_max = s->cyc;
  a->inst_sum    += s->inst;
  a->misp_sum    += s->misp;
  a->icm_sum     += s->icm;
  a->dcm_sum     += s->dcm;
  a->k_cyc_sum   += s->k_cyc;
  a->k_calls_sum += s->k_calls;
  a->n_cyc_sum   += s->n_cyc;
  a->n_calls_sum += s->n_calls;
}

static void snap_begin(pmu_snap_t *s) {
  pqc_prof_reset();
  s->cyc  = rd_mcycle64();
  s->inst = rd_minstret64();
  s->br   = rd_mhpm3();
  s->misp = rd_mhpm4();
  s->icm  = rd_mhpm8();
  s->dcm  = rd_mhpm9();
}

static void snap_end(pmu_snap_t *s) {
  s->cyc  = rd_mcycle64()   - s->cyc;
  s->inst = rd_minstret64() - s->inst;
  s->br   = rd_mhpm3()      - s->br;
  s->misp = rd_mhpm4()      - s->misp;
  s->icm  = rd_mhpm8()      - s->icm;
  s->dcm  = rd_mhpm9()      - s->dcm;
#ifdef PQC_PROFILE
  s->k_cyc   = g_prof_keccak_cyc;
  s->k_calls = g_prof_keccak_calls;
  s->n_cyc   = g_prof_ntt_cyc;
  s->n_calls = g_prof_ntt_calls;
#else
  s->k_cyc = 0; s->k_calls = 0; s->n_cyc = 0; s->n_calls = 0;
#endif
}

static void print_row(const char *op, const pmu_acc_t *a, uint32_t iters) {
  uint64_t avg_cyc  = a->cyc_sum  / iters;
  uint64_t avg_inst = a->inst_sum / iters;
  uint32_t avg_icm  = (uint32_t)(a->icm_sum  / iters);
  uint32_t avg_dcm  = (uint32_t)(a->dcm_sum  / iters);
  uint32_t avg_misp = (uint32_t)(a->misp_sum / iters);
  uint32_t ipc_x1k  = a->cyc_sum ? (uint32_t)((a->inst_sum * 1000ULL) / a->cyc_sum) : 0u;
  uint32_t k_pct    = a->cyc_sum ? (uint32_t)((a->k_cyc_sum * 100ULL) / a->cyc_sum) : 0u;
  uint32_t n_pct    = a->cyc_sum ? (uint32_t)((a->n_cyc_sum * 100ULL) / a->cyc_sum) : 0u;
  uint32_t avg_kc   = (uint32_t)(a->k_calls_sum / iters);
  uint32_t avg_nc   = (uint32_t)(a->n_calls_sum / iters);
  uint32_t us_100m  = (uint32_t)(avg_cyc / 100ULL);

  uart_puts("  ");
  uart_puts(op);
  uart_puts(" | avg=");       uart_put_dec64(avg_cyc);
  uart_puts(" (");            uart_put_dec(us_100m); uart_puts(" us@100M)");
  if (iters > 1u) {
    uart_puts(" [min=");      uart_put_dec64(a->cyc_min);
    uart_puts(" max=");       uart_put_dec64(a->cyc_max);
    uart_puts("]");
  }
  uart_puts(" | inst=");      uart_put_dec64(avg_inst);
  uart_puts(" | IPCx1k=");    uart_put_dec(ipc_x1k);
  uart_puts(" | I$m=");       uart_put_dec(avg_icm);
  uart_puts(" D$m=");         uart_put_dec(avg_dcm);
  uart_puts(" Misp=");        uart_put_dec(avg_misp);
  uart_puts(" | Keccak=");    uart_put_dec(k_pct); uart_puts("%("); uart_put_dec(avg_kc); uart_puts(")");
  uart_puts(" NTT=");         uart_put_dec(n_pct); uart_puts("%("); uart_put_dec(avg_nc); uart_puts(")\r\n");
}

int main(void) {
  uint32_t iters = g_bench_cfg.iters;
  if (iters == 0u) iters = 1u;
  uint64_t seed = ((uint64_t)g_bench_cfg.seed_hi << 32) | (uint64_t)g_bench_cfg.seed_lo;
  if (seed == 0ULL) seed = rd_mcycle64() ^ 0x5A5AA5A587654321ULL;

#if defined(USE_HW_KECCAK) && defined(USE_HW_SAMPLER) && defined(USE_HW_NTT)
  uart_puts("\r\n=== MyRV PQC Benchmark [HW-KECCAK+SAMP+NTT]: " DSA_NAME " ===\r\n");
#elif defined(USE_HW_KECCAK) && defined(USE_HW_NTT)
  uart_puts("\r\n=== MyRV PQC Benchmark [HW-KECCAK+NTT]: " DSA_NAME " ===\r\n");
#elif defined(USE_HW_KECCAK)
  uart_puts("\r\n=== MyRV PQC Benchmark [HW-KECCAK]: " DSA_NAME " ===\r\n");
#elif defined(USE_HW_NTT)
  uart_puts("\r\n=== MyRV PQC Benchmark [HW-NTT]: " DSA_NAME " ===\r\n");
#else
  uart_puts("\r\n=== MyRV PQC Benchmark [SW]: " DSA_NAME " ===\r\n");
#endif
  uart_puts("  Iters="); uart_put_dec(iters);
  uart_puts(" | Seed="); uart_put_hex64(seed);
  uart_puts("\r\n");

  pqc_rng_seed(seed);

  pmu_acc_t a_kg, a_sign, a_ver;
  acc_init(&a_kg);
  acc_init(&a_sign);
  acc_init(&a_ver);

  uint32_t step = (iters >= 10u) ? (iters / 10u) : 0u;
  uint32_t c_pk = 0, c_sig = 0;
  size_t   siglen = 0;
  int      all_ok = 1;

  for (uint32_t it = 0; it < iters; ++it) {
    pmu_snap_t s_kg, s_sign, s_ver;
    if (it > 0u) {
      randombytes(g_msg, sizeof(g_msg));
    }

    snap_begin(&s_kg);
    int rc0 = dsa_keypair(g_pk, g_sk);
    snap_end(&s_kg);

    snap_begin(&s_sign);
    int rc1 = dsa_signature(g_sig, &siglen, g_msg, sizeof(g_msg), g_sk);
    snap_end(&s_sign);

    snap_begin(&s_ver);
    int rc2 = dsa_verify(g_sig, siglen, g_msg, sizeof(g_msg), g_pk);
    snap_end(&s_ver);

    if (rc0 != 0 || rc1 != 0 || rc2 != 0 || siglen != DSA_SIG_BYTES) {
      uart_puts("  [ERR] DSA sign/verify failed at iter ");
      uart_put_dec(it);
      uart_puts("\r\n");
      all_ok = 0;
      break;
    }

    acc_add(&a_kg,   &s_kg);
    acc_add(&a_sign, &s_sign);
    acc_add(&a_ver,  &s_ver);

    if (it == 0u) {
      c_pk  = crc32_bytes(g_pk, DSA_PK_BYTES);
      c_sig = crc32_bytes(g_sig, siglen);
    }

    if (step && ((it + 1u) % step == 0u) && (it + 1u) < iters) {
      uart_puts("  [progress] ");
      uart_put_dec(it + 1u);
      uart_puts("/");
      uart_put_dec(iters);
      uart_puts(" avg_kg=");
      uart_put_dec64(a_kg.cyc_sum / (it + 1u));
      uart_puts(" avg_sign=");
      uart_put_dec64(a_sign.cyc_sum / (it + 1u));
      uart_puts(" avg_ver=");
      uart_put_dec64(a_ver.cyc_sum / (it + 1u));
      uart_puts("\r\n");
    }
  }

  /* Final tamper test on last signature: verification MUST reject */
  g_sig[0] ^= 0x01u;
  int rc3 = dsa_verify(g_sig, siglen, g_msg, sizeof(g_msg), g_pk);
  int rej_ok = (rc3 != 0);

  print_row("KeyGen", &a_kg,   iters);
  print_row("Sign  ", &a_sign, iters);
  print_row("Verify", &a_ver,  iters);

  uart_puts("  Iter0 CRC pk="); uart_put_hex(c_pk);
  uart_puts(" sig=");           uart_put_hex(c_sig);
  uart_puts(" | all_ok=");      uart_put_dec((uint32_t)all_ok);
  uart_puts(" rej_ok=");        uart_put_dec((uint32_t)rej_ok);
  uart_puts("\r\n");

  if (all_ok && rej_ok) {
    uart_puts("[PQC] " DSA_NAME " PASS!\r\n");
    return 0;
  }
  uart_puts("[PQC] " DSA_NAME " FAIL!\r\n");
  return 1;
}
#endif
