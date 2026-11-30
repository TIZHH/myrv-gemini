# 03. Phase 2a：经典五级顺序流水线与三大冒险处理

- **对应 Commit**：`68b71dd`（`phase2a: implement 5-stage in-order pipeline with forwarding, stalls & flushes`）
- **核心文件**：`PipelineRegs.scala`、`HazardUnit.scala`、`RegFile.scala`、`MyRvCore.scala`、`sw/tests/pipeline/test_hazards.S`

---

## 一、核心原理知识

### 1. 为什么要切分五级流水线？
单周期 CPU 一拍里串行做完 5 件事，频率上不去。如果我们在每两个阶段之间插入**流水线寄存器（Pipeline Registers）**，把工作拆成 **IF（取指）→ ID（译码）→ EX（执行）→ MEM（访存）→ WB（写回）** 5 级：
```
Cycle:   1     2     3     4     5     6
Inst 1: [IF ] [ID ] [EX ] [MEM] [WB ]
Inst 2:       [IF ] [ID ] [EX ] [MEM] [WB ]
Inst 3:             [IF ] [ID ] [EX ] [MEM] [WB ]
```
每条指令虽然仍需 5 拍走完（Latency 增加），但时钟周期可以缩短到原来的 ~1/5，稳态吞吐率依然接近 **1 指令/拍**，主频大幅提升！

### 2. 流水线带来的三大冒险（Hazards）及标准解法

#### (1) 数据冒险（RAW — Read After Write）
```asm
add  x1, x2, x3   # 拍 3 在 EX 算出 x1，但要到拍 5 的 WB 才写进 RegFile！
sub  x4, x1, x5   # 拍 3 在 ID 读 RegFile 时拿到的是旧 x1！
```
- **解法 A：数据前递（Forwarding / Bypass）**
  不等 WB 写回寄存器堆，直接把结果拉回 EX 入口：
  - **第一优先级（最新）**：`EX/MEM → EX` 前递（上一条指令刚在 EX 算完的 ALU / `PC+4` 结果）。
  - **第二优先级（次新）**：`MEM/WB → EX` 前递（上上条指令的 ALU / Load / `PC+4` 结果）。
  - **第三优先级**：`RegFile` 内部 **WB → ID 写优先旁路**（同一拍 WB 正在写 `x1`，ID 正在读 `x1`，直接返回写入新值）。
- **解法 B：Load-Use 1 周期气泡（Stall）**
  ```asm
  lw   x1, 0(x2)    # 数据要到拍 4 的 MEM 结束才从内存读回来！
  add  x3, x1, x4   # 拍 4 的 EX 就要用 x1 —— 物理上无法倒流时间！
  ```
  必须由 `HazardUnit` 在 ID 阶段提前识别：冻结 `PC` 与 `IF/ID` 1 拍，同时往 `ID/EX` 插入一个无效气泡（`idEx.valid := false.B`）；下一拍 `lw` 进入 WB，正好通过 `MEM/WB → EX` 前递给 `add`！

#### (2) 控制冒险（Branch / Jump Flush）
在没有分支预测时，IF 默认一直顺序取 `PC + 4`。直到分支指令到达 EX 阶段才发现“其实应该跳走”——此时 `IF/ID` 和 `ID/EX` 里已经取进了 2 条错误路径指令，必须立刻将它们**冲刷（Flush，`valid := false.B`）**并把 PC 重定向到真实目标（**2 周期分支惩罚**）。

#### (3) 结构/总线停顿（Multi-Cycle Memory Stall）
当开启 `--mem-latency N`（慢主存）时，MEM 阶段的 `lw/sw` 可能要等 `N` 拍才返回 `respValid`。此时必须**全局冻结** `PC`、`IF/ID`、`ID/EX`、`EX/MEM`，并向 `MEM/WB` 插入气泡防止重复提交；同时 IF 阶段如果有一笔在途取指请求正好撞上 EX 分支跳转，必须用 `imemDiscard` 标记把迟到的旧路径指令安全丢弃！

