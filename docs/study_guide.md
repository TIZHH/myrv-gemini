# MyRV-Gemini 逐 Commit 微架构学习指南与实验报告（Phase 0 → Phase 11）

本项目从零开始，用 **Chisel 6 + Mill 1.4** 逐步演化出一颗具备完整操作系统硬件能力的 **2-Wide 乱序执行 RV32IMA 处理器**（Tomasulo + RAT + 16-ROB + OoO LSQ + Dual-Slot Tournament BPU + **M/S/U 三特权级 + Sv32 MMU/TLB/硬件页表遍历器 PTW**），并配备 **Store Buffer 转发、4 KB 2-Way BRAM I$/D$、Next-Line 硬件流预取器、CLINT 定时中断、双向交互 UART、官方 EEMBC CoreMark、抢占式多任务 RTOS（`MyRvRTOS`）以及虚拟内存多进程操作系统（`MyRvOS`）**。

全流程划分为 **22 个功能清晰的 Git Commit**，每一个阶段均可独立编译、导出 FST 波形、通过 **Spike 逐指令 DiffTest**、**官方 CoreMark CRC 校验** 以及 **Yosys 可综合性检查**。

---

## 一、如何按 Commit 循序渐进学习

```bash
# 查看完整提交历史
git log --oneline

# 对比任意两个阶段的微架构演进（例如 2-Wide 顺序超标量 -> 2-Wide 乱序执行）
git diff cd8fed2..0d5b9b0 -- myrv/src/myrv/core/

# 切到任意阶段跑测试并导出 FST 波形用 GTKWave 观察
git checkout 0d5b9b0
make sim CHISEL_ARGS="--ooo --bp tournament --cache 4k --sb on --prefetch on"
python3 scripts/run_tests.py --suite pipeline --march rv32im_zicsr --trace
gtkwave sw/build/pipeline/test_hazards/test_hazards.fst
```

> **GTKWave 乱序、存储与虚拟内存关键观察信号（Phase 8a–11）**：
> - **乱序核心 (`MyRvSocTop.core`)**：`pc`、`ifqCount`、`d0Valid`/`d1Valid`、`robHead`/`robTail`/`robCount`、`ratValid_*`、`cdb0/1/2`、`commit0Retire`/`commit1Retire`、`robFlush`、`lrValid`/`amoState`、`curPriv`
> - **Store Buffer (`MyRvSocTop.storeBuf`)**：`count`、`head`、`tail`、`fullFwd`、`canBypass`、`drainReq`
> - **I-Cache 预取器 (`MyRvSocTop.icache`)**：`state`、`pfActive`、`pfValid`、`pfLineAddr`、`pfCnt`
> - **Sv32 MMU (`MyRvSocTop.mmu`)**：`translateEn`、`itlbHit`、`dtlbHit`、`ptwState`、`ptwVa`、`imemFaultResp`、`dmemFaultResp`

---

## 二、全阶段 Commit 导读（Phase 0 → Phase 9）

