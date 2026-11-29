#include "../rv32i/test_macros.h"

TEST_HEADER
    # ------------------------------------------------------------
    # 1. MUL (lower 32 bits)
    # ------------------------------------------------------------
    li  a0, 7
    li  a1, 6
    mul a2, a0, a1
    EXPECT_EQ(a2, 42, 1)

    li  a0, -7
    li  a1, 6
    mul a2, a0, a1
    EXPECT_EQ(a2, -42, 2)

    li  a0, 0x12345678
    li  a1, 0x9abcdef0
    mul a2, a0, a1
    EXPECT_EQ(a2, 0x242d2080, 3)

    # Back-to-back forwarding immediately after multi-cycle MUL
    li  a0, 12
    li  a1, 10
    mul a2, a0, a1
    addi a3, a2, 5
    EXPECT_EQ(a3, 125, 4)

    # ------------------------------------------------------------
    # 2. MULH / MULHSU / MULHU (upper 32 bits)
    # ------------------------------------------------------------
    li    a0, 0x80000000    # -2^31
    li    a1, 0xffffffff    # -1 (signed) / 2^32-1 (unsigned)
    mulh  a2, a0, a1        # (-2^31)*(-1) = +2^31 => hi = 0
    EXPECT_EQ(a2, 0x00000000, 5)
    mulhsu a2, a0, a1       # (-2^31)*(2^32-1) = -2^63 + 2^31 => hi = 0x80000000
    EXPECT_EQ(a2, 0x80000000, 6)
    mulhu a2, a0, a1        # (2^31)*(2^32-1) = 2^63 - 2^31 => hi = 0x7fffffff
    EXPECT_EQ(a2, 0x7fffffff, 7)

    li    a0, -100000
    li    a1, 100000
    mulh  a2, a0, a1        # -10^10 = 0xfffffffd_abf41c00
    EXPECT_EQ(a2, 0xfffffffd, 8)

    li    a0, 0xffffffff
    li    a1, 0xffffffff
    mulhu a2, a0, a1        # (2^32-1)^2 = 0xfffffffe_00000001
    EXPECT_EQ(a2, 0xfffffffe, 9)

    # ------------------------------------------------------------
    # 3. DIV / REM (signed) & corner cases
    # ------------------------------------------------------------
    li  a0, 100
    li  a1, 7
    div a2, a0, a1
    rem a3, a0, a1
    EXPECT_EQ(a2, 14, 10)
    EXPECT_EQ(a3, 2, 11)

    li  a0, -100
    li  a1, 7
    div a2, a0, a1
    rem a3, a0, a1
    EXPECT_EQ(a2, -14, 12)
    EXPECT_EQ(a3, -2, 13)

    li  a0, 100
    li  a1, -7
    div a2, a0, a1
    rem a3, a0, a1
    EXPECT_EQ(a2, -14, 14)
    EXPECT_EQ(a3, 2, 15)

    li  a0, -100
    li  a1, -7
    div a2, a0, a1
    rem a3, a0, a1
    EXPECT_EQ(a2, 14, 16)
    EXPECT_EQ(a3, -2, 17)

    # RISC-V spec: division by zero
    li  a0, 12345
    li  a1, 0
    div a2, a0, a1
    rem a3, a0, a1
    EXPECT_EQ(a2, 0xffffffff, 18)
    EXPECT_EQ(a3, 12345, 19)

    # RISC-V spec: signed overflow INT_MIN / -1
    li  a0, 0x80000000
    li  a1, -1
    div a2, a0, a1
    rem a3, a0, a1
    EXPECT_EQ(a2, 0x80000000, 20)
    EXPECT_EQ(a3, 0, 21)

    # ------------------------------------------------------------
    # 4. DIVU / REMU (unsigned) & corner cases
    # ------------------------------------------------------------
    li   a0, 0x80000000
    li   a1, 3
    divu a2, a0, a1
    remu a3, a0, a1
    EXPECT_EQ(a2, 0x2aaaaaaa, 22)
    EXPECT_EQ(a3, 2, 23)

    li   a0, 0xdeadbeef
    li   a1, 0
    divu a2, a0, a1
    remu a3, a0, a1
    EXPECT_EQ(a2, 0xffffffff, 24)
    EXPECT_EQ(a3, 0xdeadbeef, 25)

    # ------------------------------------------------------------
    # 5. Zicsr scratchpad test (mscratch = 0x340, matches Spike!)
    # ------------------------------------------------------------
    li    a0, 0x12345678
    csrrw a1, 0x340, a0
    csrrs a2, 0x340, x0
    EXPECT_EQ(a2, 0x12345678, 26)
    li    a0, 0x0000000f
    csrrs a3, 0x340, a0
    EXPECT_EQ(a3, 0x12345678, 27)
    csrrs a4, 0x340, x0
    EXPECT_EQ(a4, 0x1234567f, 28)
    csrrc a5, 0x340, a0
    csrrs a6, 0x340, x0
    EXPECT_EQ(a6, 0x12345670, 29)

    TEST_PASS
