# 14. Phase 10a & 10b：RV32A 原子扩展、双向交互 UART 与抢占式多任务 RTOS

- **对应 Commit**：
  - `34e1cfa`（`phase10a: implement RV32A atomic extension (LR.W/SC.W + 9 AMO*.W) on OoO & Scalar cores`）
  - `d8171f2`（`phase10b: bidirectional NS16550 UART + preemptive multitasking RTOS (MyRvRTOS)`）
- **核心文件**：`myrv/src/myrv/core/AmoAlu.scala`、`OooCore.scala`、`sim/sim_main.cpp`、`sw/tests/rv32a/test_atomic.S`、`sw/os/myrv_rtos/trap.S`、`sw/os/myrv_rtos/main.c`

---

## 一、核心原理知识

### 1. 为什么操作系统离不开硬件原子指令（RV32A）？
设想两个并发任务（或两个 CPU 核）同时执行“拿锁”或 `counter++`：
```asm
lw   t0, 0(lock)    # Task A 读到 lock == 0
# <--- 恰好这里来了 CLINT 定时中断，切去跑 Task B，Task B 也读到 lock == 0 并把 lock 写成 1！
sw   t1, 0(lock)    # 切回 Task A，它浑然不知地也把 lock 写成 1 —— 两个任务同时进了临界区！
```
普通 `LW + SW` 中间可能被打断，必须依靠硬件提供**不可分割的原子操作**。RISC-V `RV32A` 提供两类原语：
1. **`LR.W / SC.W`（Load-Reserved / Store-Conditional）**：
   - `lr.w rd, (rs1)`：读内存字，同时在硬件里登记一份**保留集（Reservation：`lrValid = 1, lrAddr = addr`）**。
   - `sc.w rd, rs2, (rs1)`：检查保留集是否仍有效且地址匹配——若有效，则写入 `rs2` 并返回 **`rd = 0`（成功）**；若中途发生了异常/中断/`MRET`/其他写冲突导致保留集失效，则**放弃写入并返回 `rd = 1`（失败）**，软件只需循环重试！
   - 标准 RISC-V 自旋锁只需 5 条指令：
     ```asm
     1: lr.w t0, (a0)
        bnez t0, 1b        # 已被别人锁住，继续等
        li   t0, 1
        sc.w t1, t0, (a0)  # 尝试原子抢锁
        bnez t1, 1b        # 若中途被打断抢锁失败，重试！
     ```
2. **9 条 `AMO*.W`（Atomic Memory Operation）**：
   - `AMOSWAP / AMOADD / AMOXOR / AMOAND / AMOOR / AMOMIN / AMOMAX / AMOMINU / AMOMAXU`。
   - 硬件在一个不可被打断的原子事务里完成 **“读旧值 → 用 `AmoAlu` 算新值 → 写回新值 → 把旧值返回给 `rd`”**！

### 2. 抢占式多任务操作系统（RTOS）的本质是什么？
拆穿神秘面纱，一颗单核 CPU 同时“并行”跑 4 个任务的秘诀只有 3 步：
1. **每个任务拥有独立的栈（Private Stack）与任务控制块（TCB）**：记录它的名字、状态、以及上次被切走时的栈顶指针 `sp`。
2. **完整上下文保存（Context Save）**：当 CLINT 定时中断（`mcause = 0x8000_0007`）或主动让权 `ECALL`（`mcause = 11`）触发时，汇编入口把当前任务的 **全部 30 个通用寄存器 + `mepc`（断点地址）+ `mstatus`** 统统压到它自己的栈上！
3. **调度与切换（Context Switch）**：C 语言调度器保存 `TCB[cur].sp = sp`，选出下一个任务 `next`，只需**一句神奇的指令 `mv sp, TCB[next].sp`**——接下来的汇编恢复代码就会从新任务的栈里弹出新任务的全部寄存器和 `mepc`，最后一条 `mret` 瞬间无缝跳进新任务继续跑！

