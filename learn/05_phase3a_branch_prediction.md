# 05. Phase 3a：动态分支预测器（BTB / 2-bit BHT / GShare / RAS）

- **对应 Commit**：`fd82c28`（`phase3a: add frontend branch prediction unit (BTB, 2-bit BHT, GShare & RAS)`）
- **核心文件**：`myrv/src/myrv/core/Bpu.scala`、`myrv/src/myrv/core/MyRvCore.scala`、`scripts/exp_bp.py`

---

## 一、核心原理知识

### 1. 为什么在 IF 阶段还没译码，就能预测跳转？
在五级流水线里，如果等到 EX 阶段才算出“分支要不要跳、跳去哪”，每次 Taken 分支都要白白冲刷 2 拍（流水线越深、乱序窗口越大，惩罚越惨重，现代 CPU 可达 15~20 拍！）。
想实现 **0 周期分支惩罚**，就必须在 **IF 阶段只凭当前 `PC`** 同时猜对两件事：
1. **跳去哪里？（Target）** → 由 **BTB（Branch Target Buffer）** 记住。
2. **跳还是不跳？（Direction）** → 由 **PHT（Pattern History Table）** 预测。

### 2. 四大经典前端预测组件

#### (1) BTB（分支目标缓冲）
本质是一张按 `PC` 索引的小缓存，每条表项存 `(valid, tag, target, isUncond, isCall, isRet)`。
- 在 IF 级拿当前 `PC` 查 BTB：若命中，立刻知道“这个地址是一条跳转指令，上次跳去了 `target`”。
- 对于无条件跳转 `JAL`/`JALR`，BTB 命中即可直接预测跳转！

#### (2) 2-bit 饱和计数器 BHT / PHT
为什么不用 1-bit 历史？因为一个循环在退出时那 1 次 Not-Taken，会让 1-bit 预测器**连错两次**（退出错 1 次，下次再进循环又错 1 次）！
使用 2-bit 饱和计数器（`00` 强不跳 / `01` 弱不跳 / `10` 弱跳 / `11` 强跳，最高位 `cnt[1]` 即预测方向），偶尔 1 次反常不会翻转预测方向，大幅提升循环预测准确率。

#### (3) GShare（全局分支历史异或预测）
很多条件分支的结果并不只取决于它自己，而是和**前面刚执行的几条分支结果高度相关**（例如 `if (a == 0) ...; if (a != 0) ...`）。
GShare 维护一个 **全局历史移位寄存器 GHR（Global History Register）**，每次条件分支后把 1-bit 结果移入 GHR，并用 **`PC ^ GHR`** 作为下标去查 PHT——这样同一条分支在不同的上游路径下，会映射到 PHT 的不同计数器！

#### (4) RAS（Return Address Stack，返回地址栈）
普通函数返回指令 `ret`（`jalr x0, 0(ra)`）在 RISC-V 里虽然是同一条 PC，但**每次被不同调用者调用时，返回目标地址全都不一样**！BTB 只能记住上一次返回的目标，一定会疯狂预测失败。
RAS 是一个硬件环形小栈（如 8 项）：
- 遇到函数调用（`JAL/JALR` 且 `rd ∈ {x1/ra, x5/t0}`）：把 `PC + 4` 压栈；
- 遇到函数返回（`JALR` 且 `rd ∉ {x1, x5}, rs1 ∈ {x1, x5}`）：弹出栈顶作为预测目标！
- 递归函数（如快排 `qsort`、斐波那契）的 `ret` 预测准确率瞬间逼近 100%！

---

## 二、MyRV-Gemini 项目实现详解

1. **参数化多模式设计（`CoreConfig.bpMode`）**：
   通过 `--bp none|bht2|gshare` 在同一份 [Bpu.scala](file:///home/zhao/Workspace/myrv-gemini/myrv/src/myrv/core/Bpu.scala) 里对比不同预测器，彻底做到“控制变量做实验”。
2. **元数据随指令流过流水线**：
   IF 级查询 BPU 得到的 `predTaken`、`predTarget`、`predPhtIdx`、`predRasSp` 打包进 `IfIdReg` → `IdExReg`。
3. **EX 级精确校验与零惩罚判定**：
   - 仅当 **(方向猜错)** 或 **(猜跳但目标地址猜错)** 或 **(非分支指令因 BTB 别名被误猜跳)** 时才触发 `exMispredict` 并冲刷 `IF/ID`、`ID/EX`！
   - 只要预测正确，`exMispredict == false`，**0 气泡无缝继续执行**！
4. **RAS 推测恢复**：
   因为 RAS 在 IF 阶段就推测性地 push/pop 了，万一前一条指令预测失败，在 EX 级必须用随指令携带的检查点 `predRasSp` 把栈指针 `rasSp` 精确回滚，防止栈指针漂移！

---

## 三、动手实验与观察

```bash
git diff f8aaae2..fd82c28 -- myrv/src/myrv/core/

# 切到 Phase 3a 一键跑分支预测对比脚本（AlwaysNotTaken vs Bht2Bit vs GShareRas）
git checkout fd82c28
make exp-bp
git checkout main
```

- **GTKWave 观察重点**：拉出 `pc`、`bpu.io_predTaken`、`bpu.io_predTarget`、`exIsBranch`、`exMispredict` 和 `bpu.rasSp`，找一段 `qsort` 或 `fib` 递归，亲眼看 `JAL` 压栈、`JALR(ret)` 弹栈命中且 `exMispredict` 全程为 0！
- **思考题**：为什么 Phase 3a 里 `GShare` 在 `apps/bench` 上有时反而略逊于简单的 `2-bit BHT`？（提示：想想 GHR 如果在 EX 级才更新，IF 级连续遇到两条分支时读到的是不是旧 GHR？以及不同分支异或到同一项 PHT 的“别名冲突 Aliasing”——这就是第 07 章 Phase 4 要解决的问题！）

---

下一章：[06_phase3b_icache_and_dcache.md](06_phase3b_icache_and_dcache.md) — 攻克内存墙：FPGA 友好的 BRAM I-Cache 与写回 D-Cache！
