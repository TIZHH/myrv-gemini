#include "../rv32i/test_macros.h"

# Sv32 PTE flag bits: V=1, R=2, W=4, X=8, U=16, G=32, A=64, D=128
#define PTE_V   0x01
#define PTE_R   0x02
#define PTE_W   0x04
#define PTE_X   0x08
#define PTE_U   0x10
#define PTE_A   0x40
#define PTE_D   0x80

TEST_HEADER
    # Open PMP all-memory RWX so Spike allows S/U-mode access
    li   t0, 0x3fffffff
    csrw 0x3b0, t0
    li   t0, 0x0f
    csrw 0x3a0, t0

    # Install M-mode & S-mode trap vectors
    la   t0, m_trap_handler
    csrw mtvec, t0
    la   t0, s_trap_handler
    csrw stvec, t0

    # Delegate U-ECALL(8), Inst PF(12), Load PF(13), Store PF(15) to S-mode
    li   t0, (1 << 8) | (1 << 12) | (1 << 13) | (1 << 15)
    csrw medeleg, t0

    # ------------------------------------------------------------
    # Build Sv32 Page Tables in M-mode:
    #   VPN1[0x200] (VA 0x8000_0000..0x803F_FFFF) -> 4 MiB Superpage (S-mode RWX, U=0)
    #   VPN1[0x001] (VA 0x0040_0000..0x007F_FFFF) -> pointer to l0_pt
    #     l0_pt[0] (VA 0x0040_0000) -> page_rw_phys   (U, RW, A|D)
    #     l0_pt[1] (VA 0x0040_1000) -> page_ro_phys   (U, R,  A)   [read-only!]
    #     l0_pt[2] (VA 0x0040_2000) -> page_code_phys (U, RX, A)   [user code!]
    #     l0_pt[3] (VA 0x0040_3000) -> 0 (unmapped!)
    # ------------------------------------------------------------
    la   s0, root_pt
    la   s1, l0_pt

    # 1. Superpage PTE at root_pt[512] (offset 512*4 = 2048) for 0x8000_0000
    li   t0, (0x80000 << 10) | PTE_V | PTE_R | PTE_W | PTE_X | PTE_A | PTE_D
    li   t1, 2048
    add  t2, s0, t1
    sw   t0, 0(t2)

    # 2. Non-leaf PTE at root_pt[1] (offset 4) pointing to l0_pt
    srli t0, s1, 12
    slli t0, t0, 10
    ori  t0, t0, PTE_V
    sw   t0, 4(s0)

    # 3. l0_pt[0]: VA 0x0040_0000 -> page_rw_phys (U + R + W + A + D)
    la   t3, page_rw_phys
    li   t4, 0x11223344
    sw   t4, 0(t3)
    srli t0, t3, 12
    slli t0, t0, 10
    ori  t0, t0, (PTE_V | PTE_R | PTE_W | PTE_U | PTE_A | PTE_D)
    sw   t0, 0(s1)

    # 4. l0_pt[1]: VA 0x0040_1000 -> page_ro_phys (U + R + A, NO W!)
    la   t3, page_ro_phys
    li   t4, 0x55667788
    sw   t4, 0(t3)
    srli t0, t3, 12
    slli t0, t0, 10
    ori  t0, t0, (PTE_V | PTE_R | PTE_U | PTE_A)
    sw   t0, 4(s1)

    # 5. l0_pt[2]: VA 0x0040_2000 -> page_code_phys (U + R + X + A)
    #    Copy user_code_template (16 words) into page_code_phys
    la   t3, page_code_phys
    la   t4, user_code_template
    li   t5, 24
1:
    lw   t6, 0(t4)
    sw   t6, 0(t3)
    addi t4, t4, 4
    addi t3, t3, 4
    addi t5, t5, -1
    bnez t5, 1b
    fence                   # flush dirty write-back D-Cache lines before I-Cache fetches user code!

    la   t3, page_code_phys
    srli t0, t3, 12
    slli t0, t0, 10
    ori  t0, t0, (PTE_V | PTE_R | PTE_X | PTE_U | PTE_A)
    sw   t0, 8(s1)

    # 6. l0_pt[3]: VA 0x0040_3000 -> 0 (unmapped)
    sw   zero, 12(s1)

    # Drop M-mode -> S-mode via MRET (MPP = 1 -> 0x800)
    li   t0, 0x00000800
    csrw mstatus, t0
    la   t0, s_mode_start
    csrw mepc, t0
    mret

