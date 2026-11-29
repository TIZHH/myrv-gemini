# MyRV-Gemini 逐 Commit 微架构学习指南与实验报告（Phase 0 → Phase 7）

本项目从零开始，用 **Chisel 6 + Mill 1.4** 逐步演化出一颗 **2-Wide 超标量 RV32IM + Tournament 分支预测 + 流水化乘法器 + 2-Way I/D-Cache + M-Mode 异常与 CLINT 定时中断 + 可综合独立 FPGA SoC（BRAM + 8N1 硬件 UART TX）** 处理器。

全流程划分为 **10 个功能清晰的 Git Commit**，每一个阶段均可独立编译、导出 FST 波形、通过 **Spike 逐指令 DiffTest** 以及 **Yosys 可综合性检查**。

---

## 一、如何按 Commit 循序渐进学习

```bash
# 查看完整提交历史
git log --oneline

# 对比任意两个阶段的微架构演进（例如单发射 -> 2-Wide 超标量）
git diff 6bf6c76..3878c95 -- myrv/src/myrv/core/

# 切到任意阶段跑测试并导出 FST 波形用 GTKWave 观察
git checkout 68b71dd
make sim
python3 scripts/run_tests.py --suite pipeline --march rv32i --trace
gtkwave sw/build/pipeline/test_hazards/test_hazards.fst
```

---

## 二、全阶段 Commit 导读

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
| **Phase 6** | `3878c95` | `DualIssueCore.scala`, `DualRegFile.scala`, `apps/ilp_bench`, `exp_superscalar.py` | 非对称 2-Wide 超标量（4R2W 寄存器堆、指令对 RAW/WAW 检查、部分发射滑移缓冲、双提交 DiffTest），突破 **1.625 IPC** |
| **Phase 7** | `cbf675d` | `MyRvFpgaTop.scala`, `OnChipBram.scala`, `UartTx.scala`, `fpga_sim_main.cpp` | 独立可综合 FPGA SoC：16 KB 双口 BRAM 固件自举 + 8N1 硬件 UART TX + 物理引脚波形采样解码验证 |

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
| Phase 6 | **2-Wide 超标量** (`DualIssueCore` + 2-Way Cache) | 82,090 | 相比 1-Wide 仅增 **+15.8%**（`DualRegFile` 11,887） |
| Phase 7 | **独立 FPGA SoC** (`MyRvFpgaTop`, 2-Wide + BHT2 + 16KB BRAM + 8N1 UART) | **67,824** | `OnChipBram` (287+BRAM), `UartTx` (239+FIFO) |

### 2. 分支预测与流水化乘法器调优（Phase 3a → Phase 4，`apps/bench`，理想内存）

| 配置 | 周期数 | 指令数 | IPC | 误预测次数 | 准确率 | MDU 停顿 | 加速比 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Phase 3a `AlwaysNotTaken`（阻塞乘法） | 38,732 | 27,074 | 0.698 | 3,180 | 24.3% | 5,100 | 1.00× |
| Phase 4 `AlwaysNotTaken` + `MulPipe` | 36,812 | 27,070 | 0.735 | 3,180 | 24.3% | **1,452** | 1.05× |
| Phase 4 `BTB + 2-bit BHT` + `MulPipe` | 31,838 | 27,070 | 0.850 | 693 | 83.5% | 1,452 | 1.22× |
| Phase 4 `Spec-GShare + RAS` + `MulPipe` | 32,192 | 27,070 | 0.840 | 870 | 79.3% | 1,452 | 1.20× |
| Phase 4 `Tournament + RAS` + `MulPipe` | **31,828** | 27,070 | **0.850** | **688** | **83.6%** | **1,452** | **1.22×** |

### 3. 缓存层次与相联度实验（Phase 3b，`make exp-cache`，主存延迟 `mem_latency = 10`）