| 阶段 | Commit | 核心文件 | 学习重点 |
| :--- | :--- | :--- | :--- |
| **Phase 0** | `28da8f7` | `build.mill`, `MemBus.scala`, `sim_main.cpp`, `difftest.py` | 仿真/综合隔离（`enableSimDebug`）、Spike DiffTest 原理、Yosys 综合脚本 |
| **Phase 1** | `ee09ed7` | `Decoder.scala`, `ImmGen.scala`, `Alu.scala`, `Lsu.scala`, `MyRvCore.scala` | RV32I 单周期数据通路、`ListLookup` 译码、字节/半字对齐与符号扩展 |
| **Phase 2a** | `68b71dd` | `PipelineRegs.scala`, `HazardUnit.scala`, `test_hazards.S` | 五级流水线切分、三级前递优先级、Load-Use 气泡、EX 分支冲刷、多周期总线握手 |
| **Phase 2b** | `f8aaae2` | `MulDivUnit.scala`, `CsrFile.scala`, `test_muldiv.S`, `apps/bench` | RV32M 乘除边角（`/0`、`INT_MIN/-1`）、可综合硬件 PMU 周期账单 |
| **Phase 3a** | `fd82c28` | `Bpu.scala`, `exp_bp.py` | BTB + 2-bit PHT / GShare + 8 项推测 RAS、EX 验证与 0 周期命中 |
| **Phase 3b** | `660b7c9` | `ICache.scala`, `DCache.scala`, `apps/cache_bench`, `exp_cache.py` | `SyncReadMem` BRAM 推断、流式单周期取指、写回缓存与 `FENCE` 脏行刷回、停顿期 WB 旁路锁存 Bug 修复 |
| **Phase 4** | `17f00fd` | `Bpu.scala`, `MulDivUnit.scala` (`MulPipe` + `DivUnit`) | IF 推测 GHR + 检查点恢复、Tournament 选择器、EX→MEM 两级流水化乘法器（消除 71.5% MDU 停顿） |
| **Phase 5** | `6bf6c76` | `CsrFile.scala`, `Clint.scala`, `test_traps.S`, `apps/timer_irq` | M-Mode 精确异常（`ECALL`/`EBREAK`/非法指令/`MRET`）与 CLINT 抢占式硬件定时中断 |
| **Phase 6** | `3878c95` | `DualIssueCore.scala`, `DualRegFile.scala`, `apps/ilp_bench`, `exp_superscalar.py` | 非对称 2-Wide 顺序超标量（4R2W 寄存器堆、指令对 RAW/WAW 检查、滑移缓冲、双提交 DiffTest），突破 **1.625 IPC** |
| **Phase 7** | `cbf675d` | `MyRvFpgaTop.scala`, `OnChipBram.scala`, `UartTx.scala`, `fpga_sim_main.cpp` | 独立可综合 FPGA SoC：16 KB 双口 BRAM 固件自举 + 8N1 硬件 UART TX + 物理引脚波形采样解码验证 |
| **Phase 7b** | `2cefbf7` | `sw/apps/coremark/` (`core_portme.h/.c`), `Makefile` (`make coremark`) | 官方 EEMBC CoreMark 裸机移植、硬件 PMU 定点 `CoreMark/MHz` 统计与 4 项官方 CRC 全校验 |
| **Phase 8a** | `cd8fed2` | `StoreBuffer.scala`, `MyRvSocTop.scala`, `exp_sb.py` | 4 项写缓冲（0 周期吸收 Store、按字节精确 Store-to-Load Forwarding、MMIO/`FENCE` 严格保序） |
| **Phase 8b** | `0d5b9b0` | `OooCore.scala`, `Bpu.scala` (Dual-Slot), `MulDivUnit.scala` (`flush`) | **2-Wide 乱序执行核心**：IFQ(8) + RAT(32) + ROB(16) + AluRS(6) + MduRS(2) + OoO LSQ(4) + 3 端口 CDB + Dual-Slot BPU + 1 周期 ROB 队头精确回滚，CoreMark 达 **4.463 CoreMark/MHz**（`ilp_bench` **1.995 IPC**） |
| **Phase 9** | `4084169` | `ICache.scala` (Stream Prefetcher), `EmitVerilog.scala` (`--cache 4k`), `exp_ooo.py` | Next-Line 硬件流预取器（1 周期预取命中提升 + 在途合并）+ 4 KB 2-Way BRAM 缓存 + 全路线 A 一键对比脚本 `make exp-ooo`，10 周期主存 CoreMark 达 **3.133 CoreMark/MHz (2.12×)** |
| **Phase 10a** | `34e1cfa` | `AmoAlu.scala`, `OooCore.scala`, `MyRvCore.scala`, `test_atomic.S` | **RV32A 原子扩展**：`LR.W`/`SC.W` 保留集 + 全部 9 条 `AMO*.W` 指令，顺序/乱序双核均通过 Spike DiffTest |
| **Phase 10b** | `d8171f2` | `sim_main.cpp` (UART RX/交互终端), `sw/os/myrv_rtos/` (`trap.S`, `main.c`) | 双向 NS16550 UART + 抢占式多任务 RTOS（`MyRvRTOS`：CLINT 定时轮转 + `ECALL` 让权 + RV32A 自旋锁 + 交互式 Shell） |
| **Phase 11a** | `6a17ab0` | `CsrFile.scala`, `OooCore.scala`, `test_priv_msu.S` | **M/S/U 三特权级**、完整 S-Mode CSR、`medeleg`/`mideleg` 异常委托、`SRET`/`SFENCE.VMA` 与运行时特权级越权检查 |
| **Phase 11b** | `399711f` | `Sv32Mmu.scala`, `OooCore.scala`, `MyRvSocTop.scala`, `test_sv32.S` | **Sv32 硬件 MMU**：8 项 I-TLB + 8 项 D-TLB（支持 ASID/Global）+ 两级硬件页表遍历器 PTW（4 MiB 大页 + 4 KiB 页）+ 精确取指/读/写缺页异常（cause 12/13/15） |
| **Phase 11c** | `8e11f68` | `sw/os/myrv_vm_os/` (`boot.S`, `kernel.c`) | **虚拟内存多进程操作系统 `MyRvOS`**：M-Mode Mini-SBI + S-Mode 内核（`sscratch` 栈切换）+ 双独立地址空间 U-Mode 进程（同处虚拟地址 `0x0040_0000`）+ 硬件 `SIGSEGV` 越权隔离，**61,303 条 OS 指令逐条通过 Spike DiffTest！** |

