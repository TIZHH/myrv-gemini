#include <stddef.h>
#include <stdint.h>
#include "runtime.h"

/* Minimal freestanding libc + deterministic fixed-pool malloc/free for PQClean on bare-metal MyRV */

void *memcpy(void *dst, const void *src, size_t n) {
  uint8_t       *d = (uint8_t *)dst;
  const uint8_t *s = (const uint8_t *)src;
#if defined(__riscv) && defined(USE_HW_KECCAK)
  if (((((uintptr_t)d) | ((uintptr_t)s)) & 3u) == 0u) {
    uint32_t       *dw = (uint32_t *)(void *)d;
    const uint32_t *sw = (const uint32_t *)(const void *)s;
    size_t nw = n >> 2;
    while (nw--) *dw++ = *sw++;
    d = (uint8_t *)dw;
    s = (const uint8_t *)sw;
    n &= 3u;
  }
#endif
  while (n--) *d++ = *s++;
  return dst;
}

void *memmove(void *dst, const void *src, size_t n) {
  uint8_t       *d = (uint8_t *)dst;
  const uint8_t *s = (const uint8_t *)src;
  if (d < s) {
    while (n--) *d++ = *s++;
  } else if (d > s) {
    d += n;
    s += n;
    while (n--) *--d = *--s;
  }
  return dst;
}

void *memset(void *dst, int c, size_t n) {
  uint8_t *d = (uint8_t *)dst;
  while (n--) *d++ = (uint8_t)c;
  return dst;
}

int memcmp(const void *a, const void *b, size_t n) {
  const uint8_t *pa = (const uint8_t *)a;
  const uint8_t *pb = (const uint8_t *)b;
  while (n--) {
    if (*pa != *pb) return (int)*pa - (int)*pb;
    pa++;
    pb++;
  }
  return 0;
}

/* Fixed-slot pool allocator for PQClean incremental SHAKE contexts (208 bytes each) */
#define POOL_SLOTS     32
#define POOL_SLOT_SIZE 256

static uint64_t g_pool_mem[POOL_SLOTS][POOL_SLOT_SIZE / 8];
static uint8_t  g_pool_used[POOL_SLOTS];

void *malloc(size_t size) {
  if (size == 0 || size > POOL_SLOT_SIZE) return NULL;
  for (int i = 0; i < POOL_SLOTS; ++i) {
    if (!g_pool_used[i]) {
      g_pool_used[i] = 1;
      return (void *)g_pool_mem[i];
    }
  }
  return NULL;
}

void free(void *ptr) {
  if (!ptr) return;
  uintptr_t base = (uintptr_t)g_pool_mem;
  uintptr_t addr = (uintptr_t)ptr;
  if (addr >= base && addr < base + sizeof(g_pool_mem)) {
    size_t idx = (addr - base) / POOL_SLOT_SIZE;
    g_pool_used[idx] = 0;
  }
}

void exit(int status) {
  uart_puts("[PQC] FATAL exit=");
  uart_put_sdec(status);
  uart_puts("\r\n");
  fpga_set_led(2u);
  for (;;) {}
}

uint32_t g_ntt_hw_profile = 0u;

#ifdef PQC_PROFILE
uint64_t g_prof_keccak_cyc   = 0;
uint32_t g_prof_keccak_calls = 0;
uint64_t g_prof_ntt_cyc      = 0;
uint32_t g_prof_ntt_calls    = 0;
#endif
