# 12. Phase 8b：2-Wide 乱序执行核心（Tomasulo + RAT + 16-ROB + OoO LSQ）

- **对应 Commit**：`0d5b9b0`（`phase8b: 2-wide Out-of-Order core (Tomasulo RS + RAT + 16-ROB + OoO LSQ + Dual-Slot BPU)`）
- **核心文件**：`myrv/src/myrv/core/OooCore.scala`、`myrv/src/myrv/core/Bpu.scala`（Dual-Slot）、`myrv/src/myrv/core/MulDivUnit.scala`（`flush`）

---

## 一、核心原理知识

### 1. 顺序超标量的天花板与“乱序执行”的本质
在顺序超标量里，哪怕第 1 条 `LW` 发生了 Cache Miss（或第 1 条 `DIV` 要算 32 拍），后面第 2、3、4 条**完全无关的指令**也被死死堵在发射口动弹不得！
**乱序执行（Out-of-Order Execution）** 的核心哲学只有一句话：
> **顺序取指与派发（In-Order Dispatch）→ 乱序数据流执行（Out-of-Order Execution）→ 顺序提交（In-Order Commit）！**

只要后面的指令源操作数已经就绪，不管前面有几条慢指令在等内存或等除法，都可以**插队先算**；最后再按原本程序顺序写回架构寄存器与内存，对外呈现出与顺序执行 100% 一致的精确语义！

### 2. 现代乱序核的六大核心部件（Data-in-ROB Tomasulo 架构）

```
  [2-Wide Fetch + Dual-Slot BPU]
                │
                ▼
       [8-Entry IFQ 取指队列]
                │  2-Wide Decode + Rename (查 32-Entry RAT + 组内 RAW 旁路)
                ▼
   ┌────────────┼────────────────┬────────────────┐
   ▼            ▼                ▼                ▼
[AluRS (6)]  [MduRS (2)]    [LSQ (4)]       [ROB (16 项环形队列)]
   │   │        │                │             ▲  ▲  ▲  (按程序顺序分配)
 [Alu0][Alu1] [Mul/Div]    [Load/Fwd/DMem]     │  │  │
   │   │        │                │             │  │  │
  CDB0 CDB1    └────────┬───────┘             │  │  │
   └──────────────► CDB2 (3 端口广播唤醒！) ───┴──┴──┘
                                                  │
                                       [2-Wide ROB 队头顺序提交]
                                        ├─► 写回 DualRegFile (架构状态)
                                        ├─► 队头 Store 提交至 StoreBuffer/DCache
                                        └─► 分支误预测/异常/中断 → 1 周期精确回滚！
```

1. **寄存器重命名（RAT — Register Alias Table）**：
   消除 **WAR（写后读）** 与 **WAW（写后写）** 伪依赖！每个逻辑寄存器 `x1..x31` 在 RAT 里存 `(renamed, robTag)`：
   - 派发时读源寄存器 `rs`：若 `RAT[rs]` 未被重命名，直接从架构寄存器堆 `ArchRegFile` 拿值；若已被重命名，则看 `ROB[tag]` 是否已算完（或正巧在 CDB 上广播），否则记录 `tag` 进入保留站等广播！
   - 派发时为目标寄存器 `rd` 分配新 ROB 号 `dispTag`，更新 `RAT[rd] = (true, dispTag)`——从此以后同名的不同指令各自拥有独立的 `robTag`，互不干扰！
2. **保留站（RS — Reservation Station）与 CDB 广播唤醒**：
   指令进入 RS 后，把操作数存成 `(ready, tag, val)`。每当执行单元算完结果，通过 **CDB（Common Data Bus）** 向全芯片广播 `(cdbValid, cdbTag, cdbVal)`——所有正在等 `tag == cdbTag` 的 RS、LSQ 条目**同时捕获数据并置 `ready = true`**，下一拍立刻具备乱序发射资格！
3. **重排序缓冲（ROB — Reorder Buffer）**：
   按程序顺序从 `robTail` 入队、严格从 `robHead` 顺序提交：
   - 正常完成时，把 `ROB[head].value` 写入 `ArchRegFile`，并且**只有当 `RAT[rd]` 仍然指向 `robHead` 时才清除 `RAT[rd].valid`**（如果后面已有更年轻指令重命名了 `rd`，绝不能误清！）。
   - 一旦队头是**误预测分支、异常、中断或 `MRET`**，瞬间清空 IFQ / ROB / RS / LSQ / RAT，把 `PC` 拉回正确地址，**1 周期实现 100% 精确回滚**（所有错误路径的投机计算留在 ROB 里从未污染架构状态！）。
4. **乱序访存队列（LSQ — Load/Store Queue）**：
   - **Store 绝不能投机写内存**！Store 在 LSQ 中算完地址和数据后只标记 `ROB[tag].done = true`，等它真正爬到 **ROB 队头** 时才真正提交到 `StoreBuffer`/`DCache`！
   - **Load 可以乱序插队**！只要 LSQ 中所有比它更老的 Store 地址/数据都已就绪：若与旧 Store 全字匹配则直接 **Store-to-Load Forwarding** 零周期出结果；若与所有旧 Store 地址无冲突则立刻绕过旧 Store 发往 `DMem`！