---

## 三、全套实测微架构实验数据

### 1. 硬件规模演进（Yosys 综合，`enableSimDebug = false`）

| 阶段 | 配置说明 | Yosys 总单元数（Cells） | 关键模块说明 |
| :--- | :--- | ---: | :--- |
| Phase 0 | 最小骨架 | 110 | 仅 PC 自增 |
| Phase 1 | RV32I 单周期 | 8,373 | `RegFile` (5,260), `Alu` (1,520) |
| Phase 2a | 5 级顺序流水线 | 9,339 | +流水线寄存器, `HazardUnit` (91) |
| Phase 2b | + RV32M + Zicsr PMU | 23,601 | `MulDivUnit` (10,901), `CsrFile` (3,046) |
| Phase 3a | + BPU (`GShareRas`, 128 PHT) | 39,591 | `Bpu` (15,727) |
| Phase 3b | + 1KB 2-Way I$/D$ (`SyncReadMem`) | 49,585 | `ICache` (1,986+SRAM), `DCache` (5,898+SRAM) |
| Phase 4 | + `Tournament` (512 PHT) + `MulPipe` | 68,855 | `Bpu` (34,927), `MulPipe` (9,261), `DivUnit` (1,592) |
| Phase 5 | + M-Mode Traps + `Clint` | 70,873 | `Clint` (1,173), `CsrFile` (3,892) |
| Phase 6 | 2-Wide 顺序超标量 (`DualIssueCore` + 1KB 2-Way) | 82,090 | 相比 1-Wide 仅增 **+15.8%**（`DualRegFile` 11,887） |
| Phase 7 | 独立 FPGA SoC (`MyRvFpgaTop`, 2-Wide + BHT2 + 16KB BRAM + 8N1 UART) | 67,824 | `OnChipBram` (287+BRAM), `UartTx` (239+FIFO) |
| Phase 8a | + 4-Entry `StoreBuffer` | 85,154 | `StoreBuffer` 仅 **3,064** 单元 |
| Phase 8b | **2-Wide 乱序核心** (`OooCore` + Dual-Slot BPU + 1KB 2-Way + SB) | 161,839 | `OooCore` (74,455 本地) + Dual-Slot `Bpu` (50,153) |
| Phase 9 | 2-Wide 乱序 + 4KB 2-Way I$/D$ + Prefetch + SB | 177,119 | `ICache` (10,457+BRAM), `DCache` (12,562+BRAM) |
| Phase 10a | + `RV32A` 原子扩展 (`AmoAlu` + LR/SC 保留集) | 180,472 | `AmoAlu` 仅 **859** 单元 |
| Phase 11b | **全功能 OS 旗舰核** (+ M/S/U 特权级 + `Sv32Mmu` I/D-TLB & PTW) | **197,960** | `Sv32Mmu` 仅 **9,945** 单元，`CsrFile` 5,128 单元，100% Yosys 可综合 |

