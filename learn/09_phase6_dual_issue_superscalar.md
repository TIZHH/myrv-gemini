# 09. Phase 6：2-Wide 非对称顺序超标量与阿姆达尔定律实证

- **对应 Commit**：`3878c95`（`phase6: implement 2-wide asymmetric in-order superscalar core (IPC > 1.6!)`）
- **核心文件**：`myrv/src/myrv/core/DualIssueCore.scala`、`myrv/src/myrv/core/DualRegFile.scala`、`sw/apps/ilp_bench/main.c`、`scripts/exp_superscalar.py`

---

## 一、核心原理知识

### 1. 指令级并行（ILP）与突破 IPC = 1.0 天花板
单发射标量处理器每拍最多取 1 条、发 1 条、退休 1 条指令，物理上限就是 `IPC ≤ 1.0`。
但程序里常常存在彼此无关的指令（例如循环展开后的 4 路累加、或者一边算地址一边做计数器加 1）。**超标量（Superscalar）** 通过在一个时钟周期内**同时取指、译码、发射、执行并写回 2 条（或更多）指令**，把峰值 IPC 提升到 **2.0**！

### 2. 对称 vs 非对称 2-Wide 发射设计
把整套 CPU（包括 D-Cache 端口、乘除法器、CSR、分支单元）全部翻倍代价巨大。工程上极高性价比的方案是**非对称双发射（Asymmetric Dual-Issue，经典 Intel Pentium P5 / ARM Cortex-A7 架构）**：
- **Pipe 0（全功能主管线）**：能执行全部 RV32IM + Zicsr + 访存 + 分支 + 异常。
- **Pipe 1（轻量化副管线）**：仅需一个额外 ALU（1,520 单元！），专门在同拍并行执行一条**与 Slot 0 无依赖的纯 ALU 指令**！

### 3. 双发射必须检查的 4 类发射条件与“部分发射滑移”
在 ID 级同时看到两条指令 `(Slot 0, Slot 1)` 时，Slot 1 能否与 Slot 0 同拍发射，必须同时满足：
1. **结构约束**：Slot 1 是纯 ALU（非访存、非乘除、非分支、非 CSR/Trap），且 Slot 0 不是会改控制流或串行化的指令（非分支、非 Trap/CSR/Fence）。
2. **组内 RAW 依赖**：Slot 1 的 `rs1`/`rs2` 不能读取 Slot 0 正在写的 `rd`（`rd0 != 0`）。
3. **组内 WAW 冲突**：若 Slot 0 和 Slot 1 写同一个 `rd`，需禁止同发或确保年轻者（Slot 1）写回优先。
4. **跨级 Load-Use / Mul-Use**：Slot 1 若依赖 EX 级的 Load/MUL，也只能留到下一拍。
- **当 Slot 0 能发、Slot 1 不能发怎么办？（部分发射滑移 Partial-Issue Skid）**
  不能把 Slot 1 丢掉重新去取！直接把 Slot 1 **原地左滑到下一拍的 Slot 0 位置**，同时冻结取指 1 拍——保证零指令丢失、最小气泡！

---

## 二、MyRV-Gemini 项目实现详解

1. **零成本 2-Wide 取指（复用 `ICache` 128-bit 缓存行！）**：
   我们的 `ICache` 一行本来就是 128 位（4 条指令），只需在 `IMemBus` 增加 `respData1` 和 `respSlot1Valid`：只要 `PC` 不在缓存行末尾（`wordOff != 3`），`ICache` **免费在一拍内同时吐出 `PC` 和 `PC+4` 两条指令**！
2. **`DualRegFile.scala`（4R2W 寄存器堆）**：
   4 个组合读口 + 2 个写口，写优先顺序严格为：**WB Slot 1（最新） > WB Slot 0（次新） > 寄存器阵列**；同时前递网络扩展到检查 4 个上游生产者（EX/MEM Pipe 1 > Pipe 0 > MEM/WB Pipe 1 > Pipe 0）。
3. **双退休 `CommitDebugIO`**：
   扩展出 `valid1/pc1/inst1/rdWen1/rdAddr1/rdData1`，`sim_main.cpp` 每拍按顺序先记录 Slot 0 再记录 Slot 1，从而继续享受 **100% Spike 逐指令 DiffTest**！
4. **硬件代价极低**：Yosys 综合从 `70,873` → `82,090` 单元，仅增加 **+15.8%** 面积！
5. **实测数据与阿姆达尔定律（Amdahl's Law）震撼实证**：
   - 高 ILP 负载 `apps/ilp_bench`（4 路独立 ALU 累加）：1-Wide `0.999 IPC` → 2-Wide **`1.625 IPC`（1.63×，首次强势突破 1.0 IPC！）**；即使在 10 周期慢 RAM + 1KB Cache 下也高达 **`1.418 IPC`**！
   - 混合负载 `apps/bench`（理想内存）：`0.850` → **`0.961 IPC`（1.13×）**。
   - **关键洞察**：但在 `1KB Cache @ 10-cycle RAM` 下，`apps/bench` 从 `0.419` 只微升到 `0.422 IPC`！为什么？因为 **51% 的时间全卡在 Cache Miss 和顺序停顿上**——顺序超标量遇到 Miss 时全核停摆！这直接引出了后面 **Store Buffer（Phase 8a）** 和 **乱序执行（Phase 8b）** 的必要性！

---

## 三、动手实验与观察

```bash
git diff 6bf6c76..3878c95 -- myrv/src/myrv/core/

git checkout 3878c95
make exp-superscalar
git checkout main
```

- **GTKWave 观察重点**：在 `ilp_bench` 波形中打开 `io_dbg_valid`、`io_dbg_valid1`、`io_dbg_pc`、`io_dbg_pc1`、`canDualIssue` 和 `skidValid`，观察大部分周期两条退休信号同时为 1 的双发射盛况！
- **思考题**：如果把 `DualIssueCore` 里的 `Bpu` 也像后来 `OooCore` 那样加上 `Slot 1 (pc+4)` 分支预测，你觉得 `apps/bench` 和 CoreMark 的 IPC 会提高多少？

---

下一章：[10_phase7_fpga_soc_and_coremark.md](10_phase7_fpga_soc_and_coremark.md) — 走出仿真器：可综合独立 FPGA SoC 与官方 EEMBC CoreMark 跑分！
