#ifndef MYRV_TEST_MACROS_H
#define MYRV_TEST_MACROS_H

#define TEST_HEADER \
  .section .text.init; \
  .globl _start; \
_start:

#define TEST_PASS \
  la t6, tohost; \
  li t5, 1; \
  sw t5, 0(t6); \
  fence; \
99: j 99b; \
  .section .tohost,"aw",@progbits; \
  .align 6; \
  .globl tohost; \
tohost: .word 0; \
  .globl fromhost; \
fromhost: .word 0

#define TEST_FAIL(num) \
  la t6, tohost; \
  li t5, (((num) << 1) | 1); \
  sw t5, 0(t6); \
  fence; \
98: j 98b

#define EXPECT_EQ(reg, imm_val, num) \
  li t4, imm_val; \
  beq reg, t4, 100f; \
  TEST_FAIL(num); \
100:

#endif