### 2. 路线 A 核心架构总对比（`make exp-ooo`，理想内存 `mem_latency = 0`）

> 所有 CoreMark 均通过官方 4 项 CRC 校验（`seedcrc=0xe9f5`, `crclist=0xe714`, `crcmatrix=0x1fd7`, `crcstate=0x8e3a`, `crcfinal=0xe714`），指令数精确为 **276,956**（与 Spike 一致）。

| 处理器架构 | CoreMark/MHz | CoreMark Cycles | CM IPC | BPU 准确率 | `apps/bench` IPC | `apps/ilp_bench` IPC |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| Spike 理想 1.0 IPC 参考 | 3.610 | 276,950 | 1.000 | — | — | — |
| **1-Wide Scalar** (Tournament + MulPipe) | 3.255 (1.00×) | 307,171 | 0.901 | 93.5% | 0.850 | 0.999 |
| **2-Wide In-Order Superscalar** (`--width 2`) | 3.573 (1.10×) | 279,850 | 0.989 | 76.0% | 0.961 | 1.625 |
| **2-Wide Out-of-Order** (`--ooo` + Dual-Slot BPU) | **4.463 (1.37×)** | **224,048** | **1.236** | **93.5%** | **1.232** | **1.995** |

> **关键体系结构洞察**：
> 1. 顺序 2-Wide 超标量在 `DualIssueCore` 中仅查询 Slot 0 (`pc`) 的 BPU，导致奇地址分支预测率跌至 `76.0%`；`OooCore` 引入 **Dual-Slot BPU (`pc` & `pc+4`)** 后准确率恢复至 `93.5%`（CoreMark 误预测从 13,250 骤降至 3,541）。
> 2. 乱序后端（6 项 AluRS 双发射 + 4 项 OoO LSQ 转发 + 16 项 ROB）彻底消除了 Load-Use 与伪依赖停顿：在 `ilp_bench` 上达到 **1.995 IPC（2-Wide 理论上限的 99.75%）**，在真实工业基准 CoreMark 上超越 1-Wide 标量 **+37.1%**、超越 2-Wide 顺序超标量 **+24.9%**！

### 3. 路线 A 访存层次 + 乱序叠加收益（`make exp-ooo`，真实 10 周期主存 `mem_latency = 10`）

| 演进配置（均含 Tournament BPU + MulPipe） | CoreMark/MHz | 加速比 | CM Cycles | CM IPC | I$ Miss | D$ Miss | `apps/bench` IPC |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 2-Wide In-Order + 1KB 2-Way (SB OFF) | 1.481 | 1.00× | 675,128 | 0.410 | 5,135 | 723 | 0.422 |
| + **Store Buffer** (`--sb on`) | 1.520 | 1.03× | 657,888 | 0.420 | 5,135 | 723 | 0.439 |
| + **2-Wide Out-of-Order** (`--ooo`) | 1.968 | 1.33× | 507,994 | 0.545 | 5,364 | 742 | 0.588 |
| + **Next-Line I$ Prefetcher** (`--prefetch on`) | 1.980 | 1.34× | 505,016 | 0.548 | 5,309 | 744 | 0.592 |
| + **4KB 2-Way I$/D$** (`--cache 4k`) | **3.133** | **2.12×** | **319,114** | **0.867** | **1,642** | **62** | **0.928** |

