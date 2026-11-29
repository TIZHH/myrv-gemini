.section .text.init
.globl _start
_start:
    # Initialize stack pointer
    la sp, __stack_top

    # Zero out .bss section
    la t0, __bss_start
    la t1, __bss_end
1:
    bgeu t0, t1, 2f
    sw zero, 0(t0)
    addi t0, t0, 4
    j 1b
2:
    # Call C main()
    call main

    # main() return value 0 -> PASS (tohost = 1)
    # non-zero ret -> FAIL (tohost = (ret << 1) | 1)
    slli a0, a0, 1
    ori  a0, a0, 1
    la   t0, tohost
    sw   a0, 0(t0)
    fence
3:
    j 3b

.section .tohost,"aw",@progbits
.align 6
.globl tohost
tohost:
    .word 0
.globl fromhost
fromhost:
    .word 0