5. **Dual-Slot 2-Wide 分支预测（`Bpu(cfg, dualQuery = true)`）**：
   乱序核前端 2-Wide 取指时，每拍同时取 `pc`（偶地址）和 `pc+4`（奇地址）。如果只查 Slot 0，所有位于奇地址的跳转都会 100% 误预测！给 BPU 增加第 2 路组合查询口同时预测 `pc` 与 `pc+4`，立刻把 CoreMark 分支准确率从 **75.9% 拉升至 93.5%**！

---

## 二、MyRV-Gemini 项目实现详解与真实 Bug 复盘

### 1. `OooCore.scala` 资源配比（FPGA 甜点规模）
- `IFQ = 8`、`ROB = 16`、`RAT = 32`、`AluRS = 6`（双发射 `Alu0+Branch` on `CDB0`、`Alu1` on `CDB1`）、`MduRS = 2`（2 周期 MUL + 带 1 周期 `flush` 的 32 周期 `DivUnit`）、`LSQ = 4`（LSU Load 与 MDU 共享 `CDB2`）。
- 支持每周期双派发（含组内 `d0 -> d1` RAW 旁路）与每周期双提交（`ALU+ALU`、`ALU+LOAD`、`LOAD+ALU`、`BR(正确)+ALU`）。
- Yosys 综合：`OooCore` 本地 74,455 单元，全芯片（含 1KB 2-Way Cache + SB）161,839 单元，100% 可综合。

### 2. 教科书级真实 Bug 复盘（Phase 8b 调试实录！）
在第一次跑 `OooCore` 时，7/11 测试直接通过，唯独 `priv/test_traps` 和 `rv32m/test_muldiv` 诡异失败！拉出 25 拍波形后我们抓到了一个**堪称计算机体系结构教科书封面的绝妙 Bug**：
- **现象**：`csrr s0, mstatus` 在 ROB 队头提交（`commit0Csr = 1`，写 `x8 = 0`），同一拍紧跟其后的 `beq s0, t4` 派发进入 `AluRS`；结果 12 拍后 `beq` 居然用 `s1Val = 0x80000044` 算错分支！
- **根因**：CSR 指令是在 ROB 队头直接读 `CsrFile` 提交的，**没有经过 CDB0/1/2 广播**！导致消费者 `beq` 以 `s1Ready = false, s1Tag = 3` 卡死在 `AluRS`；更绝的是，前端继续投机取指把 16 项 ROB **整整绕了一圈**，一条错误路径上的 `auipc` 分到了同一个 `robTag = 3` 并在 `CDB0` 广播了 `0x80000044`——**把卡死的 `beq` 假唤醒了！**
- **修复**：在 `resolveOp` 和 `snoopCdb` 里增加 1 行串行提交唤醒项 `hitCsr = commit0Csr && (robHead === tag)`，并将 `DivUnit` 加上 `io.flush := robFlush`（1 周期中止错误路径除法），修完瞬间 11/11 + CoreMark 一次全过！

### 3. 实测性能飞跃（理想内存 `mem_latency = 0`）
| 架构 | 官方 CoreMark/MHz | CoreMark IPC | BPU 准确率 | `apps/bench` IPC | `apps/ilp_bench` IPC |
| :--- | ---: | ---: | ---: | ---: | ---: |
| 1-Wide 标量 | 3.255 | 0.901 | 93.5% | 0.850 | 0.999 |
| 2-Wide 顺序超标量 | 3.573 | 0.989 | 76.0% | 0.961 | 1.625 |
| **2-Wide 乱序执行 (`--ooo`)** | **4.463 (+37.1%)** | **1.236** | **93.5%** | **1.232** | **1.995 (99.75% 理论极限!)** |

即使在 10 周期慢主存 + 1KB 2-Way Cache 下，乱序核心也把 CoreMark 从 `1.520` 推高至 **`1.968 CoreMark/MHz`（+29.5%）**！

---

## 三、动手实验与观察

```bash
git diff cd8fed2..0d5b9b0 --stat

# 体验乱序核心在 CoreMark 与高 ILP 测试上的惊人表现
make coremark CHISEL_ARGS="--ooo --bp tournament --cache none --sb off" MEM_LATENCY=0
python3 scripts/run_tests.py --suite pipeline --march rv32im_zicsr --trace
gtkwave sw/build/pipeline/test_hazards/test_hazards.fst
```

- **GTKWave 观察重点**：在 `MyRvSocTop.core` 中同时打开 `robHead`、`robTail`、`robCount`、`d0Valid`/`d1Valid`、`cdb0Valid`/`cdb0Tag`、`cdb1Valid`/`cdb1Tag`、`commit0Retire`/`commit1Retire`、`robFlush`，亲眼观察指令**按顺序进 `robTail`、乱序在 `CDB0/1/2` 亮起完成、再按顺序从 `robHead` 退休**的全过程！
- **思考题**：为什么我们在 `OooCore` 里选择“ROB 队头发现分支误预测再回滚”，而不是“在 EX（`CDB0`）算完分支的当拍就立刻局部回滚”？如果改成 EX 早期恢复，需要额外保存什么硬件状态？（提示：多份 RAT 快照 Checkpoint！）

---

下一章：[13_phase9_prefetcher_and_4k_cache.md](13_phase9_prefetcher_and_4k_cache.md) — 释放缓存潜力：Next-Line 流预取器、4KB 缓存与路线 A 终极对比！
