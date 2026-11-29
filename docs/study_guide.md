# MyRV-Gemini 逐 Commit 微架构学习指南与实验报告

本项目将一颗 **RV32IM + 分支预测 + I/D-Cache + 硬件 PMU** 处理器拆分为 **6 个递进式功能 Commit**，每个 Commit 均可独立编译、生成 SystemVerilog、通过 Verilator 仿真、**Spike 逐指令 DiffTest** 以及 **Yosys 可综合性检查**。

---

## 一、如何按 Commit 循序渐进学习

你可以用 `git log --oneline` 查看提交历史，并用 `git checkout <commit>` 或 `git diff <prev>..<curr>` 对照学习：

```bash
# 查看完整提交历史
git log --oneline --stat

# 例如：对比单周期 CPU (Phase 1) 到五级流水线 (Phase 2a) 的改动
git diff ee09ed7..68b71dd -- myrv/src/myrv/core/

# 切到任意阶段亲自运行仿真并导出 FST 波形用 GTKWave 查看
git checkout 68b71dd
make sim
python3 scripts/run_tests.py --suite pipeline --march rv32i --trace
gtkwave sw/build/pipeline/test_hazards/test_hazards.fst
```

---

## 二、各阶段学习要点与阅读路径

### 1. Phase 0 (`28da8f7`)：工程脚手架与验证闭环
- **核心文件**：`build.mill`、`myrv/src/myrv/bus/MemBus.scala`、`sim/sim_main.cpp`、`scripts/difftest.py`、`scripts/yosys_check.ys`
- **学习重点**：
  - 理解 `CoreConfig(enableSimDebug = true/false)` 如何通过 Chisel 的 `Option[CommitDebugIO]` 做到「仿真带 DiffTest 钩子、综合零额外开销」。
  - 理解 `sim_main.cpp` 如何通过 `0x1000_0000`（NS16550 兼容 UART）和 `tohost` 符号实现与 Spike 完全一致的裸机运行环境。
  - 理解 `scripts/difftest.py` 如何抓取 Spike 的 `--log-commits` 日志，从 `0x8000_0000` 起逐条比对 `(pc, inst, rd, wdata)`。

### 2. Phase 1 (`ee09ed7`)：RV32I 单周期基线
- **核心文件**：`InstDefs.scala`、`Decoder.scala`、`ImmGen.scala`、`RegFile.scala`、`Alu.scala`、`BranchUnit.scala`、`Lsu.scala`、`MyRvCore.scala`
- **学习重点**：
  - Chisel 中用 `BitPat` + `ListLookup` 写清晰译码表的方法，以及 `ChiselEnum.safe` 消除综合告警。
  - `LsuAligner` 如何按地址低 2 位做字节/半字移位、生成 4-bit `wmask`，以及 `LB/LH` 符号扩展 vs `LBU/LHU` 零扩展。
  - 观察 `apps/hello_c` 在单周期核心上 **IPC = 1.000**（2,271 周期完成 2,271 条指令）。

### 3. Phase 2a (`68b71dd`)：经典五级顺序流水线
- **核心文件**：`PipelineRegs.scala`、`HazardUnit.scala`、`MyRvCore.scala`、`sw/tests/pipeline/test_hazards.S`
- **学习重点**：
  - 用 `git diff ee09ed7..68b71dd` 直观看到同一批 Phase 1 组合逻辑模块如何被 `IfIdReg / IdExReg / ExMemReg / MemWbReg` 切分为 5 级流水。
  - 重点看 `HazardUnit.scala` 中的三条前递优先级：**EX/MEM → EX**（高于）**MEM/WB → EX**（高于）**WB → ID 寄存器堆内部旁路**；同时注意 `JAL/JALR` 的写回数据是 `pc4` 而非 `aluOut`。
  - 观察 `sw/tests/pipeline/test_hazards.S` 的波形，重点看 `loadUseHazard` 插入气泡（bubble）与分支跳转在 EX 级冲刷 `IF/ID`、`ID/EX`（2 周期惩罚）。

