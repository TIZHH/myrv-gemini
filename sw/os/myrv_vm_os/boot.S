# MyRvOS - M-Mode Mini-SBI + S-Mode Trap Entry + Position-Independent U-Mode Processes
#
# Demonstrates real Unix-like virtual memory isolation on our Sv32 MMU + 2-Wide OoO CPU:
#   - M-Mode boot delegates U-ECALL & Page Faults to S-Mode and drops via MRET
#   - S-Mode kernel swaps user/kernel SP via sscratch (identical to Linux/xv6!)
#   - Process A & Process B both execute at virtual 0x0040_0000 with private data at 0x0040_1000

.section .text.init
.global _start
_start:
    la   sp, __stack_top

    # Zero .bss
    la   t0, __bss_start
    la   t1, __bss_end
1:
    bgeu t0, t1, 2f
    sw   zero, 0(t0)
    addi t0, t0, 4
    j    1b
2:
    # Open PMP all-memory RWX (Spike compatibility)
    li   t0, 0x3fffffff
    csrw 0x3b0, t0
    li   t0, 0x0f
    csrw 0x3a0, t0

    # Install M-mode SBI trap vector & S-mode kernel trap vector
    la   t0, m_sbi_trap
    csrw mtvec, t0
    la   t0, s_trap_entry
    csrw stvec, t0

    # Delegate Illegal(2), U-ECALL(8), Inst PF(12), Load PF(13), Store PF(15) to S-Mode
    li   t0, (1 << 2) | (1 << 8) | (1 << 12) | (1 << 13) | (1 << 15)
    csrw medeleg, t0

    # Drop M-Mode -> S-Mode kernel (mstatus.MPP = 1 -> 0x800)
    li   t0, 0x00000800
    csrw mstatus, t0
    la   t0, s_kernel_main
    csrw mepc, t0
    mret

# ------------------------------------------------------------
# M-Mode Mini-SBI Trap Handler (handles S-Mode SBI shutdown ecall)
# ------------------------------------------------------------
.section .text
.align 4
m_sbi_trap:
    # a7 == 8 -> SBI_SHUTDOWN (a0 = exit code, 1 = PASS)
    li   t0, 8
    bne  a7, t0, 1f
    la   t1, tohost
    sw   a0, 0(t1)
    fence
    j    .
1:
    la   t1, tohost
    li   t0, 3
    sw   t0, 0(t1)
    fence
    j    .

.global sbi_shutdown
sbi_shutdown:
    li   a7, 8
    ecall
    j    .

# ------------------------------------------------------------
# S-Mode Trap Entry (U-Mode -> S-Mode Kernel via sscratch stack swap)
#
# Trap frame on kernel stack (144 bytes = 36 words):
#   offset 4*N (N=1..31) : user GPR xN (offset 8 = user SP!)
#   offset 128           : user sepc
#   offset 132           : user sstatus
# ------------------------------------------------------------
.align 4
.global s_trap_entry
s_trap_entry:
    # Swap user sp with kernel trap-frame sp in sscratch
    csrrw sp, sscratch, sp
    addi  sp, sp, -144

    sw   x1,    4(sp)
    sw   x3,   12(sp)
    sw   x4,   16(sp)
    sw   x5,   20(sp)
    sw   x6,   24(sp)
    sw   x7,   28(sp)
    sw   x8,   32(sp)
    sw   x9,   36(sp)
    sw   x10,  40(sp)
    sw   x11,  44(sp)
    sw   x12,  48(sp)
    sw   x13,  52(sp)
    sw   x14,  56(sp)
    sw   x15,  60(sp)
    sw   x16,  64(sp)
    sw   x17,  68(sp)
    sw   x18,  72(sp)
    sw   x19,  76(sp)
    sw   x20,  80(sp)
    sw   x21,  84(sp)
    sw   x22,  88(sp)
    sw   x23,  92(sp)
    sw   x24,  96(sp)
    sw   x25, 100(sp)
    sw   x26, 104(sp)
    sw   x27, 108(sp)
    sw   x28, 112(sp)
    sw   x29, 116(sp)
    sw   x30, 120(sp)
    sw   x31, 124(sp)

    # Save original user SP (currently in sscratch), sepc, sstatus
    csrr t0, sscratch
    sw   t0, 8(sp)
    csrr t0, sepc
    sw   t0, 128(sp)
    csrr t0, sstatus
    sw   t0, 132(sp)

    mv   a0, sp
    csrr a1, scause
    csrr a2, stval
    call s_trap_handler

    # a0 = next process's saved trap-frame pointer (satp already switched inside handler!)
    mv   sp, a0

