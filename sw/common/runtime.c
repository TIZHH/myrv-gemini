#include "runtime.h"

void uart_puts(const char* s) {
  while (*s) {
    uart_putc(*s++);
  }
}

void uart_put_hex(uint32_t v) {
  static const char hex[] = "0123456789abcdef";
  uart_puts("0x");
  for (int i = 7; i >= 0; --i) {
    uart_putc(hex[(v >> (i * 4)) & 0xFu]);
  }
}

void uart_put_hex64(uint64_t v) {
  static const char hex[] = "0123456789abcdef";
  uart_puts("0x");
  for (int i = 15; i >= 0; --i) {
    uart_putc(hex[(v >> (i * 4)) & 0xFu]);
  }
}

/* Division-free base-10 print so it works even on pure RV32I (Phase 1 / 2a) */
void uart_put_dec(uint32_t v) {
  static const uint32_t pow10[] = {
    1000000000u, 100000000u, 10000000u, 1000000u, 100000u,
    10000u, 1000u, 100u, 10u, 1u
  };
  int started = 0;
  for (int i = 0; i < 10; ++i) {
    uint32_t p = pow10[i];
    uint32_t d = 0;
    while (v >= p) {
      v -= p;
      d++;
    }
    if (d != 0 || started || i == 9) {
      uart_putc((char)('0' + d));
      started = 1;
    }
  }
}

void uart_put_dec64(uint64_t v) {
  static const uint64_t pow10[] = {
    10000000000000000000ULL, 1000000000000000000ULL, 100000000000000000ULL,
    10000000000000000ULL,    1000000000000000ULL,    100000000000000ULL,
    10000000000000ULL,       1000000000000ULL,       100000000000ULL,
    10000000000ULL,          1000000000ULL,          100000000ULL,
    10000000ULL,             1000000ULL,             100000ULL,
    10000ULL,                1000ULL,                100ULL,
    10ULL,                   1ULL
  };
  int started = 0;
  for (int i = 0; i < 20; ++i) {
    uint64_t p = pow10[i];
    uint32_t d = 0;
    while (v >= p) {
      v -= p;
      d++;
    }
    if (d != 0 || started || i == 19) {
      uart_putc((char)('0' + d));
      started = 1;
    }
  }
}

void uart_put_sdec(int32_t v) {
  if (v < 0) {
    uart_putc('-');
    uart_put_dec((uint32_t)(-(v + 1)) + 1u);
  } else {
    uart_put_dec((uint32_t)v);
  }
}
