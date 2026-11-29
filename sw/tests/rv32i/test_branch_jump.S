#include "test_macros.h"

TEST_HEADER
    li s0, 10
    li s1, 10
    li s2, -5
    li s3, 0x80000000

    # BEQ taken & not taken
    beq s0, s1, 1f
    TEST_FAIL(1)
1:  beq s0, s2, fail_branch

    # BNE taken & not taken
    bne s0, s2, 2f
    TEST_FAIL(2)
2:  bne s0, s1, fail_branch

    # BLT (signed): -5 < 10, 0x80000000 < -5
    blt s2, s0, 3f
    TEST_FAIL(3)
3:  blt s3, s2, 4f
    TEST_FAIL(4)
4:  blt s0, s2, fail_branch

    # BGE (signed)
    bge s0, s1, 5f
    TEST_FAIL(5)
5:  bge s0, s2, 6f
    TEST_FAIL(6)
6:  bge s2, s0, fail_branch

    # BLTU (unsigned): 10 < -5 (0xfffffffb), 10 < 0x80000000
    bltu s0, s2, 7f
    TEST_FAIL(7)
7:  bltu s0, s3, 8f
    TEST_FAIL(8)
8:  bltu s2, s0, fail_branch

    # BGEU (unsigned)
    bgeu s2, s0, 9f
    TEST_FAIL(9)
9:  bgeu s0, s1, 10f
    TEST_FAIL(10)
10: bgeu s0, s2, fail_branch

    # JAL call & return via JALR
    li a0, 20
    jal ra, add_five
    EXPECT_EQ(a0, 25, 11)

    # JALR with odd target (LSB must be cleared) & rd == rs1
    la t0, jalr_target
    addi t0, t0, 1
    jalr t0, t0, 0
after_jalr:
    TEST_FAIL(12)

jalr_target:
    la t1, after_jalr
    sub t2, t0, t1
    EXPECT_EQ(t2, 0, 13)

    # Backward loop test (sum 1..10 = 55)
    li t0, 10
    li t1, 0
loop_sum:
    add  t1, t1, t0
    addi t0, t0, -1
    bnez t0, loop_sum
    EXPECT_EQ(t1, 55, 14)

    TEST_PASS

add_five:
    addi a0, a0, 5
    ret

fail_branch:
    TEST_FAIL(99)
