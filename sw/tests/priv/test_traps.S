#include "../rv32i/test_macros.h"

TEST_HEADER
    # Install M-mode trap handler
    la   t0, trap_handler
    csrw mtvec, t0

    # Verify mstatus resets to 0
    csrr s0, mstatus
    EXPECT_EQ(s0, 0, 1)

    # ------------------------------------------------------------
    # 1. ECALL syscall test (a7 = 42, handler adds 100 -> a0 = 142)
    # ------------------------------------------------------------
    li   a7, 42
    li   a0, 0
    ecall
    EXPECT_EQ(a0, 142, 2)
    EXPECT_EQ(s1, 11, 3)   # mcause == 11 (Environment call from M-mode)

    # After MRET, MPIE=1 (0x80), MIE=0
    csrr s0, mstatus
    EXPECT_EQ(s0, 0x80, 4)

    # ------------------------------------------------------------
    # 2. EBREAK test (mcause == 3, mtval == faulting PC)
    # ------------------------------------------------------------
ebreak_pc:
    ebreak
    EXPECT_EQ(s1, 3, 5)
    la   t0, ebreak_pc
    sub  t1, s2, t0
    EXPECT_EQ(t1, 0, 6)    # mtval matched ebreak PC

    # ------------------------------------------------------------
    # 3. Illegal instruction trap (mcause == 2, mtval == 0xffffffff)
    # ------------------------------------------------------------
    .word 0xffffffff
    EXPECT_EQ(s1, 2, 7)
    EXPECT_EQ(s2, 0xffffffff, 8)

    # ------------------------------------------------------------
    # 4. Sequential ECALLs verify pipeline flush & MRET recovery
    # ------------------------------------------------------------
    li   a7, 10
    ecall
    EXPECT_EQ(a0, 110, 9)
    li   a7, 23
    ecall
    EXPECT_EQ(a0, 123, 10)

    TEST_PASS

.align 4
trap_handler:
    csrr s1, mcause
    csrr s2, mtval
    csrr t0, mepc

    # If ECALL (cause == 11), compute a0 = a7 + 100
    li   t1, 11
    bne  s1, t1, 1f
    addi a0, a7, 100
1:
    # Advance mepc past trapping 32-bit instruction and return
    addi t0, t0, 4
    csrw mepc, t0
    mret