### 4. Phase 2b (`f8aaae2`)：RV32M 多周期乘除法与硬件 PMU
- **核心文件**：`MulDivUnit.scala`、`CsrFile.scala`、`sw/tests/rv32m/test_muldiv.S`、`sw/apps/bench/main.c`
- **学习重点**：
  - **FPGA 友好设计**：乘法用统一 33×33 有符号寄存器流水乘法（2 周期，可映射到 FPGA DSP48），除法用 32 周期恢复余数迭代除法器，避免组合逻辑炸时序；对 `div by 0` 和 `INT_MIN / -1` 做 1 周期快路径。
  - **可综合性能计数器（PMU）**：`CsrFile.scala` 中的 `mcycle`、`minstret` 和 `mhpmcounter3..9` 全部是可综合硬件寄存器，跑在仿真或真实 FPGA 上都能通过串口直接打印精确的周期账单：
    `总周期(38,736) ≈ 指令数(27,074) + 分支误预测惩罚(3,180×2=6,360) + Load-Use(203) + MDU(5,100)`。

### 5. Phase 3a (`fd82c28`)：前端分支预测（BTB / 2-bit BHT / GShare / RAS）
- **核心文件**：`Bpu.scala`、`MyRvCore.scala`、`scripts/exp_bp.py`
- **学习重点**：
  - IF 级预测元数据（`predTaken`, `predTarget`, `predPhtIdx`, `predRasSp`）随指令流经 `IF → ID → EX`，EX 级比对真实结果，预测正确 **0 周期惩罚**，误预测时跳转到 `actualNextPc`（兼容「预测跳但实际不跳」回退到 `pc+4`）。
  - 观察 `GShareRas` 中 RAS 栈指针（`rasSp`）的推测压栈/弹栈与 EX 级检查点恢复机制。

### 6. Phase 3b (`660b7c9`)：FPGA 友好 `SyncReadMem` I-Cache & 写回 D-Cache
- **核心文件**：`myrv/src/myrv/cache/ICache.scala`、`myrv/src/myrv/cache/DCache.scala`、`MyRvSocTop.scala`、`sw/apps/cache_bench/main.c`
- **学习重点**：
  - **BRAM 推断**：Data Array 和 Tag Array 均使用 Chisel `SyncReadMem`，Yosys 综合自动保留为独立存储模块（`dataArrays_32x128` / `tagArrays_32x23`），不会展开成海量触发器。
  - **流式单周期取指（Streaming Fetch）**：`ICache` 在 `sLookup` 命中同时拉高 `cpu.reqReady`，配合 `MyRvCore` 的 `imemStreamReq` 直接把下一条 `predPc` 送入 `SyncReadMem`，使同步读 BRAM 也能实现 **I-Cache 命中 0 停顿（峰值 1 指令/周期）**。
  - **经典流水线 Bug 案例**：看 `MyRvCore.scala` 中 `when(memStall || exStall) { idEx.rs1Data := fwdRs1; idEx.rs2Data := fwdRs2 }`——当多周期 D-Cache 停顿时，`MEM/WB` 会排空写回寄存器堆，若被冻结的 `ID/EX` 不提前锁存旁路数据，解除停顿后会读到旧值。这是一个教科书级的真实 Bug。
  - **写回缓存与 `FENCE`**：`DCache` 采用 Write-Back + Write-Allocate + MMIO 直通（`< 0x8000_0000`），并通过标准 RISC-V `fence` 指令触发脏行刷回主存。

---

## 三、实测微架构实验数据汇总

### 1. 硬件规模演进（Yosys 综合，`enableSimDebug = false`）

| 阶段 | 核心特性 | Yosys 总单元数（Cells） | 主要增量模块 |
| :--- | :--- | ---: | :--- |
| Phase 0 | 骨架（仅 PC 自增） | 110 | `MyRvCore` (110) |
| Phase 1 | RV32I 单周期基线 | 8,373 | `RegFile` (5,260), `Alu` (1,520), `Decoder` (403) |
| Phase 2a | 5 级流水线 + 前递/冒险检测 | 9,339 | 流水线寄存器 (+789), `HazardUnit` (91) |
| Phase 2b | + RV32M 多周期乘除 + Zicsr PMU | 23,601 | `MulDivUnit` (10,901), `CsrFile` (3,046) |
| Phase 3a | + BPU (`GShare + RAS`, 64 BTB / 128 PHT) | 39,591 | `Bpu` (15,727) |
| Phase 3b | + 1KB 2-Way I-Cache + 1KB 2-Way D-Cache | 49,585 | `ICache` (1,986 + SRAM), `DCache` (5,898 + SRAM) |

### 2. Phase 3a 分支预测器对比实验（`make exp-bp`，`apps/bench`，理想 0 周期内存）

