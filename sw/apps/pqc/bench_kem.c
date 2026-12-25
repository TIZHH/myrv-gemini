#include <stddef.h>
#include <stdint.h>
#include <string.h>
#include "api.h"
#include "pqc_prof.h"

extern void pqc_rng_seed(uint64_t seed);

#if KEM_VARIANT == 512
#define KEM_NAME      "ML-KEM-512 (Kyber-512, FIPS 203)"
#define KEM_PK_BYTES  PQCLEAN_MLKEM512_CLEAN_CRYPTO_PUBLICKEYBYTES
#define KEM_SK_BYTES  PQCLEAN_MLKEM512_CLEAN_CRYPTO_SECRETKEYBYTES
#define KEM_CT_BYTES  PQCLEAN_MLKEM512_CLEAN_CRYPTO_CIPHERTEXTBYTES
#define KEM_SS_BYTES  PQCLEAN_MLKEM512_CLEAN_CRYPTO_BYTES
#define kem_keypair   PQCLEAN_MLKEM512_CLEAN_crypto_kem_keypair
#define kem_enc       PQCLEAN_MLKEM512_CLEAN_crypto_kem_enc
#define kem_dec       PQCLEAN_MLKEM512_CLEAN_crypto_kem_dec
#elif KEM_VARIANT == 768
#define KEM_NAME      "ML-KEM-768 (Kyber-768, FIPS 203)"
#define KEM_PK_BYTES  PQCLEAN_MLKEM768_CLEAN_CRYPTO_PUBLICKEYBYTES
#define KEM_SK_BYTES  PQCLEAN_MLKEM768_CLEAN_CRYPTO_SECRETKEYBYTES
#define KEM_CT_BYTES  PQCLEAN_MLKEM768_CLEAN_CRYPTO_CIPHERTEXTBYTES
#define KEM_SS_BYTES  PQCLEAN_MLKEM768_CLEAN_CRYPTO_BYTES
#define kem_keypair   PQCLEAN_MLKEM768_CLEAN_crypto_kem_keypair
#define kem_enc       PQCLEAN_MLKEM768_CLEAN_crypto_kem_enc
#define kem_dec       PQCLEAN_MLKEM768_CLEAN_crypto_kem_dec
#elif KEM_VARIANT == 1024
#define KEM_NAME      "ML-KEM-1024 (Kyber-1024, FIPS 203)"
#define KEM_PK_BYTES  PQCLEAN_MLKEM1024_CLEAN_CRYPTO_PUBLICKEYBYTES
#define KEM_SK_BYTES  PQCLEAN_MLKEM1024_CLEAN_CRYPTO_SECRETKEYBYTES
#define KEM_CT_BYTES  PQCLEAN_MLKEM1024_CLEAN_CRYPTO_CIPHERTEXTBYTES
#define KEM_SS_BYTES  PQCLEAN_MLKEM1024_CLEAN_CRYPTO_BYTES
#define kem_keypair   PQCLEAN_MLKEM1024_CLEAN_crypto_kem_keypair
#define kem_enc       PQCLEAN_MLKEM1024_CLEAN_crypto_kem_enc
#define kem_dec       PQCLEAN_MLKEM1024_CLEAN_crypto_kem_dec
#else
#error "Define KEM_VARIANT=512|768|1024"
#endif

static uint8_t g_pk[KEM_PK_BYTES];
static uint8_t g_sk[KEM_SK_BYTES];
static uint8_t g_ct[KEM_CT_BYTES];
static uint8_t g_ss_enc[KEM_SS_BYTES];
static uint8_t g_ss_dec[KEM_SS_BYTES];
static uint8_t g_ss_bad[KEM_SS_BYTES];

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
  pqc_rng_seed(0x1122334455667788ULL);
  if (kem_keypair(g_pk, g_sk) != 0) return 1;
  if (kem_enc(g_ct, g_ss_enc, g_pk) != 0) return 2;
  if (kem_dec(g_ss_dec, g_ct, g_sk) != 0) return 3;
  if (memcmp(g_ss_enc, g_ss_dec, KEM_SS_BYTES) != 0) return 4;
  uint32_t c_pk = crc32_bytes(g_pk, KEM_PK_BYTES);
  uint32_t c_ct = crc32_bytes(g_ct, KEM_CT_BYTES);
  uint32_t c_ss = crc32_bytes(g_ss_dec, KEM_SS_BYTES);
  g_ct[0] ^= 0x01u;
  if (kem_dec(g_ss_bad, g_ct, g_sk) != 0) return 5;
  if (memcmp(g_ss_enc, g_ss_bad, KEM_SS_BYTES) == 0) return 6;
  printf("[HOST %s] PASS | pk_crc=0x%08x ct_crc=0x%08x ss_crc=0x%08x\n",
         KEM_NAME, c_pk, c_ct, c_ss);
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
  0x43464731u, 0x50514342u, 1u, 0x55667788u, 0x11223344u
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
  if (seed == 0ULL) seed = rd_mcycle64() ^ 0xA5A55A5A12345678ULL;