# ------------------------------------------------------------
# S-Mode Kernel: enable Sv32, test SUM, then drop to U-mode at VA 0x0040_2000
# ------------------------------------------------------------
.align 4
s_mode_start:
    # Enable Sv32: satp = (1 << 31) | (root_pt >> 12)
    la   t0, root_pt
    srli t0, t0, 12
    li   t1, 0x80000000
    or   t0, t0, t1
    csrw satp, t0
    sfence.vma

    # Enable sstatus.SUM (bit 18 = 0x40000) so S-mode can access U-pages
    li   t0, 0x00040000
    csrs sstatus, t0

    # Read VA 0x0040_0000 -> must see 0x11223344
    li   a0, 0x00400000
    lw   a1, 0(a0)
    EXPECT_EQ(a1, 0x11223344, 1)

    # Write 0xaabbccdd via VA 0x0040_0000 -> verify visible at physical page_rw_phys!
    li   a2, 0xaabbccdd
    sw   a2, 0(a0)
    la   a3, page_rw_phys
    lw   a4, 0(a3)
    EXPECT_EQ(a4, 0xaabbccdd, 2)

    # Clear SUM & SPP, drop to U-mode at virtual address 0x0040_2000!
    li   t0, 0x00040100
    csrc sstatus, t0
    li   t0, 0x00402000
    csrw sepc, t0
    sret

# ------------------------------------------------------------
# User Code Template (copied to page_code_phys, executed at VA 0x0040_2000!)
# Must be position-independent!
# ------------------------------------------------------------
.align 4
user_code_template:
    # 1. Read VA 0x0040_0000 -> a0 = 0xaabbccdd, write back 0x13579bdf
    li   t0, 0x00400000
    lw   s2, 0(t0)
    li   t1, 0x13579bdf
    sw   t1, 0(t0)

    # 2. Read VA 0x0040_1000 (read-only) -> s3 = 0x55667788
    li   t0, 0x00401000
    lw   s3, 0(t0)

    # 3. Trigger Store Page Fault (scause=15, stval=0x0040_1000) on read-only page!
    li   s4, 0
    li   s5, 0
    sw   t1, 0(t0)

    # 4. Trigger Load Page Fault (scause=13, stval=0x8000_0000) reading S-mode kernel page!
    li   t0, 0x80000000
    lw   t2, 0(t0)

    # 5. Trigger Instruction Page Fault (scause=12, stval=0x0040_3000) jumping to unmapped page!
    li   t0, 0x00403000
    jalr ra, 0(t0)

    # 6. Return to S-mode via U-mode ECALL (scause=8)
    li   a7, 42
    ecall
    j    .

# ------------------------------------------------------------
# S-Mode Trap Handler (records Page Faults and finishes test)
# ------------------------------------------------------------
.align 4
s_trap_handler:
    csrr t0, scause
    csrr t1, stval
    csrr t2, sepc

    li   t3, 15             # Store Page Fault
    beq  t0, t3, handle_store_pf
    li   t3, 13             # Load Page Fault
    beq  t0, t3, handle_load_pf
    li   t3, 12             # Instruction Page Fault
    beq  t0, t3, handle_inst_pf
    li   t3, 8              # U-mode ECALL -> done!
    beq  t0, t3, handle_uecall
    TEST_FAIL(3)

handle_store_pf:
    # Verify stval == 0x0040_1000, set bit 0 of s4
    li   t4, 0x00401000
    bne  t1, t4, pf_bad
    ori  s4, s4, 1
    addi t2, t2, 4
    csrw sepc, t2
    sret

handle_load_pf:
    # Verify stval == 0x8000_0000, set bit 1 of s4
    li   t4, 0x80000000
    bne  t1, t4, pf_bad
    ori  s4, s4, 2
    addi t2, t2, 4
    csrw sepc, t2
    sret

handle_inst_pf:
    # Verify sepc == stval == 0x0040_3000, set bit 2 of s4, return to ra!
    li   t4, 0x00403000
    bne  t1, t4, pf_bad
    bne  t2, t4, pf_bad
    ori  s4, s4, 4
    csrw sepc, ra
    sret

pf_bad:
    TEST_FAIL(4)

handle_uecall:
    # Verify all user results & all 3 page faults (s4 == 0b111 = 7)!
    EXPECT_EQ(a7, 42, 5)
    EXPECT_EQ(s2, 0xaabbccdd, 6)
    EXPECT_EQ(s3, 0x55667788, 7)
    EXPECT_EQ(s4, 7, 8)
    la   t0, page_rw_phys
    lw   t1, 0(t0)
    EXPECT_EQ(t1, 0x13579bdf, 9)

    # Escalate to M-mode to finish cleanly
    ecall
    TEST_FAIL(10)

.align 4
m_trap_handler:
    csrr t0, mcause
    EXPECT_EQ(t0, 9, 11)
    TEST_PASS

.section .bss
.align 12
root_pt:
    .space 4096
.align 12
l0_pt:
    .space 4096
.align 12
page_rw_phys:
    .space 4096
.align 12
page_ro_phys:
    .space 4096
.align 12
page_code_phys:
    .space 4096