| 基准测试 | No Cache | 1 KB Direct-Mapped | 1 KB 2-Way LRU |
| :--- | :--- | :--- | :--- |
| **综合基准 `apps/bench`** | 300,974 cyc (IPC 0.089, 1.00×) | 69,119 cyc (IPC 0.391, **4.35×**, D$ Miss 339) | **66,584 cyc** (IPC **0.406**, **4.52×**, D$ Miss **286**) |
| **1 KB 冲突微基准 `apps/cache_bench`** | 59,331 cyc (IPC 0.086, 1.00×) | 144,363 cyc (IPC 0.035, **0.41×**, D$ Miss **2,048**) | **8,469 cyc** (IPC **0.608**, **7.01×**, D$ Miss **0**) |

### 4. 单发射标量 vs 2-Wide 超标量对比（Phase 6，`make exp-superscalar`）

| 基准测试 & 存储配置 | 1-Wide Scalar | 2-Wide Superscalar | 提升与洞察 |
| :--- | :--- | :--- | :--- |
| **`ilp_bench`（4 路独立 ALU，无缓存）** | 10,423 cyc / **0.999 IPC** | **6,408 cyc / 1.625 IPC** | **1.63×**，突破 1.0 IPC 天花板！ |
| **`ilp_bench`（1 KB 2-Way Cache @ 10 cyc RAM）** | 10,963 cyc / **0.950 IPC** | **7,345 cyc / 1.418 IPC** | **1.49×**，真实 BRAM 缓存下仍稳定 >1.4 IPC |
| **`apps/bench`（混合代码，无缓存）** | 31,828 cyc / **0.850 IPC** | **28,142 cyc / 0.961 IPC** | **1.13×**（指令混合度与 RAW 依赖制约） |
| **`apps/bench`（1 KB 2-Way Cache @ 10 cyc RAM）** | 64,549 cyc / **0.419 IPC** | **64,142 cyc / 0.422 IPC** | **阿姆达尔定律实证**：当 51% 时间卡在 Cache Miss 上，加宽顺序发射收益极小，需扩大缓存或做乱序（OoO/MSHR）！ |

### 5. Phase 7 独立 FPGA SoC 验证（`make test-fpga` & `make synth-fpga`）
- **配置**：`MyRvFpgaTop`（2-Wide 超标量 + 2-bit BHT + 1 KB 2-Way I$/D$ + CLINT + 16 KB 双口 BRAM + 8N1 硬件 UART TX）。
- **物理引脚实测**：纯 Verilator 物理引脚仿真仅观测 `io_uartTx` 1-bit 串行波形与 `io_ledPass`，8N1 接收器成功从单线波形中逐比特采样解码出全部 **109 字节** `hello_c` 完整串口输出，并点亮 `io_ledPass = 1`（耗时 8,948 周期）；50 MHz / 115200 波特率配置通过 Yosys 综合（67,824 单元，BRAM/FIFO 均干净推断）。

---

## 四、未来进阶挑战（Phase 8+ 方向）

如果你学完 Phase 0 → Phase 7 后还想继续冲击更高难度的体系结构实验，这里有 3 条最经典的进阶路线：
1. **Phase 8a — 乱序执行后端（Tomasulo / Scoreboard + ROB + Rename）**：突破顺序超标量遇到 Cache Miss / Load-Use 时的全局停顿，配合非阻塞 D-Cache（MSHR）把 `apps/bench` 在 10 周期主存下的 IPC 推向新高。
2. **Phase 8b — 真实 FPGA 开发板烧录**：给 `generated/fpga_synth/MyRvFpgaTop.sv` 配一份对应板卡（Artix-7 / ECP5 / Tang Primer）的引脚约束文件（`.xdc` / `.lpf` / `.cst`），直接综合生成 bitstream 烧录，用串口助手 `minicom` / `picocom` 看真实板子跑出 PMU 报告。
3. **Phase 8c — 升级 RV64IMAC + Sv39 MMU + S/U 特权级**：加入压缩指令 C 扩展、原子操作 A 扩展、TLB 与页表遍历器，最终尝试启动 FreeRTOS 或精简 Linux！