---

## 二、MyRV-Gemini 项目实现详解

### 1. `PipelineRegs.scala`：四组级间寄存器 Bundle
清晰定义了 `IfIdReg`、`IdExReg`、`ExMemReg`、`MemWbReg`，每组都带 `valid: Bool` 标志，用 `RegInit(0.U.asTypeOf(...))` 复位为全无效气泡。

### 2. `HazardUnit.scala`：极简前递与 Load-Use 检测
- `computeFwd(rsAddr)` 严格遵守 **EX/MEM 优先于 MEM/WB** 的顺序（解决连续两条指令都写同一个 `x1` 时的 WAW 覆盖问题！）：
  ```scala
  val memMatch = io.memValid && io.memRdWen && !io.memMemRead && (io.memRdAddr =/= 0.U) && (io.memRdAddr === rsAddr)
  val wbMatch  = io.wbValid  && io.wbRdWen  && (io.wbRdAddr =/= 0.U) && (io.wbRdAddr === rsAddr)
  Mux(memMatch, FwdSel.FROM_MEM, Mux(wbMatch, FwdSel.FROM_WB, FwdSel.NONE))
  ```
- 注意 `!io.memMemRead`：如果 MEM 阶段是 `lw`，其结果还没出来，绝不能误把 `exMem.aluOut`（那是访存地址！）前递给 EX！

### 3. `MyRvCore.scala`：IF 状态机与多周期握手
为了同时兼容 `mem_latency == 0`（同周期返回）和 `mem_latency >= 1`（多周期返回），IF 级维护了 3 个核心小状态：`imemPending`（有请求在途）、`imemDiscard`（在途请求因分支跳转需作废）、`imemBufValid`（取回的指令因后端停顿暂存一拍）。

### 4. 专门的冒险压测：`sw/tests/pipeline/test_hazards.S`
构造了背靠背 EX→EX 前递、MEM→EX 前递、WB→ID 旁路、双写同寄存器优先级、Load-Use 紧跟 ALU、Load-Use 紧跟 Branch、以及 `x0` 伪依赖（绝不能把 `x0` 当真依赖前递！）等全套死角测试，在 `MEM_LATENCY=0` 和 `MEM_LATENCY=3` 下均 100% 通过 Spike DiffTest！

---

## 三、动手实验与观察

```bash
git diff ee09ed7..68b71dd -- myrv/src/myrv/core/

# 切到 Phase 2a，同时测 0 延迟与 3 周期慢主存，并导出冒险测试波形
git checkout 68b71dd
make test-rv32i MEM_LATENCY=0
make test-rv32i MEM_LATENCY=3
python3 scripts/run_tests.py --suite pipeline --march rv32i --trace
gtkwave sw/build/pipeline/test_hazards/test_hazards.fst
git checkout main
```

- **GTKWave 观察重点**：在 `test_hazards.fst` 中同时打开 `ifId_pc`、`idEx_pc`、`exMem_pc`、`memWb_pc`、`hazard.io_fwdA`、`hazard.io_fwdB`、`hazard.io_loadUseHazard` 和 `exRedirect`，亲眼看一条指令斜着流过 5 个阶段，以及 Load-Use 发生时 `idEx_valid` 掉成 0 的那一拍气泡！
- **思考题**：如果 MEM 阶段因为慢主存 `memStall` 停顿了 5 拍，而此时 `memWb` 在第 1 拍就清空成气泡了，原本依赖 `MEM/WB → EX` 前递的 `idEx` 指令会出什么问题？（答案将在第 06 章的经典 Bug 复盘里揭晓！）

---

下一章：[04_phase2b_rv32m_and_pmu.md](04_phase2b_rv32m_and_pmu.md) — 给 CPU 加上硬件乘除法与性能计数器 PMU！
