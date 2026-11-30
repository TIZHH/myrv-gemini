#include <stdint.h>
#include "runtime.h"

// Sv32 PTE flags
#define PTE_V (1u << 0)
#define PTE_R (1u << 1)
#define PTE_W (1u << 2)
#define PTE_X (1u << 3)
#define PTE_U (1u << 4)
#define PTE_G (1u << 5)
#define PTE_A (1u << 6)
#define PTE_D (1u << 7)

#define NUM_PROCS     2
#define USER_CODE_VA  0x00400000u
#define USER_DATA_VA  0x00401000u
#define USER_STACK_VA 0x00401FF0u

extern void sbi_shutdown(uint32_t code);
extern void s_enter_first_user(uint32_t kframe_sp);
extern uint32_t user_proc_a_start[], user_proc_a_end[];
extern uint32_t user_proc_b_start[], user_proc_b_end[];

typedef enum {
    PROC_READY  = 0,
    PROC_EXITED = 1,
    PROC_KILLED = 2,
} proc_state_t;

typedef struct {
    uint32_t     pid;
    uint32_t     asid;
    const char  *name;
    proc_state_t state;
    uint32_t     satp;
    uint32_t     kframe_sp;
    uint32_t     exit_code;
} proc_t;

// Page-aligned Sv32 Page Tables & Isolated Physical User Pages
static uint32_t g_root_pt[NUM_PROCS][1024]  __attribute__((aligned(4096)));
static uint32_t g_l0_pt[NUM_PROCS][1024]    __attribute__((aligned(4096)));
static uint32_t g_user_code[NUM_PROCS][1024] __attribute__((aligned(4096)));
static uint32_t g_user_data[NUM_PROCS][1024] __attribute__((aligned(4096)));
static uint32_t g_kstack[NUM_PROCS][512]    __attribute__((aligned(16)));

static proc_t   g_procs[NUM_PROCS];
static int      g_cur = 0;
static uint32_t g_fault_caught = 0;
static uint32_t g_syscalls     = 0;

static inline void write_satp_and_flush(uint32_t satp_val) {
    __asm__ volatile(
        "csrw satp, %0\n"
        "sfence.vma\n"
        :: "r"(satp_val) : "memory"
    );
}

static uint32_t make_pte(uint32_t phys_addr, uint32_t flags) {
    return ((phys_addr >> 12) << 10) | flags;
}

static void setup_process(int idx, uint32_t pid, const char *name,
                          uint32_t *img_start, uint32_t *img_end) {
    // 1. Copy position-independent user code into dedicated physical page
    uint32_t words = (uint32_t)(img_end - img_start);
    for (uint32_t i = 0; i < words; i++) {
        g_user_code[idx][i] = img_start[i];
    }
    for (uint32_t i = 0; i < 1024; i++) {
        g_user_data[idx][i] = 0;
        g_root_pt[idx][i]   = 0;
        g_l0_pt[idx][i]     = 0;
    }

    // 2. Map Kernel RAM (0x8000_0000, 4 MiB superpage, S-mode only U=0, Global)
    g_root_pt[idx][0x200] = make_pte(0x80000000u, PTE_V | PTE_R | PTE_W | PTE_X | PTE_G | PTE_A | PTE_D);
    // 3. Map UART MMIO (0x1000_0000, 4 MiB superpage, S-mode only U=0, Global)
    g_root_pt[idx][0x040] = make_pte(0x10000000u, PTE_V | PTE_R | PTE_W | PTE_G | PTE_A | PTE_D);

    // 4. Map User Virtual Region 0x0040_0000 via Level-0 Page Table (VPN1 = 1)
    g_root_pt[idx][1] = make_pte((uint32_t)(uintptr_t)&g_l0_pt[idx][0], PTE_V);
    //    VA 0x0040_0000 -> private physical code page (U + R + X + A)
    g_l0_pt[idx][0]   = make_pte((uint32_t)(uintptr_t)&g_user_code[idx][0], PTE_V | PTE_R | PTE_X | PTE_U | PTE_A);
    //    VA 0x0040_1000 -> private physical data/stack page (U + R + W + A + D)
    g_l0_pt[idx][1]   = make_pte((uint32_t)(uintptr_t)&g_user_data[idx][0], PTE_V | PTE_R | PTE_W | PTE_U | PTE_A | PTE_D);

    // 5. Prepare initial S-mode trap frame so sret enters U-mode at VA 0x0040_0000!
    uint32_t *ktop  = &g_kstack[idx][512];
    uint32_t *frame = ktop - 36;
    for (int i = 0; i < 36; i++) frame[i] = 0;
    frame[2]  = USER_STACK_VA; // offset 8   = user SP
    frame[32] = USER_CODE_VA;  // offset 128 = sepc (virtual 0x0040_0000!)
    frame[33] = 0x00000020u;   // offset 132 = sstatus (SPP=0 -> U-Mode, SPIE=1)

    uint32_t root_ppn = ((uint32_t)(uintptr_t)&g_root_pt[idx][0]) >> 12;
    g_procs[idx].pid       = pid;
    g_procs[idx].asid      = pid;
    g_procs[idx].name      = name;
    g_procs[idx].state     = PROC_READY;
    g_procs[idx].satp      = (1u << 31) | (pid << 22) | root_ppn;
    g_procs[idx].kframe_sp = (uint32_t)(uintptr_t)frame;
    g_procs[idx].exit_code = 0;
}

