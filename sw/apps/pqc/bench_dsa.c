#include <stddef.h>
#include <stdint.h>
#include <string.h>
#include "api.h"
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
static const uint8_t g_msg[32] = "MyRV-Gemini PQC FPGA Test Msg!!";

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

static void print_row(const char *op, const pmu_snap_t *s) {
  uint32_t ipc_x1000 = s->cyc ? (uint32_t)((s->inst * 1000ULL) / s->cyc) : 0u;
  uint32_t k_pct     = s->cyc ? (uint32_t)((s->k_cyc * 100ULL) / s->cyc) : 0u;
  uint32_t n_pct     = s->cyc ? (uint32_t)((s->n_cyc * 100ULL) / s->cyc) : 0u;
  uint32_t us_100m   = (uint32_t)(s->cyc / 100ULL);
  uart_puts("  ");
  uart_puts(op);
  uart_puts(" | cyc=");       uart_put_dec64(s->cyc);
  uart_puts(" (");            uart_put_dec(us_100m); uart_puts(" us@100M)");
  uart_puts(" | inst=");      uart_put_dec64(s->inst);
  uart_puts(" | IPCx1k=");    uart_put_dec(ipc_x1000);
  uart_puts(" | I$m=");       uart_put_dec(s->icm);
  uart_puts(" D$m=");         uart_put_dec(s->dcm);
  uart_puts(" Misp=");        uart_put_dec(s->misp);
  uart_puts(" | Keccak=");    uart_put_dec(k_pct); uart_puts("%("); uart_put_dec(s->k_calls); uart_puts(")");
  uart_puts(" NTT=");         uart_put_dec(n_pct); uart_puts("%("); uart_put_dec(s->n_calls); uart_puts(")\r\n");
}

int main(void) {
  pmu_snap_t s_kg, s_sign, s_ver;
  size_t siglen = 0;

#ifdef USE_HW_KECCAK
  uart_puts("\r\n=== MyRV PQC Benchmark [HW-KECCAK]: " DSA_NAME " ===\r\n");
#else
  uart_puts("\r\n=== MyRV PQC Benchmark [SW]: " DSA_NAME " ===\r\n");
#endif
  pqc_rng_seed(0x8877665544332211ULL);

  snap_begin(&s_kg);
  int rc0 = dsa_keypair(g_pk, g_sk);
  snap_end(&s_kg);

  snap_begin(&s_sign);
  int rc1 = dsa_signature(g_sig, &siglen, g_msg, sizeof(g_msg), g_sk);
  snap_end(&s_sign);

  snap_begin(&s_ver);
  int rc2 = dsa_verify(g_sig, siglen, g_msg, sizeof(g_msg), g_pk);
  snap_end(&s_ver);

  int ver_ok = (rc0 == 0 && rc1 == 0 && rc2 == 0 && siglen == DSA_SIG_BYTES);
  uint32_t c_pk  = crc32_bytes(g_pk, DSA_PK_BYTES);
  uint32_t c_sig = crc32_bytes(g_sig, siglen);

  /* Tamper test: flip 1 bit of signature -> verification MUST reject */
  g_sig[0] ^= 0x01u;
  int rc3 = dsa_verify(g_sig, siglen, g_msg, sizeof(g_msg), g_pk);
  int rej_ok = (rc3 != 0);

  print_row("KeyGen", &s_kg);
  print_row("Sign  ", &s_sign);
  print_row("Verify", &s_ver);

  uart_puts("  CRC pk=");   uart_put_hex(c_pk);
  uart_puts(" sig=");       uart_put_hex(c_sig);
  uart_puts(" | ver_ok=");  uart_put_dec((uint32_t)ver_ok);
  uart_puts(" rej_ok=");    uart_put_dec((uint32_t)rej_ok);
  uart_puts("\r\n");

  if (ver_ok && rej_ok) {
    uart_puts("[PQC] " DSA_NAME " PASS!\r\n");
    return 0;
  }
  uart_puts("[PQC] " DSA_NAME " FAIL!\r\n");
  return 1;
}
#endif
