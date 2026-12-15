#include "../../sw/common/runtime.h"

extern int hello_main(void);
extern volatile uint32_t tohost;

int main(void) {
  int result = hello_main();
  tohost = ((uint32_t)result << 1) | 1u;
  __asm__ volatile("fence" ::: "memory");
  // Repeat the result so opening the server terminal after programming works.
  for (;;) {
    uart_puts(result ? "\r\nMyRV Phase7 FAIL\r\n" : "\r\nMyRV Phase7 OK\r\n");
    uint32_t start = rd_mcycle();
    while ((uint32_t)(rd_mcycle() - start) < 10000000u) {}
  }
}
