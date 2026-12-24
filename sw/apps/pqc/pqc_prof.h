#ifndef MYRV_PQC_PROF_H
#define MYRV_PQC_PROF_H

#include <stdint.h>

#if defined(__riscv) && defined(PQC_PROFILE)
#include "runtime.h"

extern uint64_t g_prof_keccak_cyc;
extern uint32_t g_prof_keccak_calls;
extern uint64_t g_prof_ntt_cyc;
extern uint32_t g_prof_ntt_calls;

static inline void pqc_prof_reset(void) {
  g_prof_keccak_cyc   = 0;
  g_prof_keccak_calls = 0;
  g_prof_ntt_cyc      = 0;
  g_prof_ntt_calls    = 0;
}

#define PQC_PROF_KECCAK_ENTER() uint64_t _pk_t0 = rd_mcycle64()
#define PQC_PROF_KECCAK_EXIT()  do { g_prof_keccak_cyc += (rd_mcycle64() - _pk_t0); g_prof_keccak_calls++; } while (0)
#define PQC_PROF_NTT_ENTER()    uint64_t _pn_t0 = rd_mcycle64()
#define PQC_PROF_NTT_EXIT()     do { g_prof_ntt_cyc += (rd_mcycle64() - _pn_t0); g_prof_ntt_calls++; } while (0)

#else
static inline void pqc_prof_reset(void) {}
#define PQC_PROF_KECCAK_ENTER() ((void)0)
#define PQC_PROF_KECCAK_EXIT()  ((void)0)
#define PQC_PROF_NTT_ENTER()    ((void)0)
#define PQC_PROF_NTT_EXIT()     ((void)0)
#endif

#endif
