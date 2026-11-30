#include <stdint.h>
#include "runtime.h"

// NS16550 UART MMIO (0x1000_0000)
#define UART_RBR   (*(volatile uint8_t *)0x10000000u)
#define UART_THR   (*(volatile uint8_t *)0x10000000u)
#define UART_LSR   (*(volatile uint8_t *)0x10000005u)
#define LSR_DR     0x01u

// CLINT MMIO (0x0200_0000)
#define CLINT_MTIMECMP_LO (*(volatile uint32_t *)0x02004000u)
#define CLINT_MTIMECMP_HI (*(volatile uint32_t *)0x02004004u)
#define CLINT_MTIME_LO    (*(volatile uint32_t *)0x0200BFF8u)
#define CLINT_MTIME_HI    (*(volatile uint32_t *)0x0200BFFCu)

#define TICK_INTERVAL 3000u
#define MAX_TASKS     4
#define STACK_WORDS   512

extern void rtos_trap_entry(void);
extern void rtos_start_first(uint32_t sp);
extern void sys_yield(void);
extern volatile uint32_t tohost;

// ============================================================
// RV32A Hardware Synchronization Primitives (LR/SC + AMOADD)
// ============================================================
typedef struct {
    volatile uint32_t locked;
} spinlock_t;

static inline void spin_lock(spinlock_t *lk) {
    uint32_t tmp, status;
    __asm__ volatile(
        "1:\n"
        "  lr.w %0, (%2)\n"
        "  bnez %0, 1b\n"
        "  li   %0, 1\n"
        "  sc.w %1, %0, (%2)\n"
        "  bnez %1, 1b\n"
        : "=&r"(tmp), "=&r"(status)
        : "r"(&lk->locked)
        : "memory"
    );
}

static inline void spin_unlock(spinlock_t *lk) {
    __asm__ volatile("amoswap.w zero, zero, (%0)\n" :: "r"(&lk->locked) : "memory");
}

static inline uint32_t atomic_add(volatile uint32_t *ptr, uint32_t val) {
    uint32_t old;
    __asm__ volatile("amoadd.w %0, %2, (%1)\n" : "=r"(old) : "r"(ptr), "r"(val) : "memory");
    return old;
}

// ============================================================
// Task Control Block (TCB) & Scheduler State
// ============================================================
typedef enum {
    TASK_READY = 0,
    TASK_RUNNING = 1,
} task_state_t;

typedef struct {
    uint32_t     pid;
    const char  *name;
    task_state_t state;
    uint32_t     sp;
    uint32_t     ticks;
    uint32_t     switches;
} tcb_t;

static tcb_t    g_tasks[MAX_TASKS];
static uint32_t g_stacks[MAX_TASKS][STACK_WORDS] __attribute__((aligned(16)));
static int      g_cur_task = 0;

static volatile uint32_t g_total_ticks   = 0;
static volatile uint32_t g_ctx_switches  = 0;
static volatile uint32_t g_atomic_ops    = 0;
static volatile uint32_t g_fib_rounds    = 0;
static volatile uint32_t g_ring_checksum = 0;
static volatile uint32_t g_ring_count    = 0;

static spinlock_t g_uart_lock = { 0 };
static spinlock_t g_ring_lock = { 0 };

static void arm_next_timer(void) {
    uint32_t lo = CLINT_MTIME_LO;
    uint32_t hi = CLINT_MTIME_HI;
    uint32_t next_lo = lo + TICK_INTERVAL;
    uint32_t next_hi = hi + (next_lo < lo ? 1u : 0u);
    CLINT_MTIMECMP_HI = 0xFFFFFFFFu;
    CLINT_MTIMECMP_LO = next_lo;
    CLINT_MTIMECMP_HI = next_hi;
}

static void kprintf_locked(const char *s) {
    spin_lock(&g_uart_lock);
    uart_puts(s);
    spin_unlock(&g_uart_lock);
}

