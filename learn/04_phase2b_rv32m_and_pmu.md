# 04. Phase 2b：RV32M 硬件乘除法单元与 Zicsr 硬件 PMU

- **对应 Commit**：`f8aaae2`（`phase2b: add RV32M multi-cycle MulDivUnit, Zicsr PMU & benchmark suite`）
- **核心文件**：`MulDivUnit.scala`、`CsrFile.scala`、`sw/tests/rv32m/test_muldiv.S`、`sw/apps/bench/main.c`

---

## 一、核心原理知识

### 1. 硬件乘法：如何用一个 33×33 乘法器统一 RV32M 全部 4 条乘法？
RV32M 有 4 条乘法指令，它们的符号组合各不相同：
- `MUL`：低 32 位（有/无符号结果相同）
- `MULH`：有符号 × 有符号，取高 32 位
- `MULHSU`：有符号 × 无符号，取高 32 位
- `MULHU`：无符号 × 无符号，取高 32 位

**硬件巧思**：把两个 32 位操作数各自扩展 1 位变成 **33 位有符号数**！
- 若某操作数按有符号处理，第 32 位填它的符号位 `x(31)`；
- 若按无符号处理，第 32 位填 `0`。
这样只需要**唯一一个 `33.S × 33.S -> 66.S` 乘法器**（FPGA 上直接映射到 DSP48 硬核），就能统一覆盖全部 4 条乘法指令！

### 2. 硬件除法：32 周期迭代恢复余数法（Restoring Division）与 RISC-V 边角规范
直接写组合逻辑 32 位 `/` 会综合出几十级门延迟，彻底拖垮主频。标准硬件做法是**逐位迭代除法**（每拍移入被除数的 1 位，与除数做一次减法比较，32 拍出商和余数，仅占用约 1,500 个逻辑单元）：
- 先对有符号 `DIV/REM` 取绝对值转成无符号计算，最后按符号规则还原商（`aNeg ^ bNeg`）和余数（与被除数同号 `aNeg`）。
- **必须严守的 RISC-V 规范边角（不触发异常，1 周期快路径返回固定值）**：
  - **除以 0**：`DIV/DIVU` 返回 `0xFFFF_FFFF`（`-1`），`REM/REMU` 返回被除数 `a`。
  - **有符号溢出 `INT_MIN / -1`（`0x8000_0000 / 0xFFFF_FFFF`）**：`DIV` 返回 `0x8000_0000`，`REM` 返回 `0`。

### 3. Zicsr 指令与硬件性能监控单元（PMU）
如果想做科学的微架构调优，绝不能靠拍脑袋，必须有**精确的周期账单**！
- **Zicsr 指令**（`CSRRW/CSRRS/CSRRC` 及立即数变体）：原子地读取旧 CSR 值写入 `rd`，并把新值写回 CSR。特别规则：当 `CSRRS/CSRRC` 的 `rs1 == x0`（如伪指令 `csrr rd, mcycle`）时，**只读不写**。
- **硬件 PMU 计数器**：利用 RISC-V 标准的 `mcycle` (`0xB00`)、`minstret` (`0xB02`) 及自定义事件计数器 `mhpmcounter3..9` (`0xB03..0xB09`)，在硬件里实时累加：
  - 总分支数、误预测数、Load-Use 停顿拍数、MDU 停顿拍数、访存停顿拍数、I$/D$ Miss 次数！
  - 程序自己用 `csrr` 读出来就能打印出一张精确的 **CPI 拆解账单**。

---

## 二、MyRV-Gemini 项目实现详解

1. **`MulDivUnit.scala`（Phase 2b 初始版）**：
   - 使用 `sIdle / sMulExec / sDivRun / sDone` 状态机，乘法 2 周期（把输入锁存到寄存器便于 FPGA DSP48 推断）、除法 32 周期。
   - 在 EX 级拉高 `exStall` 冻结前端（PC / IF/ID / ID/EX）并向 EX/MEM 插入气泡，直到 `respValid` 返回。
2. **`CsrFile.scala`**：
   - 实现了 `mcycle/mcycleh`、`minstret/minstreth`、`mscratch` 以及 7 个 `mhpmcounter3..9`，全程纯可综合寄存器，**连上 FPGA 也能实时跑分**！
3. **综合微架构基准测试 `sw/apps/bench/main.c`**：
   - 包含 3 个典型真实负载：**8×8 矩阵乘法**（考验乘法器吞吐）、**快速排序**（考验分支预测与递归调用栈）、**CRC32 校验**（考验分支与位运算）。
   - 跑完自动通过 `csrr` 读出 PMU 并打印完整周期账单！
   - **实测暴露的瓶颈**：在 Phase 2b 下 `apps/bench` 耗时 `38,732` 拍（IPC `0.698`），PMU 一眼揪出两大元凶：**分支误预测 3,180 次（准确率仅 24.3%）** 和 **MDU 停顿 5,100 拍**！这就精准指明了 Phase 3a 与 Phase 4 的优化目标。

---

## 三、动手实验与观察

```bash
git diff 68b71dd..f8aaae2 --stat

# 切到 Phase 2b 跑 RV32M 边角测试 + 综合基准 PMU 账单
git checkout f8aaae2
make test
git checkout main
```

- **GTKWave 观察重点**：在 `test_muldiv.fst` 里查看 `divUnit`（或 `mdu`）的 `state`、`divCnt`、`divRem`、`divQuot` 以及 `exStall`，观察一条 `DIV` 停住流水线 32 拍、以及 `div by 0` 1 拍直接走快路径的波形对比。
- **思考题**：在 `apps/bench` 的 8×8 矩阵乘法里，为什么仅仅 2 周期的乘法居然造成了超过 3,600 拍的 `MDU Stalls`？如果把乘法器改成流水化的会怎样？（第 07 章见分晓！）

---

下一章：[05_phase3a_branch_prediction.md](05_phase3a_branch_prediction.md) — 消灭控制冒险：动态分支预测器！
