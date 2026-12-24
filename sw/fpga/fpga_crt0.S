.section .text.init
.globl _start
_start:
    # Save caller ra & sp on entry so UART-loaded apps can return cleanly to BootROM!
    mv   s0, ra
    mv   s1, sp

    la   sp, __stack_top

    # Zero out .bss
    la   t0, __bss_start
    la   t1, __bss_end
1:
    bgeu t0, t1, 2f
    sw   zero, 0(t0)
    addi t0, t0, 4
    j    1b
2:
    # Preserve BootROM return context across C main()
    addi sp, sp, -16
    sw   s0, 0(sp)
    sw   s1, 4(sp)

    call main

    # Update FPGA LED MMIO (0x1000_0010): 1 = PASS, 2 = FAIL
    li   t0, 0x10000010
    li   t1, 1
    beqz a0, 3f
    li   t1, 2
3:
    sw   t1, 0(t0)

    # Also update tohost for simulator compatibility
    slli t2, a0, 1
    ori  t2, t2, 1
    la   t3, tohost
    sw   t2, 0(t3)
    fence

    # Restore BootROM sp & ra and return cleanly to BootROM UART loader!
    lw   s0, 0(sp)
    lw   s1, 4(sp)
    mv   sp, s1
    mv   ra, s0
    beqz ra, 4f
    ret
4:
    j    4b

.section .tohost,"aw",@progbits
.align 6
.globl tohost
tohost:
    .word 0
.globl fromhost
fromhost:
    .word 0
