#include "../rv32i/test_macros.h"

TEST_HEADER
    la   s0, amo_word
    la   s1, amo_other

    # Initialize memory words
    li   t0, 0x100
    sw   t0, 0(s0)
    li   t0, 0xdeadbeef
    sw   t0, 0(s1)

    # ------------------------------------------------------------
    # 1. LR.W / SC.W success path (with branch in between!)
    # ------------------------------------------------------------
    lr.w a0, (s0)
    EXPECT_EQ(a0, 0x100, 1)
    li   t1, 0x200
    sc.w a1, t1, (s0)
    EXPECT_EQ(a1, 0, 2)       # SC succeeded -> 0
    lw   a2, 0(s0)
    EXPECT_EQ(a2, 0x200, 3)

    # Second SC without LR must fail (-> 1) and not overwrite memory
    li   t1, 0x333
    sc.w a1, t1, (s0)
    EXPECT_EQ(a1, 1, 4)
    lw   a2, 0(s0)
    EXPECT_EQ(a2, 0x200, 5)

    # LR on s0, then SC on different address s1 -> must fail (-> 1)
    lr.w a0, (s0)
    li   t1, 0x444
    sc.w a1, t1, (s1)
    EXPECT_EQ(a1, 1, 6)
    lw   a2, 0(s1)
    EXPECT_EQ(a2, 0xdeadbeef, 7)

    # Second LR/SC sequence succeeds cleanly
    lr.w a0, (s0)
    addi t1, a0, 0x22
    sc.w a1, t1, (s0)
    EXPECT_EQ(a1, 0, 8)
    lw   a2, 0(s0)
    EXPECT_EQ(a2, 0x222, 9)

    # ------------------------------------------------------------
    # 2. All 9 AMO*.W instructions (return old value, store new)
    # ------------------------------------------------------------
    li        t0, 100
    sw        t0, 0(s0)

    # AMOSWAP.W
    li        t1, 0x12345678
    amoswap.w a0, t1, (s0)
    EXPECT_EQ(a0, 100, 10)
    lw        a1, 0(s0)
    EXPECT_EQ(a1, 0x12345678, 11)

    # AMOADD.W
    li        t1, 0x00000010
    amoadd.w  a0, t1, (s0)
    EXPECT_EQ(a0, 0x12345678, 12)
    lw        a1, 0(s0)
    EXPECT_EQ(a1, 0x12345688, 13)

    # AMOXOR.W
    li        t1, 0x000000ff
    amoxor.w  a0, t1, (s0)
    EXPECT_EQ(a0, 0x12345688, 14)
    lw        a1, 0(s0)
    EXPECT_EQ(a1, 0x12345677, 15)

    # AMOAND.W
    li        t1, 0xffff000f
    amoand.w  a0, t1, (s0)
    EXPECT_EQ(a0, 0x12345677, 16)
    lw        a1, 0(s0)
    EXPECT_EQ(a1, 0x12340007, 17)

    # AMOOR.W
    li        t1, 0x0000f000
    amoor.w   a0, t1, (s0)
    EXPECT_EQ(a0, 0x12340007, 18)
    lw        a1, 0(s0)
    EXPECT_EQ(a1, 0x1234f007, 19)

    # AMOMIN.W / AMOMAX.W (signed: -5 < 3)
    li        t0, 3
    sw        t0, 0(s0)
    li        t1, -5
    amomin.w  a0, t1, (s0)
    EXPECT_EQ(a0, 3, 20)
    lw        a1, 0(s0)
    EXPECT_EQ(a1, -5, 21)

    li        t1, 10
    amomax.w  a0, t1, (s0)
    EXPECT_EQ(a0, -5, 22)
    lw        a1, 0(s0)
    EXPECT_EQ(a1, 10, 23)

    # AMOMINU.W / AMOMAXU.W (unsigned: 0xfffffffb > 3)
    li        t0, 3
    sw        t0, 0(s0)
    li        t1, -5            # 0xfffffffb unsigned
    amominu.w a0, t1, (s0)
    EXPECT_EQ(a0, 3, 24)
    lw        a1, 0(s0)
    EXPECT_EQ(a1, 3, 25)

    amomaxu.w a0, t1, (s0)
    EXPECT_EQ(a0, 3, 26)
    lw        a1, 0(s0)
    EXPECT_EQ(a1, 0xfffffffb, 27)

    # Back-to-back RAW dependency right after AMO (tests OoO/Scalar wakeup)
    li        t0, 40
    sw        t0, 0(s0)
    li        t1, 2
    amoadd.w  a0, t1, (s0)
    addi      a2, a0, 5         # 40 + 5 = 45
    EXPECT_EQ(a2, 45, 28)
    lw        a3, 0(s0)
    EXPECT_EQ(a3, 42, 29)

    TEST_PASS

.section .data
.align 4
amo_word:
    .word 0
amo_other:
    .word 0
