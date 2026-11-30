# MyRvRTOS - Preemptive Context Switch & Trap Entry (RV32IMA)
#
# Trap frame on each task's stack (144 bytes, 16-byte aligned):
#   offset 4*N (N=1,3..31) : GPR xN
#   offset 128             : mepc
#   offset 132             : mstatus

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
    call rtos_main
3:
    j    3b

.section .text
.align 4
.global rtos_trap_entry
rtos_trap_entry:
    addi sp, sp, -144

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

    csrr t0, mepc
    sw   t0, 128(sp)
    csrr t0, mstatus
    sw   t0, 132(sp)

    mv   a0, sp
    csrr a1, mcause
    call rtos_trap_handler

    # Switch stack pointer to the next scheduled task!
    mv   sp, a0

.global rtos_restore_and_mret
rtos_restore_and_mret:
    lw   t0, 132(sp)
    csrw mstatus, t0
    lw   t0, 128(sp)
    csrw mepc, t0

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

    addi sp, sp, 144
    mret

.global rtos_start_first
rtos_start_first:
    mv   sp, a0
    j    rtos_restore_and_mret

.global sys_yield
sys_yield:
    li   a7, 1
    ecall
    ret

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
