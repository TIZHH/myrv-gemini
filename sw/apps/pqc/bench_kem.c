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
  pmu_snap_t s_kg, s_enc, s_dec;

#ifdef USE_HW_KECCAK
  uart_puts("\r\n=== MyRV PQC Benchmark [HW-KECCAK]: " KEM_NAME " ===\r\n");
#else
  uart_puts("\r\n=== MyRV PQC Benchmark [SW]: " KEM_NAME " ===\r\n");
#endif
  pqc_rng_seed(0x1122334455667788ULL);

  snap_begin(&s_kg);
  int rc0 = kem_keypair(g_pk, g_sk);
  snap_end(&s_kg);

  snap_begin(&s_enc);
  int rc1 = kem_enc(g_ct, g_ss_enc, g_pk);
  snap_end(&s_enc);

  snap_begin(&s_dec);
  int rc2 = kem_dec(g_ss_dec, g_ct, g_sk);
  snap_end(&s_dec);

  int ss_ok = (rc0 == 0 && rc1 == 0 && rc2 == 0 && memcmp(g_ss_enc, g_ss_dec, KEM_SS_BYTES) == 0);
  uint32_t c_pk = crc32_bytes(g_pk, KEM_PK_BYTES);
  uint32_t c_ct = crc32_bytes(g_ct, KEM_CT_BYTES);
  uint32_t c_ss = crc32_bytes(g_ss_dec, KEM_SS_BYTES);

  /* Tamper test: flip 1 bit of ciphertext -> implicit rejection must yield a different shared secret */
  g_ct[0] ^= 0x01u;
  int rc3 = kem_dec(g_ss_bad, g_ct, g_sk);
  int rej_ok = (rc3 == 0 && memcmp(g_ss_enc, g_ss_bad, KEM_SS_BYTES) != 0);

  print_row("KeyGen", &s_kg);
  print_row("Encaps", &s_enc);
  print_row("Decaps", &s_dec);

  uart_puts("  CRC pk="); uart_put_hex(c_pk);
  uart_puts(" ct=");      uart_put_hex(c_ct);
  uart_puts(" ss=");      uart_put_hex(c_ss);
  uart_puts(" | ss_ok="); uart_put_dec((uint32_t)ss_ok);
  uart_puts(" rej_ok=");  uart_put_dec((uint32_t)rej_ok);
  uart_puts("\r\n");

  if (ss_ok && rej_ok) {
    uart_puts("[PQC] " KEM_NAME " PASS!\r\n");
    return 0;
  }
  uart_puts("[PQC] " KEM_NAME " FAIL!\r\n");
  return 1;
}
#endif
