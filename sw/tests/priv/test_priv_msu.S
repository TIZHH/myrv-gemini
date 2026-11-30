#include "../rv32i/test_macros.h"

TEST_HEADER
    # Open PMP region 0 (all physical memory RWX) so Spike permits S/U-mode access
    li   t0, 0x3fffffff
    csrw 0x3b0, t0          # pmpaddr0
    li   t0, 0x0f           # TOR + R + W + X
    csrw 0x3a0, t0          # pmpcfg0

    # Install M-mode and S-mode trap vectors
    la   t0, m_trap_handler
    csrw mtvec, t0
    la   t0, s_trap_handler
    csrw stvec, t0

    # Delegate U-mode ECALL (cause 8) and Illegal Instruction (cause 2) to S-mode
    li   t0, (1 << 8) | (1 << 2)
    csrw medeleg, t0

    # Drop from M-mode -> S-mode via MRET (MPP = 1 -> 0x800)
    li   t0, 0x00000800
    csrw mstatus, t0
    la   t0, s_mode_entry
    csrw mepc, t0
    mret

# ------------------------------------------------------------
# S-Mode Kernel Code
# ------------------------------------------------------------
.align 4
s_mode_entry:
    # Verify S-mode CSR read/write & SFENCE.VMA
    li   t0, 0x5a5a1234
    csrw sscratch, t0
    csrr s0, sscratch
    EXPECT_EQ(s0, 0x5a5a1234, 1)
    sfence.vma

    # Drop from S-mode -> U-mode via SRET (SPP = 0)
    li   t0, 0x00000100
    csrc sstatus, t0        # clear SPP -> U-mode
    la   t0, u_mode_entry
    csrw sepc, t0
    sret

# ------------------------------------------------------------
# U-Mode User Application Code
# ------------------------------------------------------------
.align 4
u_mode_entry:
    # 1. Syscall from U-mode -> delegated to S-mode (scause == 8)
    li   a7, 1
    li   a0, 50
    ecall
    EXPECT_EQ(a0, 150, 2)   # S-mode handler adds 100
    EXPECT_EQ(s1, 8, 3)     # scause == 8 (ECALL from U-mode)

    # 2. Privilege violation in U-mode: reading mstatus -> delegated Illegal Inst (scause == 2)
    li   s1, 0
    csrr t0, mstatus
    EXPECT_EQ(s1, 2, 4)     # scause == 2

    # 3. Privilege violation in U-mode: executing SRET -> delegated Illegal Inst (scause == 2)
    li   s1, 0
    sret
    EXPECT_EQ(s1, 2, 5)     # scause == 2

    # 4. Ask S-mode to escalate to M-mode via S-mode ECALL (mcause == 9)
    li   a7, 99
    ecall

    # Should never reach here
    TEST_FAIL(6)

# ------------------------------------------------------------
# S-Mode Trap Handler (handles delegated U-ECALL & Illegal Inst)
# ------------------------------------------------------------
.align 4
s_trap_handler:
    csrr s1, scause
    csrr t0, sepc

    li   t1, 8
    beq  s1, t1, s_handle_uecall
    li   t1, 2
    beq  s1, t1, s_handle_illegal
    TEST_FAIL(7)

s_handle_uecall:
    li   t1, 99
    beq  a7, t1, s_escalate_m
    addi a0, a0, 100
    addi t0, t0, 4
    csrw sepc, t0
    sret

s_handle_illegal:
    # Skip offending 32-bit instruction and resume U-mode
    addi t0, t0, 4
    csrw sepc, t0
    sret

s_escalate_m:
    # S-mode ECALL -> traps to M-mode (cause 9 is NOT delegated!)
    li   a0, 777
    ecall
    TEST_FAIL(8)

# ------------------------------------------------------------
# M-Mode Trap Handler (receives S-mode ECALL, mcause == 9)
# ------------------------------------------------------------
.align 4
m_trap_handler:
    csrr s2, mcause
    EXPECT_EQ(s2, 9, 9)
    EXPECT_EQ(a0, 777, 10)
    # Verify mstatus.MPP == 1 (came from S-mode -> bits [12:11] = 0x800)
    csrr t0, mstatus
    li   t1, 0x1800
    and  t0, t0, t1
    EXPECT_EQ(t0, 0x800, 11)
    TEST_PASS