static uint32_t schedule_next(void) {
    for (int step = 1; step <= NUM_PROCS; step++) {
        int cand = (g_cur + step) % NUM_PROCS;
        if (g_procs[cand].state == PROC_READY) {
            g_cur = cand;
            write_satp_and_flush(g_procs[g_cur].satp);
            return g_procs[g_cur].kframe_sp;
        }
    }

    // All user processes finished! Verify isolation & protection invariants
    uart_puts("[KERNEL] All user processes finished. Verifying isolation:\n");
    uart_puts("  Proc A phys[0] = "); uart_put_hex(g_user_data[0][0]); uart_puts("\n");
    uart_puts("  Proc B phys[0] = "); uart_put_hex(g_user_data[1][0]); uart_puts("\n");
    uart_puts("  Syscalls       = "); uart_put_dec((int32_t)g_syscalls); uart_puts("\n");
    uart_puts("  MMU Faults     = "); uart_put_dec((int32_t)g_fault_caught); uart_puts("\n");

    int ok = (g_procs[0].state == PROC_EXITED) && (g_procs[0].exit_code == 0u) &&
             (g_procs[1].state == PROC_KILLED) && (g_fault_caught == 1u) &&
             (g_user_data[0][0] == 0xAAAA1111u) && (g_user_data[1][0] == 0xBBBB2222u);

    if (ok) {
        uart_puts("[MyRvOS] Sv32 virtual-memory isolation & protection VERIFIED!\n");
        sbi_shutdown(1u);
    } else {
        uart_puts("[MyRvOS] ERROR: verification failed!\n");
        sbi_shutdown(3u);
    }
    while (1) {}
}

uint32_t s_trap_handler(uint32_t kframe_sp, uint32_t scause, uint32_t stval) {
    uint32_t *frame = (uint32_t *)(uintptr_t)kframe_sp;
    g_procs[g_cur].kframe_sp = kframe_sp;

    if (scause == 8u) {
        // U-Mode ECALL system call
        uint32_t sysno = frame[17]; // a7 (x17)
        uint32_t arg0  = frame[10]; // a0 (x10)
        frame[32] += 4u;            // advance sepc past ecall
        g_syscalls++;

        if (sysno == 1u) {
            // SYS_PRINT_TAG
            uart_puts("  [PID ");
            uart_put_dec((int32_t)g_procs[g_cur].pid);
            uart_puts(" @ VA 0x00400000] private[0x00401000] = ");
            uart_put_hex(arg0);
            uart_puts("\n");
            return kframe_sp;
        } else if (sysno == 2u) {
            // SYS_YIELD: switch virtual address space (satp + ASID)!
            return schedule_next();
        } else if (sysno == 3u) {
            // SYS_GETPID
            frame[10] = g_procs[g_cur].pid;
            return kframe_sp;
        } else if (sysno == 4u) {
            // SYS_EXIT
            g_procs[g_cur].state     = PROC_EXITED;
            g_procs[g_cur].exit_code = arg0;
            uart_puts("[KERNEL] PID ");
            uart_put_dec((int32_t)g_procs[g_cur].pid);
            uart_puts(" (");
            uart_puts(g_procs[g_cur].name);
            uart_puts(") exited cleanly with code ");
            uart_put_dec((int32_t)arg0);
            uart_puts("\n");
            return schedule_next();
        }
    } else if (scause == 13u || scause == 15u || scause == 12u) {
        // Hardware MMU Page Fault! Isolate and kill offending user process without crashing kernel!
        uart_puts("[KERNEL] SIGSEGV: killed PID ");
        uart_put_dec((int32_t)g_procs[g_cur].pid);
        uart_puts(" (");
        uart_puts(g_procs[g_cur].name);
        uart_puts(") scause=");
        uart_put_dec((int32_t)scause);
        uart_puts(" stval=");
        uart_put_hex(stval);
        uart_puts(" sepc=");
        uart_put_hex(frame[32]);
        uart_puts("\n");

        g_fault_caught++;
        g_procs[g_cur].state = PROC_KILLED;
        return schedule_next();
    }

    uart_puts("[KERNEL PANIC] unexpected scause=");
    uart_put_dec((int32_t)scause);
    uart_puts(" stval=");
    uart_put_hex(stval);
    uart_puts("\n");
    sbi_shutdown(5u);
    while (1) {}
}

void s_kernel_main(void) {
    uart_puts("\n=== MyRvOS (M-SBI + S-Kernel + Sv32 Virtual-Memory Multi-Process OS) ===\n");

    setup_process(0, 1u, "proc_a", user_proc_a_start, user_proc_a_end);
    setup_process(1, 2u, "proc_b", user_proc_b_start, user_proc_b_end);

    // Flush dirty Write-Back D-Cache lines before I-Cache fetches copied user code pages!
    __asm__ volatile("fence" ::: "memory");

    uart_puts("[KERNEL] Launching isolated U-Mode processes at identical VA 0x00400000...\n");
    g_cur = 0;
    write_satp_and_flush(g_procs[0].satp);
    s_enter_first_user(g_procs[0].kframe_sp);
}
