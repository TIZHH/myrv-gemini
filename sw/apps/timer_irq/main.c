#include "../../common/runtime.h"

/* CLINT MMIO Registers */
#define CLINT_MTIMECMP_LO (*(volatile uint32_t*)0x02004000u)
#define CLINT_MTIMECMP_HI (*(volatile uint32_t*)0x02004004u)
#define CLINT_MTIME_LO    (*(volatile uint32_t*)0x0200BFF8u)
#define CLINT_MTIME_HI    (*(volatile uint32_t*)0x0200BFFCu)

#define TICK_INTERVAL 1500u
#define TARGET_TICKS  5u

static volatile uint32_t tick_count = 0;
static volatile uint32_t last_cause = 0;

void timer_isr_c(uint32_t mcause) {
  last_cause = mcause;
  if (mcause == 0x80000007u) {
    tick_count++;
    uint32_t now = CLINT_MTIME_LO;
    if (tick_count >= TARGET_TICKS) {
      /* Disable future timer interrupts by setting mtimecmp = max */
      CLINT_MTIMECMP_HI = 0xFFFFFFFFu;
      CLINT_MTIMECMP_LO = 0xFFFFFFFFu;
    } else {
      CLINT_MTIMECMP_HI = 0u;
      CLINT_MTIMECMP_LO = now + TICK_INTERVAL;
    }
    uart_puts("  [IRQ] Timer tick #");
    uart_put_dec(tick_count);
    uart_puts(" @ mtime=");
    uart_put_dec(now);
    uart_puts("\n");
  }
}

/* Minimal naked assembly trap vector saving caller-saved regs */
__asm__(
    ".align 4\n"
    ".globl irq_trap_entry\n"
    "irq_trap_entry:\n"
    "  addi sp, sp, -64\n"
    "  sw ra,  0(sp)\n"
    "  sw t0,  4(sp)\n"
    "  sw t1,  8(sp)\n"
    "  sw t2, 12(sp)\n"
    "  sw a0, 16(sp)\n"
    "  sw a1, 20(sp)\n"
    "  sw a2, 24(sp)\n"
    "  sw a3, 28(sp)\n"
    "  sw a4, 32(sp)\n"
    "  sw a5, 36(sp)\n"
    "  sw a6, 40(sp)\n"
    "  sw a7, 44(sp)\n"
    "  sw t3, 48(sp)\n"
    "  sw t4, 52(sp)\n"
    "  sw t5, 56(sp)\n"
    "  sw t6, 60(sp)\n"
    "  csrr a0, mcause\n"
    "  call timer_isr_c\n"
    "  lw ra,  0(sp)\n"
    "  lw t0,  4(sp)\n"
    "  lw t1,  8(sp)\n"
    "  lw t2, 12(sp)\n"
    "  lw a0, 16(sp)\n"
    "  lw a1, 20(sp)\n"
    "  lw a2, 24(sp)\n"
    "  lw a3, 28(sp)\n"
    "  lw a4, 32(sp)\n"
    "  lw a5, 36(sp)\n"
    "  lw a6, 40(sp)\n"
    "  lw a7, 44(sp)\n"
    "  lw t3, 48(sp)\n"
    "  lw t4, 52(sp)\n"
    "  lw t5, 56(sp)\n"
    "  lw t6, 60(sp)\n"
    "  addi sp, sp, 64\n"
    "  mret\n"
);

extern void irq_trap_entry(void);

int main(void) {
  uart_puts("[timer_irq] Enabling CLINT periodic timer interrupts...\n");

  /* Set mtvec = irq_trap_entry */
  uint32_t vec = (uint32_t)(uintptr_t)irq_trap_entry;
  __asm__ volatile("csrw mtvec, %0" :: "r"(vec));

  /* Schedule first timer interrupt */
  uint32_t now = CLINT_MTIME_LO;
  CLINT_MTIMECMP_HI = 0u;
  CLINT_MTIMECMP_LO = now + TICK_INTERVAL;

  /* Enable MTIE (mie bit 7 = 0x80) and global MIE (mstatus bit 3 = 0x8) */
  __asm__ volatile("csrs mie, %0" :: "r"(0x80u));
  __asm__ volatile("csrs mstatus, %0" :: "r"(0x8u));

  /* Perform foreground computation while preempted by 5 timer interrupts */
  uint32_t fg_work = 0;
  while (tick_count < TARGET_TICKS) {
    fg_work += 3u;
  }

  /* Disable interrupts */
  __asm__ volatile("csrc mstatus, %0" :: "r"(0x8u));

  uart_puts("[timer_irq] Completed ");
  uart_put_dec(tick_count);
  uart_puts(" interrupts, fg_work=");
  uart_put_dec(fg_work);
  uart_puts(", last_cause=");
  uart_put_hex(last_cause);
  uart_puts("\n");

  if (tick_count != TARGET_TICKS) return 1;
  if (last_cause != 0x80000007u) return 2;
  if (fg_work == 0u) return 3;
  return 0;
}