static void task_create(int pid, const char *name, void (*entry)(void)) {
    uint32_t *top = &g_stacks[pid][STACK_WORDS];
    uint32_t *frame = top - 36; // 144 bytes = 36 words
    for (int i = 0; i < 36; i++) frame[i] = 0;
    frame[32] = (uint32_t)(uintptr_t)entry; // offset 128 = mepc
    frame[33] = 0x00001880u;                // offset 132 = mstatus (MPP=M, MPIE=1)

    g_tasks[pid].pid      = (uint32_t)pid;
    g_tasks[pid].name     = name;
    g_tasks[pid].state    = TASK_READY;
    g_tasks[pid].sp       = (uint32_t)(uintptr_t)frame;
    g_tasks[pid].ticks    = 0;
    g_tasks[pid].switches = 0;
}

uint32_t rtos_trap_handler(uint32_t sp, uint32_t mcause) {
    uint32_t *frame = (uint32_t *)(uintptr_t)sp;
    g_tasks[g_cur_task].sp = sp;

    if (mcause == 0x80000007u) {
        // Preemptive Machine Timer Interrupt
        arm_next_timer();
        g_total_ticks++;
        g_tasks[g_cur_task].ticks++;
    } else if (mcause == 11u) {
        // Cooperative ECALL syscall: advance mepc past 4-byte ecall
        frame[32] += 4u;
    } else {
        // Unexpected trap -> fail fast
        uart_puts("\n[RTOS PANIC] Unexpected mcause=");
        uart_put_hex(mcause);
        uart_puts(" mepc=");
        uart_put_hex(frame[32]);
        uart_puts("\n");
        tohost = 3u;
        __asm__ volatile("fence");
        while (1) {}
    }

    // Round-robin pick next task
    g_tasks[g_cur_task].state = TASK_READY;
    g_cur_task = (g_cur_task + 1) % MAX_TASKS;
    g_tasks[g_cur_task].state = TASK_RUNNING;
    g_tasks[g_cur_task].switches++;
    g_ctx_switches++;
    return g_tasks[g_cur_task].sp;
}

// ============================================================
// Concurrent RTOS Tasks
// ============================================================
static void task_idle(void) {
    while (1) {
        atomic_add(&g_atomic_ops, 1u);
        sys_yield();
    }
}

static void task_worker_fib(void) {
    while (1) {
        uint32_t a = 0, b = 1;
        for (int i = 0; i < 24; i++) {
            uint32_t c = a + b;
            a = b;
            b = c;
        }
        if (b == 75025u) {
            atomic_add(&g_fib_rounds, 1u);
            atomic_add(&g_atomic_ops, 1u);
        }
        sys_yield();
    }
}

static void task_worker_ring(void) {
    uint32_t seq = 1;
    while (1) {
        spin_lock(&g_ring_lock);
        g_ring_checksum ^= (seq * 2654435761u);
        g_ring_count++;
        spin_unlock(&g_ring_lock);
        atomic_add(&g_atomic_ops, 1u);
        seq++;
        sys_yield();
    }
}

static int str_eq(const char *a, const char *b) {
    while (*a && *b) {
        if (*a != *b) return 0;
        a++; b++;
    }
    return *a == *b;
}

static int uart_getc_nonblock(void) {
    if (UART_LSR & LSR_DR) {
        return (int)UART_RBR;
    }
    return -1;
}

static void shell_cmd_ps(void) {
    spin_lock(&g_uart_lock);
    uart_puts("PID  NAME          STATE    TICKS  SWITCHES  SP\n");
    for (int i = 0; i < MAX_TASKS; i++) {
        uart_put_dec((int32_t)g_tasks[i].pid);
        uart_puts("    ");
        uart_puts(g_tasks[i].name);
        uart_puts(g_tasks[i].state == TASK_RUNNING ? "   RUN      " : "   READY    ");
        uart_put_dec((int32_t)g_tasks[i].ticks);
        uart_puts("      ");
        uart_put_dec((int32_t)g_tasks[i].switches);
        uart_puts("        ");
        uart_put_hex(g_tasks[i].sp);
        uart_puts("\n");
    }
    spin_unlock(&g_uart_lock);
}