> **为什么 1 KB 缓存下 Next-Line Prefetcher 仅提速 `+0.6%`？（带宽 vs 及时性定律）**
> 2-Wide 取指 2 周期即可消耗完一条 16 字节（4 条指令）缓存行，但 32-bit 窄总线在 10 周期延迟下回填下一行需要 `4 × 11 = 44` 周期——预取刚启动 2 周期 CPU 就追上来了（触发在途合并）。而当工作集扩容至 4 KB 2-Way 后，CoreMark 热循环进入缓存，I$ Miss 骤降 **69%**、D$ Miss 骤降 **92%**，叠加乱序执行使真实主存 CoreMark/MHz 暴涨至 **3.133（2.12×）**！

### 4. 前序微架构专项实验回顾（Phase 3–7）
- **分支预测 & 流水化乘法（Phase 4，`make exp-bp`）**：`AlwaysNotTaken` (0.698 IPC) → `MulPipe` 消除 71.5% MDU 停顿 → `Tournament + RAS` 达 83.6% 准确率 / 0.850 IPC（1.22×）。
- **缓存与相联度（Phase 3b，`make exp-cache`）**：1 KB 冲突测试 `cache_bench` 在 Direct-Mapped 下发生 2,048 次颠簸（0.035 IPC），2-Way LRU 降至 **0 Miss（0.608 IPC，17.4× 提升）**。
- **独立 FPGA SoC 物理引脚验证（Phase 7，`make test-fpga` & `make synth-fpga`）**：`MyRvFpgaTop` 从 1-bit `io_uartTx` 波形解码出全部 109 字节 `hello_c` 串口输出并点亮 `io_ledPass`。

### 5. Phase 10–11 操作系统与虚拟内存实验验证
- **抢占式多任务 RTOS（`make rtos` / `make rtos-interactive`）**：在 2-Wide 乱序 + 4 KB 缓存（`lat=10`）上实测完成 12 次 CLINT 定时抢占、28 次任务上下文切换、16 次 `RV32A` 原子操作，4 个并发任务（交互 Shell / 斐波那契计算 / 环形队列 / Idle）通过 `LR.W/SC.W` 自旋锁安全共享串口；使用 `make rtos-interactive` 可直接在终端键盘输入 `help`/`ps`/`stats`/`quit` 实时交互。
- **虚拟内存多进程 OS（`make vm-os`）**：M-Mode Mini-SBI 引导 S-Mode 内核，为 `proc_a (PID 1, ASID 1)` 和 `proc_b (PID 2, ASID 2)` 构造两套独立的 Sv32 两级页表——两进程均在相同虚拟地址 `0x0040_0000` 运行并读写 `0x0040_1000` 互不干扰（`0xaaaa1111` vs `0xbbbb2222`）；`proc_b` 越权读取内核地址 `0x8000_0000` 被硬件 MMU 精准拦截为 Load Page Fault (`scause=13, stval=0x80000000`) 并被内核 `SIGSEGV` 杀死而不影响 `proc_a`。整套 OS 共 **61,303 条退休指令** 100% 逐指令匹配 Spike DiffTest！

---

## 四、未来进一步扩展方向

路线 A（乱序执行 + 缓存层次 + CoreMark）与路线 B（RV32IMA + M/S/U + Sv32 MMU + 多任务 RTOS + 虚拟内存多进程 OS）均已完整打通！后续可选进阶方向：
1. **深度乱序升级（路线 A+）**：独立物理寄存器堆（PRF + FreeList）+ EX 早期分支恢复（Checkpoint）+ 非阻塞 MSHR D-Cache + TAGE 分支预测。
2. **多核 SMP + MESI 缓存一致性（路线 C）**：双核监听一致性总线 + 共享 L2 Cache + 真多核原子锁验证。
3. **真实 FPGA 上板交互（路线 D）**：为 `MyRvFpgaTop` 加入硬件 UART RX 与板级引脚约束，把 `MyRvRTOS` / `CoreMark` 烧录到真实开发板运行。
