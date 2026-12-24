#ifndef MYRV_RUNTIME_H
#define MYRV_RUNTIME_H

#include <stdint.h>

#define UART_TX_ADDR    0x10000000u
#define UART_RX_ADDR    0x10000000u
#define UART_LSR_ADDR   0x10000005u
#define UART_LSR_RX_RDY 0x01u
#define UART_LSR_TX_RDY 0x60u

/* FPGA Board Control / Discovery MMIO (Uart.scala) */
#define FPGA_LED_ADDR   0x10000010u
#define FPGA_INFO_ADDR  0x10000014u

static inline void uart_putc(char c) {
  *(volatile uint8_t*)UART_TX_ADDR = (uint8_t)c;
}

static inline int uart_rx_ready(void) {
  return (*(volatile uint8_t*)UART_LSR_ADDR & UART_LSR_RX_RDY) != 0u;
}

static inline uint8_t uart_getc(void) {
  while (!uart_rx_ready()) {}
  return *(volatile uint8_t*)UART_RX_ADDR;
}

static inline int uart_getc_nonblock(void) {
  if (!uart_rx_ready()) return -1;
  return (int)(*(volatile uint8_t*)UART_RX_ADDR);
}

static inline void fpga_set_led(uint32_t status) {
  *(volatile uint32_t*)FPGA_LED_ADDR = status;
}

static inline uint32_t fpga_soc_info(void) {
  return *(volatile uint32_t*)FPGA_INFO_ADDR;
}

static inline uint32_t fpga_ram_kb(void) {
  return fpga_soc_info() & 0xFFFFu;
}

static inline uint32_t fpga_cache_kb(void) {
  return (fpga_soc_info() >> 16) & 0xFFu;
}

static inline int fpga_is_ooo(void) {
  return ((fpga_soc_info() >> 24) & 1u) != 0u;
}

void uart_puts(const char* s);
void uart_put_hex(uint32_t v);
void uart_put_hex64(uint64_t v);
void uart_put_dec(uint32_t v);
void uart_put_dec64(uint64_t v);
void uart_put_sdec(int32_t v);

/* Standard & custom CSR performance counters (active starting Phase 2b) */
static inline uint32_t rd_mcycle(void) {
  uint32_t v;
  __asm__ volatile("csrr %0, 0xB00" : "=r"(v));
  return v;
}

static inline uint32_t rd_mcycleh(void) {
  uint32_t v;
  __asm__ volatile("csrr %0, 0xB80" : "=r"(v));
  return v;
}

static inline uint64_t rd_mcycle64(void) {
  uint32_t hi0, lo, hi1;
  do {
    hi0 = rd_mcycleh();
    lo  = rd_mcycle();
    hi1 = rd_mcycleh();
  } while (hi0 != hi1);
  return ((uint64_t)hi0 << 32) | (uint64_t)lo;
}

static inline uint32_t rd_minstret(void) {
  uint32_t v;
  __asm__ volatile("csrr %0, 0xB02" : "=r"(v));
  return v;
}

static inline uint32_t rd_minstreth(void) {
  uint32_t v;
  __asm__ volatile("csrr %0, 0xB82" : "=r"(v));
  return v;
}

static inline uint64_t rd_minstret64(void) {
  uint32_t hi0, lo, hi1;
  do {
    hi0 = rd_minstreth();
    lo  = rd_minstret();
    hi1 = rd_minstreth();
  } while (hi0 != hi1);
  return ((uint64_t)hi0 << 32) | (uint64_t)lo;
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
