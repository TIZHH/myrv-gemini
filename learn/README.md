# MyRV-Gemini 系统化微架构学习指引（从零到乱序执行 + Sv32 MMU + 操作系统）

欢迎来到 **MyRV-Gemini** 的配套教材目录！本文件夹按**从零入门 → 单周期 → 流水线 → 分支预测与缓存 → 异常中断 → 超标量 → FPGA SoC 与 CoreMark → 乱序执行 → RV32A/RTOS → 三特权级与 Sv32 虚拟内存 OS** 的严格时间顺序编排。

每一篇文档都采用统一的三段式结构：
1. **核心原理知识**：先抛开代码，用直白语言 + 示意图讲透背后的计算机体系结构与硬件设计原理；
2. **项目实现详解**：再精确对应到本仓库的 Git Commit 与源码模块，逐个拆解数据结构、状态机与关键设计权衡（包含真实踩过的硬件 Bug 复盘）；
3. **动手实验与波形观察**：给出可直接执行的命令、GTKWave 推荐观测信号以及进阶改造小练习。

---

## 阅读顺序与章节目录

| 序号 | 文档 | 对应阶段 & Commit | 核心主题 |
| :--- | :--- | :--- | :--- |
| **00** | [00_scala_chisel_and_tools.md](00_scala_chisel_and_tools.md) | 前置必修 | Scala 精简语法、Chisel 6 硬件构造思维、Mill / Verilator / GTKWave / Spike / Yosys 工具链 |
| **01** | [01_phase0_scaffold_and_difftest.md](01_phase0_scaffold_and_difftest.md) | Phase 0 (`28da8f7`) | 工程骨架、仿真/综合隔离（`enableSimDebug`）、Verilator 仿真驱动与 Spike DiffTest 原理 |
| **02** | [02_phase1_single_cycle_rv32i.md](02_phase1_single_cycle_rv32i.md) | Phase 1 (`ee09ed7`) | RV32I 指令编码、单周期 CPU 五大部件与裸机 C 运行环境（`crt0.S` / `link.ld`） |
| **03** | [03_phase2a_five_stage_pipeline.md](03_phase2a_five_stage_pipeline.md) | Phase 2a (`68b71dd`) | 五级流水线、三级前递优先级、Load-Use 停顿、分支冲刷与多周期总线握手 |
| **04** | [04_phase2b_rv32m_and_pmu.md](04_phase2b_rv32m_and_pmu.md) | Phase 2b (`f8aaae2`) | RV32M 硬件乘除法算法与边角规范、Zicsr 与可综合硬件 PMU 性能计数器 |
| **05** | [05_phase3a_branch_prediction.md](05_phase3a_branch_prediction.md) | Phase 3a (`fd82c28`) | 动态分支预测：BTB、2-bit PHT、GShare 全局历史与 RAS 返回地址栈 |
| **06** | [06_phase3b_icache_and_dcache.md](06_phase3b_icache_and_dcache.md) | Phase 3b (`660b7c9`) | I$/D$ 缓存原理、Direct-Mapped vs 2-Way LRU、Write-Back 与 `FENCE`、BRAM 推断与停顿前递 Bug 复盘 |
| **07** | [07_phase4_tournament_bpu_and_mulpipe.md](07_phase4_tournament_bpu_and_mulpipe.md) | Phase 4 (`17f00fd`) | 推测 GHR 检查点恢复、Tournament 竞争预测器与 EX→MEM 两级流水化乘法器 |
| **08** | [08_phase5_traps_and_clint_irq.md](08_phase5_traps_and_clint_irq.md) | Phase 5 (`6bf6c76`) | 精确异常与异步中断、M-Mode CSR、`ECALL`/`MRET` 与 CLINT 硬件定时中断 |
| **09** | [09_phase6_dual_issue_superscalar.md](09_phase6_dual_issue_superscalar.md) | Phase 6 (`3878c95`) | 指令级并行（ILP）、非对称 2-Wide 超标量、4R2W 寄存器堆、滑移缓冲与阿姆达尔定律实证 |
| **10** | [10_phase7_fpga_soc_and_coremark.md](10_phase7_fpga_soc_and_coremark.md) | Phase 7 (`cbf675d`) & 7b (`2cefbf7`) | 独立 FPGA SoC（16KB BRAM + 8N1 硬件 UART TX 波形解码）与官方 EEMBC CoreMark 移植跑分 |
| **11** | [11_phase8a_store_buffer.md](11_phase8a_store_buffer.md) | Phase 8a (`cd8fed2`) | 写缓冲（Store Buffer）、0 周期写吸收、按字节精确 Store-to-Load Forwarding 与保序规则 |
| **12** | [12_phase8b_out_of_order_core.md](12_phase8b_out_of_order_core.md) | Phase 8b (`0d5b9b0`) | 2-Wide 乱序执行核心（Tomasulo、RAT、16-ROB、RS、3 端口 CDB、OoO LSQ、Dual-Slot BPU）与经典 Bug 复盘 |
| **13** | [13_phase9_prefetcher_and_4k_cache.md](13_phase9_prefetcher_and_4k_cache.md) | Phase 9 (`4084169`) | Next-Line 硬件流预取器（Jouppi Stream Buffer）、4KB 缓存与“预取带宽 vs 及时性”定律 |
| **14** | [14_phase10_rv32a_uart_and_rtos.md](14_phase10_rv32a_uart_and_rtos.md) | Phase 10a (`34e1cfa`) & 10b (`d8171f2`) | `RV32A` 原子扩展（`LR/SC` + `AMO`）、双向交互 UART 与抢占式多任务 RTOS（`MyRvRTOS`） |
| **15** | [15_phase11_msu_sv32_mmu_and_vm_os.md](15_phase11_msu_sv32_mmu_and_vm_os.md) | Phase 11a (`6a17ab0`), 11b (`399711f`), 11c (`8e11f68`) | M/S/U 三特权级、Sv32 MMU（I/D-TLB + 两级硬件 PTW + 缺页异常）与虚拟内存多进程 OS（`MyRvOS`） |

---

## 高效学习建议

```bash
# 1. 在任意章节，随时查看该 Commit 的纯增量改动（最推荐的学习动作！）
git show <commit-hash> --stat
git diff <prev-commit>..<commit-hash> -- myrv/src/

# 2. 切到历史某一阶段亲手跑一遍仿真和波形（学完记得 git checkout main 回来）
git checkout <commit-hash>
make test
python3 scripts/run_tests.py --suite pipeline --trace
gtkwave sw/build/pipeline/test_hazards/test_hazards.fst
git checkout main
```

> **提示**：如果你正在学习某个模块并想验证自己的理解，最好的方式是**故意改坏一行代码**或**自己调整参数**（例如改变 ROB 大小、改写前递条件、关闭 Store Buffer），然后跑 `make test` 看 Spike DiffTest 报什么错、再打开 GTKWave 找到出错的那一拍！