### 3. 双向 NS16550 UART 交互原理
给 `sim_main.cpp` 的 UART 加上接收通道：
- `0x1000_0005`（LSR 线状态寄存器）：bit 0 = **DR（Data Ready）**，只要输入 FIFO 非空就置 1；bits 5..6 = `0x60` 表示 TX 空闲。
- `0x1000_0000`（RBR 接收缓冲寄存器）：软件读它就弹出 FIFO 最早收到的 1 个按键字符！
- **仿真注意**：在 `latency = 0` 的 2 次组合迭代 settle 里绝不能在 `read_word()` 里直接 pop FIFO，而必须在时钟上升沿提交点（`on_read_commit`）精确弹出一次！

---

## 二、MyRV-Gemini 项目实现详解

### 1. Phase 10a：`RV32A` 硬件实现（`AmoAlu.scala` + `OooCore.scala`）
- **`AmoAlu.scala`**：仅 **859 个逻辑单元**，纯组合逻辑计算全部 9 种有/无符号 AMO 运算。
- **`OooCore.scala` 中的 ROB 队头串行原子状态机**：
  - 原子指令在派发时串行化，带独立操作数跟踪器 `amoPendValid/S1/S2`，爬到 ROB 队头且操作数就绪后通过 `aIdle → aReadWait → aWriteReq → aWriteWait` 完成不可打断的读-改-写，且期间禁止 `takeTimerIrq` 打断！
  - **关键细节**：分支误预测触发的 `robFlush` **绝不能清除 `lrValid`**！因为自旋锁的 `lr.w` 与 `sc.w` 之间正好夹着一条 `bnez`——如果 `bnez` 误预测冲刷清掉了 `lrValid`，自旋锁会永远死锁！只应在 `SC`、Trap、`MRET`/`SRET` 或匹配地址的提交 Store 时清除 `lrValid`。
  - 通过 `sw/tests/rv32a/test_atomic.S`（29 项检查）在 `OooCore` 和 `MyRvCore` 上 100% 过 Spike DiffTest！

### 2. Phase 10b：`MyRvRTOS`（`sw/os/myrv_rtos/`）
- **4 个并发任务**：`shell`（交互命令行）、`worker_fib`（斐波那契计算 + `amoadd.w` 原子计数）、`worker_rng`（`lr.w/sc.w` 自旋锁保护共享校验队列）、`idle`。
- **实测验证（Flagship 2-Wide OoO + 4KB Cache + SB + Prefetch，`lat=10`）**：
  自动喂入 `help\nps\nstats\nquit\n`，实测完成 **12 次 CLINT 定时抢占、28 次上下文切换、16 次 RV32A 原子操作**，全部任务健康运行且串口输出零乱码！

---

## 三、动手实验与观察

```bash
# 1. 自动脚本跑 MyRvRTOS 验证
make rtos CHISEL_ARGS="--ooo --bp tournament --cache 4k --sb on --prefetch on" MEM_LATENCY=10

# 2. 亲自敲键盘与运行在乱序 CPU 上的 MyRvRTOS 实时交互！(输入 help / ps / stats / quit)
make rtos-interactive CHISEL_ARGS="--ooo --bp tournament --cache 4k --sb on --prefetch on" MEM_LATENCY=10
```

- **GTKWave 观察重点**：在 `rv32a/test_atomic` 或 `myrv_rtos` 波形中观察 `amoState`、`lrValid`、`lrAddr`，以及时钟中断发生时 `csrFile.mcause == 0x80000007`、`robFlush = 1`、栈指针 `x2 (sp)` 在 4 个任务栈地址（`0x80001710 / 1f80 / 2780 / 2f90`）之间跳跃的壮观画面！
- **思考题**：如果把 `MyRvRTOS` 里 `kprintf_locked` 的 `spin_lock(&g_uart_lock)` 去掉，当两个任务同时调用 `uart_puts` 并在打印到一半时被 CLINT 定时器抢占，终端会出现什么现象？

---

下一章（终章）：[15_phase11_msu_sv32_mmu_and_vm_os.md](15_phase11_msu_sv32_mmu_and_vm_os.md) — 现代操作系统的灵魂：M/S/U 三特权级、Sv32 MMU/TLB/硬件页表遍历器与虚拟内存多进程 OS！
