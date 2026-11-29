#include "test_macros.h"

TEST_HEADER
    la s0, data_buf

    # SW / LW
    li t0, 0xdeadbeef
    sw t0, 0(s0)
    lw t1, 0(s0)
    EXPECT_EQ(t1, 0xdeadbeef, 1)

    # LB / LBU at all 4 byte offsets (little-endian: 0:ef, 1:be, 2:ad, 3:de)
    lb  t1, 0(s0)
    EXPECT_EQ(t1, 0xffffffef, 2)
    lbu t1, 0(s0)
    EXPECT_EQ(t1, 0x000000ef, 3)

    lb  t1, 1(s0)
    EXPECT_EQ(t1, 0xffffffbe, 4)
    lbu t1, 1(s0)
    EXPECT_EQ(t1, 0x000000be, 5)

    lb  t1, 2(s0)
    EXPECT_EQ(t1, 0xffffffad, 6)
    lbu t1, 2(s0)
    EXPECT_EQ(t1, 0x000000ad, 7)

    lb  t1, 3(s0)
    EXPECT_EQ(t1, 0xffffffde, 8)
    lbu t1, 3(s0)
    EXPECT_EQ(t1, 0x000000de, 9)

    # LH / LHU at offsets 0 and 2
    lh  t1, 0(s0)
    EXPECT_EQ(t1, 0xffffbeef, 10)
    lhu t1, 0(s0)
    EXPECT_EQ(t1, 0x0000beef, 11)

    lh  t1, 2(s0)
    EXPECT_EQ(t1, 0xffffdead, 12)
    lhu t1, 2(s0)
    EXPECT_EQ(t1, 0x0000dead, 13)

    # SB at all 4 offsets
    li t0, 0x12
    sb t0, 4(s0)
    li t0, 0x34
    sb t0, 5(s0)
    li t0, 0x56
    sb t0, 6(s0)
    li t0, 0x78
    sb t0, 7(s0)
    lw t1, 4(s0)
    EXPECT_EQ(t1, 0x78563412, 14)

    # Positive sign-extension check for LB/LH
    lb t1, 7(s0)
    EXPECT_EQ(t1, 0x00000078, 15)
    lh t1, 6(s0)
    EXPECT_EQ(t1, 0x00007856, 16)

    # SH at offsets 0 and 2
    li t0, 0x8001
    sh t0, 8(s0)
    li t0, 0x7ffe
    sh t0, 10(s0)
    lw t1, 8(s0)
    EXPECT_EQ(t1, 0x7ffe8001, 17)
    lh t1, 8(s0)
    EXPECT_EQ(t1, 0xffff8001, 18)
    lh t1, 10(s0)
    EXPECT_EQ(t1, 0x00007ffe, 19)

    # Negative immediate offset test
    addi s1, s0, 12
    lw t1, -4(s1)
    EXPECT_EQ(t1, 0x7ffe8001, 20)

    TEST_PASS

.section .data
.align 4
data_buf:
    .word 0, 0, 0, 0
