# 07. Phase 4：PMU 数据驱动调优——Tournament 预测器与流水化乘法器

- **对应 Commit**：`17f00fd`（`phase4: add Tournament BPU (speculative GHR) and 2-stage pipelined multiplier`）
- **核心文件**：`myrv/src/myrv/core/Bpu.scala`、`myrv/src/myrv/core/MulDivUnit.scala`、`myrv/src/myrv/core/MyRvCore.scala`

---

## 一、核心原理知识

Phase 3 结束后，看着 PMU 给出的周期账单，我们发现两个明显短板：
1. `apps/bench` 的 8×8 矩阵乘法导致高达 **5,100 拍 MDU 停顿**（其中 3,600+ 拍来自阻塞式 `MUL`）；
2. Phase 3a 的 `GShare` 在小表（128 项）+ EX 延迟更新 GHR 下准确率反而略低于 2-bit BHT。

### 1. 推测 GHR（Speculative GHR）与 Tournament 竞争预测器
- **为什么 GHR 必须在 IF 级推测更新？**
  当流水线在 IF 级连续遇到多条靠近的条件分支时，如果等第 1 条分支走到 EX 才更新 GHR，那么第 2 条分支在 IF 查 PHT 时看到的还是旧历史！
  **现代标准做法**：在 IF 级预测完成后**立刻把预测方向移入 `specGhr`**，同时把预测前的旧 `predGhr` 随指令送入流水线；一旦 EX 发现误预测，立刻用 `Cat(updGhr[k-2:0], actualTaken)` **精确回滚 `specGhr`**！
- **Tournament（锦标赛）混合预测器（经典 Alpha 21264 思想）**：
  局部 2-bit BHT 擅长简单循环，GShare 擅长路径相关分支——不如**两个都要**！
  再加一张 2-bit **Choice PHT（选择表）** 按 PC 索引：每当 Local 和 GShare 预测结果一正一反时，谁猜对了就把 Choice 计数器往谁那边拨 1 格！动态为每一条分支选出最强的预测器。

### 2. 把阻塞乘法改造成 EX → MEM 两级流水化乘法器（`MulPipe`）
乘法器面积不大，完全没必要让整个 CPU 停下来等 2 拍：
- **EX 级**：把扩展后的 33 位操作数锁存进 `aReg`、`bReg`（完美契合 FPGA DSP48 输入寄存器！），**不拉高 `exStall`**！
- **MEM 级**：组合计算 `aReg * bReg` 取高/低 32 位送入 `MEM/WB`！
- **冒险处理**：仅当紧挨着的下一条指令立刻要用乘法结果时，复用现有的 `HazardUnit` 插入 **1 周期 Mul-Use 气泡**（和 Load-Use 完全同构！）；只要两条 `MUL` 之间夹杂任意一条 `ADDI`/`LW`（如矩阵乘法循环），就能实现 **0 停顿全速流水**！

---

## 二、MyRV-Gemini 项目实现详解

1. **`Bpu.scala` 升级**：
   - 将 PHT 扩容至 512 项，新增 `BranchPredictorMode.Tournament`（`--bp tournament`）。
   - 同时维护 `localPht`、`gsharePht`、`choicePht`（初始化为弱偏向 Local `1.U`，避免冷启动阶段 GShare 还没热身时拖后腿！）。
   - `specGhr` 与 `rasSp` 均实现了 IF 推测更新 + EX 精确检查点恢复。
2. **`MulDivUnit.scala` 拆分**：
   - 拆成独立的 `MulPipe`（跨 EX → MEM 两级流水）与 `DivUnit`（仅 `DIV/REM` 走 32 周期 EX 阻塞）。
   - 在 `MyRvCore.scala` 中只需把 `HazardUnit` 的 `exMemRead`/`memMemRead` 加上 `|| isMulOp(...)`，零额外逻辑就完成了 Mul-Use 停顿与前递保护！
3. **PMU 实测收益（`apps/bench`，理想内存）**：
   - **MDU 停顿**：`5,100` 拍 → **`1,452` 拍（暴降 71.5%！只剩纯除法停顿）**！
   - **分支准确率**：`24.3%`（无预测）→ **`83.6%`**（`Tournament + RAS`），误预测从 3,180 次降到 **688 次**。
   - **总周期**：`38,732` → **`31,828`（IPC `0.698 -> 0.850`，+22%）**！

---

## 三、动手实验与观察

```bash
git diff 660b7c9..17f00fd -- myrv/src/myrv/core/

git checkout 17f00fd
make exp-bp
git checkout main
```

- **GTKWave 观察重点**：在 `apps/bench` 的矩阵乘法循环中观察 `mulPipe.aReg`、`mulPipe.io_memOut` 与 `exStall`，验证 `MUL` 执行期间 `exStall` 全程保持 0！
- **思考题**：为什么 `choicePht` 初始化为 `1.U`（弱选 Local）而不是 `2.U`（弱选 GShare）？如果程序很短（冷启动），哪一种初始值误预测更少？

---

下一章：[08_phase5_traps_and_clint_irq.md](08_phase5_traps_and_clint_irq.md) — 迈向操作系统的第一步：精确异常与 CLINT 定时中断！
