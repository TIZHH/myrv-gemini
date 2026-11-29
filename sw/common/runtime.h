#ifndef MYRV_RUNTIME_H
#define MYRV_RUNTIME_H

#include <stdint.h>

#define UART_TX_ADDR 0x10000000u

static inline void uart_putc(char c) {
  *(volatile uint8_t*)UART_TX_ADDR = (uint8_t)c;
}

void uart_puts(const char* s);
void uart_put_hex(uint32_t v);
void uart_put_dec(uint32_t v);
void uart_put_sdec(int32_t v);

/* Standard & custom CSR performance counters (active starting Phase 2b) */
static inline uint32_t rd_mcycle(void) {
  uint32_t v;
  __asm__ volatile("csrr %0, 0xB00" : "=r"(v));
  return v;
}

static inline uint32_t rd_minstret(void) {
  uint32_t v;
  __asm__ volatile("csrr %0, 0xB02" : "=r"(v));
  return v;
}

static inline uint32_t rd_mhpm3(void) {
  uint32_t v;
  __asm__ volatile("csrr %0, 0xB03" : "=r"(v));
  return v;
}

static inline uint32_t rd_mhpm4(void) {
  uint32_t v;
  __asm__ volatile("csrr %0, 0xB04" : "=r"(v));
  return v;
}

static inline uint32_t rd_mhpm5(void) {
  uint32_t v;
  __asm__ volatile("csrr %0, 0xB05" : "=r"(v));
  return v;
}

static inline uint32_t rd_mhpm6(void) {
  uint32_t v;
  __asm__ volatile("csrr %0, 0xB06" : "=r"(v));
  return v;
}

static inline uint32_t rd_mhpm7(void) {
  uint32_t v;
  __asm__ volatile("csrr %0, 0xB07" : "=r"(v));
  return v;
}

static inline uint32_t rd_mhpm8(void) {
  uint32_t v;
  __asm__ volatile("csrr %0, 0xB08" : "=r"(v));
  return v;
}

static inline uint32_t rd_mhpm9(void) {
  uint32_t v;
  __asm__ volatile("csrr %0, 0xB09" : "=r"(v));
  return v;
}

#endif
