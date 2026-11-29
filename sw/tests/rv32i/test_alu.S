#include "test_macros.h"

TEST_HEADER
    # 1. ADDI / negative immediates / x0 immutability
    addi x0, x0, 123
    EXPECT_EQ(x0, 0, 1)

    addi x1, x0, 42
    EXPECT_EQ(x1, 42, 2)
    addi x2, x1, -100
    EXPECT_EQ(x2, -58, 3)

    # 2. ADD / SUB with overflow wrap-around
    li x3, 0x7fffffff
    addi x4, x3, 1
    EXPECT_EQ(x4, 0x80000000, 4)
    sub x5, x4, x3
    EXPECT_EQ(x5, 1, 5)
    add x6, x4, x4
    EXPECT_EQ(x6, 0, 6)

    # 3. Logical ops: XOR/XORI, OR/ORI, AND/ANDI
    li x1, 0x55aa33cc
    li x2, 0x0f0f0f0f
    xor x3, x1, x2
    EXPECT_EQ(x3, 0x5aa53cc3, 7)
    or  x3, x1, x2
    EXPECT_EQ(x3, 0x5faf3fcf, 8)
    and x3, x1, x2
    EXPECT_EQ(x3, 0x050a030c, 9)
    xori x4, x0, -1
    EXPECT_EQ(x4, 0xffffffff, 10)
    ori  x5, x0, 0x3a5
    EXPECT_EQ(x5, 0x3a5, 11)
    andi x6, x5, 0x0ff
    EXPECT_EQ(x6, 0xa5, 12)

    # 4. Shifts: SLLI, SRLI, SRAI, SLL, SRL, SRA
    li x1, 0x80000001
    slli x2, x1, 1
    EXPECT_EQ(x2, 0x00000002, 13)
    srli x2, x1, 1
    EXPECT_EQ(x2, 0x40000000, 14)
    srai x2, x1, 1
    EXPECT_EQ(x2, 0xc0000000, 15)
    srai x2, x1, 31
    EXPECT_EQ(x2, 0xffffffff, 16)
    srli x2, x1, 31
    EXPECT_EQ(x2, 0x00000001, 17)

    # Register shift only uses lower 5 bits of rs2
    li x3, 35 # 35 & 31 = 3
    li x1, 0x80000008
    sll x2, x1, x3
    EXPECT_EQ(x2, 0x00000040, 18)
    srl x2, x1, x3
    EXPECT_EQ(x2, 0x10000001, 19)
    sra x2, x1, x3
    EXPECT_EQ(x2, 0xf0000001, 20)

    # 5. Comparisons: SLT, SLTU, SLTI, SLTIU
    li x1, -1          # 0xffffffff
    li x2, 1
    slt  x3, x1, x2    # -1 < 1 => 1
    EXPECT_EQ(x3, 1, 21)
    sltu x3, x1, x2    # 0xffffffff < 1 => 0
    EXPECT_EQ(x3, 0, 22)
    sltu x3, x2, x1    # 1 < 0xffffffff => 1
    EXPECT_EQ(x3, 1, 23)
    slti x3, x1, 0     # -1 < 0 => 1
    EXPECT_EQ(x3, 1, 24)
    sltiu x3, x0, 1    # 0 < 1 => 1
    EXPECT_EQ(x3, 1, 25)
    sltiu x3, x2, -1   # 1 < 0xffffffff => 1 (sign-extended imm)
    EXPECT_EQ(x3, 1, 26)

    # 6. LUI & AUIPC
    lui x1, 0xabcde
    EXPECT_EQ(x1, 0xabcde000, 27)
auipc_pc:
    auipc x2, 0
    la    x3, auipc_pc
    sub   x4, x2, x3
    EXPECT_EQ(x4, 0, 28)

    TEST_PASS