.global s_return_to_user
s_return_to_user:
    lw   t0, 132(sp)
    csrw sstatus, t0
    lw   t0, 128(sp)
    csrw sepc, t0

    # Park kernel stack top (sp + 144) back into sscratch for the next U->S trap!
    addi t0, sp, 144
    csrw sscratch, t0

    lw   x1,    4(sp)
    lw   x3,   12(sp)
    lw   x4,   16(sp)
    lw   x5,   20(sp)
    lw   x6,   24(sp)
    lw   x7,   28(sp)
    lw   x8,   32(sp)
    lw   x9,   36(sp)
    lw   x10,  40(sp)
    lw   x11,  44(sp)
    lw   x12,  48(sp)
    lw   x13,  52(sp)
    lw   x14,  56(sp)
    lw   x15,  60(sp)
    lw   x16,  64(sp)
    lw   x17,  68(sp)
    lw   x18,  72(sp)
    lw   x19,  76(sp)
    lw   x20,  80(sp)
    lw   x21,  84(sp)
    lw   x22,  88(sp)
    lw   x23,  92(sp)
    lw   x24,  96(sp)
    lw   x25, 100(sp)
    lw   x26, 104(sp)
    lw   x27, 108(sp)
    lw   x28, 112(sp)
    lw   x29, 116(sp)
    lw   x30, 120(sp)
    lw   x31, 124(sp)

    # Restore user SP last and drop into U-Mode!
    lw   sp, 8(sp)
    sret

.global s_enter_first_user
s_enter_first_user:
    mv   sp, a0
    j    s_return_to_user

# ------------------------------------------------------------
# User Process A Image (copied into procA_code_phys, executed at VA 0x0040_0000!)
# Syscall ABI: a7=1 SYS_PRINT_TAG(a0=val), a7=2 SYS_YIELD, a7=3 SYS_GETPID, a7=4 SYS_EXIT(a0=code)
# ------------------------------------------------------------
.align 4
.global user_proc_a_start
.global user_proc_a_end
user_proc_a_start:
    # 1. Store private magic 0xAAAA1111 at virtual 0x0040_1000
    li   s0, 0x00401000
    li   s1, 0xAAAA1111
    sw   s1, 0(s0)

    # 2. Print PID & stored value via syscall
    li   a7, 1
    mv   a0, s1
    ecall

    # 3. Yield CPU to Process B (which writes 0xBBBB2222 to the SAME VA 0x0040_1000!)
    li   a7, 2
    ecall

    # 4. Verify our private VA 0x0040_1000 was NOT clobbered by Process B!
    lw   s2, 0(s0)
    li   a7, 1
    mv   a0, s2
    ecall
    bne  s2, s1, 1f

    # 5. Exit cleanly with code 0
    li   a7, 4
    li   a0, 0
    ecall
1:
    li   a7, 4
    li   a0, 99
    ecall
user_proc_a_end:

# ------------------------------------------------------------
# User Process B Image (copied into procB_code_phys, ALSO executed at VA 0x0040_0000!)
# ------------------------------------------------------------
.align 4
.global user_proc_b_start
.global user_proc_b_end
user_proc_b_start:
    # 1. Store private magic 0xBBBB2222 at the EXACT SAME virtual address 0x0040_1000!
    li   s0, 0x00401000
    li   s1, 0xBBBB2222
    sw   s1, 0(s0)

    # 2. Print our private value via syscall
    li   a7, 1
    lw   a0, 0(s0)
    ecall

    # 3. Yield back to Process A so Process A confirms its 0xAAAA1111 is untouched
    li   a7, 2
    ecall

    # 4. Deliberately attempt to read S-Mode kernel memory (0x8000_0000) from U-Mode!
    #    Sv32 MMU MUST trap Load Page Fault (scause=13, stval=0x80000000) and kernel kills PID 2!
    li   t0, 0x80000000
    lw   t1, 0(t0)

    # Should NEVER execute if MMU protection worked!
    li   a7, 4
    li   a0, 77
    ecall
user_proc_b_end:

.section .tohost, "aw"
.align 6
.global tohost
tohost:
    .word 0
    .word 0
.align 6
.global fromhost
fromhost:
    .word 0
    .word 0