| 分支预测器 | 周期数 (Cycles) | 指令数 | IPC | 误预测次数 | 预测准确率 | 加速比 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| `AlwaysNotTaken` (`--bp none`) | 38,732 | 27,074 | 0.698 | 3,180 | 24.3% | 1.00× |
| `BTB + 2-bit BHT` (`--bp bht2`) | **33,758** | 27,074 | **0.801** | **693** | **83.5%** | **1.15×** |
| `BTB + GShare + RAS` (`--bp gshare`) | 34,072 | 27,070 | 0.794 | 850 | 79.7% | 1.14× |

> **微架构洞察**：为什么 128 项 PHT 下简单的 `2-bit BHT` 略胜 `GShare`？
> 在较小的 PHT（128 项）下，`GShare` 用 7 位全局历史异或 PC 会把同一个紧循环分支分散到多个 PHT 表项中，增加了冷启动预热（warmup）与冲突别名（aliasing）；同时 GHR 在 EX 级延迟更新。你可以试着把 `CoreConfig.phtEntries` 调大到 `512` 或 `1024`，并改成 IF 级推测更新 GHR，再跑一次 `make exp-bp` 观察曲线反转！

### 3. Phase 3b 缓存层次与相联度实验（`make exp-cache`，`--bp bht2`，主存延迟 `mem_latency = 10`）

#### (A) 综合基准测试（12×12 矩阵乘 + 递归快排 + CRC32/除法）

| 缓存配置 | 周期数 (Cycles) | IPC | I$ Miss | D$ Miss | 加速比 |
| :--- | ---: | ---: | ---: | ---: | ---: |
| No Cache (`--cache none`) | 300,974 | 0.089 | 0 | 0 | 1.00× |
| 1 KB Direct-Mapped (`--cache dm`) | 69,119 | 0.391 | 69 | 339 | 4.35× |
| 1 KB 2-Way LRU (`--cache 2way`) | **66,584** | **0.406** | 69 | **286** | **4.52×** |

#### (B) 1 KB 步长冲突失效微基准（`apps/cache_bench`，两数组间隔 1024 B 交替读写）

| 缓存配置 | 周期数 (Cycles) | IPC | I$ Miss | D$ Miss | 加速比 |
| :--- | ---: | ---: | ---: | ---: | ---: |
| No Cache (`--cache none`) | 59,331 | 0.086 | 0 | 0 | 1.00× |
| 1 KB Direct-Mapped (`--cache dm`) | 144,363 | 0.035 | 6 | **2,048** | **0.41×**（抖动退化！） |
| 1 KB 2-Way LRU (`--cache 2way`) | **8,469** | **0.608** | 6 | **0** | **7.01×**（较 DM 快 **17.0×**） |

> **微架构洞察**：当两个热数组间隔正好等于 Direct-Mapped 缓存容量（1 KB）时，它们映射到完全相同的 Set，导致每次访存都触发写回 + 4 字行填充（2,048 次冲突缺失），性能甚至比无缓存还慢（0.41×）；同等 1 KB 容量改用 2 路组相联 LRU 后，冲突缺失直接归零，IPC 从 `0.035` 飙升至 `0.608`！

---

## 四、后续拓展方向（Phase 4 及进阶实验建议）

1. **FPGA 上板（Phase 4）**：
   - 运行 `make synth CHISEL_ARGS="--bp bht2 --cache 2way"` 生成无仿真钩子的纯可综合 [MyRvSocTop.sv](file:///home/zhao/Workspace/myrv-gemini/generated/synth/MyRvSocTop.sv)。
   - 在 FPGA 顶层模块中实例化 `MyRvSocTop`，将 `imem` / `dmem` 接到板载双口 BRAM（预装 `bench.bin`）和硬件 UART TX 控制器，即可在真实开发板串口看到同样的 PMU 报告。
2. **微架构课后练手题**：
   - **实验 A（BPU 调优）**：在 `Bpu.scala` 中实现 IF 级推测 GHR 更新 + 误预测恢复，对比 128/512/1024 项 PHT 的准确率变化。
   - **实验 B（乘法器流水化）**：将 `MulDivUnit` 的乘法与除法拆分，允许 `MUL` 与后续无依赖指令并行。
   - **实验 C（双发射 / 乱序执行）**：在现有 `MyRvCore` 之上尝试 2-wide In-Order 超标量，或引入 Scoreboard / Tomasulo + ROB。