#if defined(USE_HW_KECCAK) && defined(USE_HW_SAMPLER) && defined(USE_HW_NTT)
  uart_puts("\r\n=== MyRV PQC Benchmark [HW-KECCAK+SAMP+NTT]: " KEM_NAME " ===\r\n");
#elif defined(USE_HW_KECCAK) && defined(USE_HW_NTT)
  uart_puts("\r\n=== MyRV PQC Benchmark [HW-KECCAK+NTT]: " KEM_NAME " ===\r\n");
#elif defined(USE_HW_KECCAK)
  uart_puts("\r\n=== MyRV PQC Benchmark [HW-KECCAK]: " KEM_NAME " ===\r\n");
#elif defined(USE_HW_NTT)
  uart_puts("\r\n=== MyRV PQC Benchmark [HW-NTT]: " KEM_NAME " ===\r\n");
#else
  uart_puts("\r\n=== MyRV PQC Benchmark [SW]: " KEM_NAME " ===\r\n");
#endif
  uart_puts("  Iters="); uart_put_dec(iters);
  uart_puts(" | Seed="); uart_put_hex64(seed);
  uart_puts("\r\n");

  pqc_rng_seed(seed);

  pmu_acc_t a_kg, a_enc, a_dec;
  acc_init(&a_kg);
  acc_init(&a_enc);
  acc_init(&a_dec);

  uint32_t step = (iters >= 10u) ? (iters / 10u) : 0u;
  uint32_t c_pk = 0, c_ct = 0, c_ss = 0;
  int all_ok = 1;

  for (uint32_t it = 0; it < iters; ++it) {
    pmu_snap_t s_kg, s_enc, s_dec;

    snap_begin(&s_kg);
    int rc0 = kem_keypair(g_pk, g_sk);
    snap_end(&s_kg);

    snap_begin(&s_enc);
    int rc1 = kem_enc(g_ct, g_ss_enc, g_pk);
    snap_end(&s_enc);

    snap_begin(&s_dec);
    int rc2 = kem_dec(g_ss_dec, g_ct, g_sk);
    snap_end(&s_dec);

    if (rc0 != 0 || rc1 != 0 || rc2 != 0 || memcmp(g_ss_enc, g_ss_dec, KEM_SS_BYTES) != 0) {
      uart_puts("  [ERR] KEM round-trip failed at iter ");
      uart_put_dec(it);
      uart_puts("\r\n");
      all_ok = 0;
      break;
    }

    acc_add(&a_kg,  &s_kg);
    acc_add(&a_enc, &s_enc);
    acc_add(&a_dec, &s_dec);

    if (it == 0u) {
      c_pk = crc32_bytes(g_pk, KEM_PK_BYTES);
      c_ct = crc32_bytes(g_ct, KEM_CT_BYTES);
      c_ss = crc32_bytes(g_ss_dec, KEM_SS_BYTES);
    }

    if (step && ((it + 1u) % step == 0u) && (it + 1u) < iters) {
      uart_puts("  [progress] ");
      uart_put_dec(it + 1u);
      uart_puts("/");
      uart_put_dec(iters);
      uart_puts(" avg_kg=");
      uart_put_dec64(a_kg.cyc_sum / (it + 1u));
      uart_puts(" avg_enc=");
      uart_put_dec64(a_enc.cyc_sum / (it + 1u));
      uart_puts(" avg_dec=");
      uart_put_dec64(a_dec.cyc_sum / (it + 1u));
      uart_puts("\r\n");
    }
  }

  /* Final tamper test on last ciphertext: implicit rejection must yield a different shared secret */
  g_ct[0] ^= 0x01u;
  int rc3 = kem_dec(g_ss_bad, g_ct, g_sk);
  int rej_ok = (rc3 == 0 && memcmp(g_ss_enc, g_ss_bad, KEM_SS_BYTES) != 0);

  print_row("KeyGen", &a_kg,  iters);
  print_row("Encaps", &a_enc, iters);
  print_row("Decaps", &a_dec, iters);

  uart_puts("  Iter0 CRC pk="); uart_put_hex(c_pk);
  uart_puts(" ct=");            uart_put_hex(c_ct);
  uart_puts(" ss=");            uart_put_hex(c_ss);
  uart_puts(" | all_ok=");      uart_put_dec((uint32_t)all_ok);
  uart_puts(" rej_ok=");        uart_put_dec((uint32_t)rej_ok);
  uart_puts("\r\n");

  if (all_ok && rej_ok) {
    uart_puts("[PQC] " KEM_NAME " PASS!\r\n");
    return 0;
  }
  uart_puts("[PQC] " KEM_NAME " FAIL!\r\n");
  return 1;
}
#endif