static void shell_cmd_stats(void) {
    uint32_t cyc = rd_mcycle();
    uint32_t ins = rd_minstret();
    uint32_t ipc1000 = (cyc >= 1000u) ? (ins / (cyc / 1000u)) : 0u;
    spin_lock(&g_uart_lock);
    uart_puts("Cycles       : "); uart_put_dec((int32_t)cyc); uart_puts("\n");
    uart_puts("Instructions : "); uart_put_dec((int32_t)ins); uart_puts("\n");
    uart_puts("IPC (x1000)  : "); uart_put_dec((int32_t)ipc1000); uart_puts("\n");
    uart_puts("Timer Ticks  : "); uart_put_dec((int32_t)g_total_ticks); uart_puts("\n");
    uart_puts("Ctx Switches : "); uart_put_dec((int32_t)g_ctx_switches); uart_puts("\n");
    uart_puts("Atomic Ops   : "); uart_put_dec((int32_t)g_atomic_ops); uart_puts("\n");
    uart_puts("Fib Rounds   : "); uart_put_dec((int32_t)g_fib_rounds); uart_puts("\n");
    uart_puts("Ring Items   : "); uart_put_dec((int32_t)g_ring_count); uart_puts("\n");
    spin_unlock(&g_uart_lock);
}

static void task_shell(void) {
    char buf[64];
    int len = 0;

    kprintf_locked("\n=== MyRvRTOS (Preemptive RV32IMA Multitasking Kernel) ===\n");
    kprintf_locked("Type 'help', 'ps', 'stats', or 'quit'.\nmyrv-rtos> ");

    // Let workers accumulate at least a few preemptive ticks before exiting
    while (1) {
        int ch = uart_getc_nonblock();
        if (ch < 0) {
            sys_yield();
            continue;
        }
        if (ch == '\r') continue;
        if (ch == '\n') {
            buf[len] = '\0';
            spin_lock(&g_uart_lock);
            uart_puts(buf);
            uart_puts("\n");
            spin_unlock(&g_uart_lock);

            if (str_eq(buf, "help")) {
                kprintf_locked("Commands: help | ps | stats | quit\n");
            } else if (str_eq(buf, "ps")) {
                shell_cmd_ps();
            } else if (str_eq(buf, "stats")) {
                shell_cmd_stats();
            } else if (str_eq(buf, "quit")) {
                // Ensure preemptive timer & all worker tasks actually ran!
                while (g_total_ticks < 3u || g_fib_rounds < 2u || g_ring_count < 2u) {
                    sys_yield();
                }
                kprintf_locked("[MyRvRTOS] All tasks & RV32A locks verified. Shutting down cleanly!\n");
                tohost = 1u;
                __asm__ volatile("fence");
                while (1) {}
            } else if (len > 0) {
                kprintf_locked("Unknown command. Try 'help'.\n");
            }
            len = 0;
            kprintf_locked("myrv-rtos> ");
        } else if (len < 62) {
            buf[len++] = (char)ch;
        }
    }
}

void rtos_main(void) {
    // Install trap vector
    __asm__ volatile("csrw mtvec, %0" :: "r"(&rtos_trap_entry));

    // Create 4 concurrent tasks
    task_create(0, "shell     ", task_shell);
    task_create(1, "worker_fib", task_worker_fib);
    task_create(2, "worker_rng", task_worker_ring);
    task_create(3, "idle      ", task_idle);

    // Enable CLINT Machine Timer Interrupt (MTIE = bit 7)
    arm_next_timer();
    uint32_t mie_mtie = 1u << 7;
    __asm__ volatile("csrs mie, %0" :: "r"(mie_mtie));

    g_cur_task = 0;
    g_tasks[0].state = TASK_RUNNING;
    g_tasks[0].switches = 1;
    rtos_start_first(g_tasks[0].sp);
}
