#include "../../common/runtime.h"

static int32_t fib(int32_t n) {
  int32_t a = 0, b = 1;
  for (int32_t i = 0; i < n; ++i) {
    int32_t t = a + b;
    a = b;
    b = t;
  }
  return a;
}

static void bubble_sort(int32_t* arr, int n) {
  for (int i = 0; i < n - 1; ++i) {
    for (int j = 0; j < n - 1 - i; ++j) {
      if (arr[j] > arr[j + 1]) {
        int32_t tmp = arr[j];
        arr[j]      = arr[j + 1];
        arr[j + 1]  = tmp;
      }
    }
  }
}

int main(void) {
  uart_puts("[hello_c] MyRV RV32I bare-metal C test\n");

  int32_t f20 = fib(20);
  uart_puts("fib(20) = ");
  uart_put_sdec(f20);
  uart_puts("\n");
  if (f20 != 6765) return 1;

  int32_t arr[8] = {42, -7, 13, 0, -100, 99, 7, 13};
  bubble_sort(arr, 8);

  const int32_t expected[8] = {-100, -7, 0, 7, 13, 13, 42, 99};
  uart_puts("sorted  = ");
  for (int i = 0; i < 8; ++i) {
    uart_put_sdec(arr[i]);
    if (i < 7) uart_puts(", ");
    if (arr[i] != expected[i]) return 2 + i;
  }
  uart_puts("\n[hello_c] OK!\n");
  return 0;
}
