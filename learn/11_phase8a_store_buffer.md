# 11. Phase 8a：4 项 Store Buffer 与按字节精确转发

- **对应 Commit**：`cd8fed2`（`phase8a: add 4-entry Store Buffer with byte-accurate Store-to-Load Forwarding`）
- **核心文件**：`myrv/src/myrv/cache/StoreBuffer.scala`、`myrv/src/myrv/soc/MyRvSocTop.scala`、`scripts/exp_sb.py`

---

## 一、核心原理知识

### 1. 为什么要给 CPU 加一个 Store Buffer（写缓冲）？
在顺序流水线或乱序提交中，**Store（写内存）不像 Load（读内存）——后面紧跟着的指令通常不需要等 Store 真正落进慢速 D-Cache 才能继续跑！**
没有 Store Buffer 时，只要一次 Store 发生 D-Cache Miss（或者 D-Cache 正忙于写回脏行），整条流水线必须傻等 15~50 拍。

**Store Buffer（写缓冲）** 是放在 Core 与 D-Cache 之间的一个小 FIFO 队列（本项目 4 项）：
1. **0 周期写吸收**：只要队列未满，可缓存 Store（`addr >= 0x8000_0000`）当拍入队即刻向 CPU 回复 `respValid = 1`，CPU **0 停顿**继续执行后续指令，Store Buffer 在后台异步慢慢把写操作刷进 `DCache`！
2. **写后读一致性（Store-to-Load Forwarding）**：
   既然刚写的 Store 还“飘”在 Store Buffer 里没进 `DCache`，如果紧接着来了一条 **Load 读取同一个地址**，直接去读 `DCache` 就会读到**过时的旧数据**！
   因此每当 Load 到来时，必须**从旧到新扫描 Store Buffer 中所有匹配该字的条目**，按字节合并出最新的字节掩码 `fwdMask[3:0]` 和最新字节数据 `fwdData[31:0]`：
   - **完全覆盖命中（`fwdMask == 4'b1111`）**：根本不用碰 `DCache`，当拍 **0 周期直接把合并结果转发给 CPU**！
   - **完全无冲突（`fwdMask == 4'b0000`）**：Load 可以安全**绕过（Bypass）**队列里的旧 Store，直接发往 `DCache`！
   - **部分字节重叠（如队列里有 `SB` 写了字节 0，Load 却是 `LW` 读全字）**：最干净稳妥的策略是先暂停该 Load，等队列里的旧 Store 刷进 `DCache` 后再读 `DCache` 拿到完整拼好的字！
3. **严格保序（MMIO 与 `FENCE`）**：
   - 凡是访问非缓存 MMIO（UART / CLINT，`< 0x8000_0000`）或遇到 `FENCE` 指令，必须先**排空整个 Store Buffer** 后再放行，保证外设寄存器和 `tohost` 的强顺序语义！

---

## 二、MyRV-Gemini 项目实现详解

1. **`StoreBuffer.scala` 核心结构**：
   - 4 项环形队列 `entries(0..3)`，每项存 `(valid, addr, wdata, wmask)`。
   - **旧到新扫描（Age-Ordered Byte Merge）**：循环 `k = 0..3`，访问 `idx = head + k`，如果地址匹配，用年轻条目的有效字节覆盖旧条目的对应字节——天然保证同一地址连续写两次时，Load 永远读到**最新**那次写入！
   - **后台排空仲裁（Drain vs Load Bypass）**：当 D-Cache 空闲时，优先服务非冲突 Load（降低 Load 关键路径延迟），无 Load 时自动将队头 `entries(head)` 刷往 `DCache`；遇到部分重叠 Load、队列满或 `FENCE`/MMIO 时强制优先排空。
2. **极小面积开销**：Yosys 综合仅 **`3,064` 个逻辑单元**（整芯仅增 +3.7%）。
3. **实测收益（2-Wide + 1KB 2-Way Cache @ `mem_latency = 10`）**：
   - **官方 CoreMark**：`1.481` → **`1.520 CoreMark/MHz`**（减少 `17,240` 拍访存停顿！）。
   - **综合基准 `apps/bench`**：`64,142` → **`61,619` 拍**（IPC `0.422 → 0.439`，`+4.1%`）。

---

## 三、动手实验与观察

```bash
git diff 2cefbf7..cd8fed2 -- myrv/src/myrv/cache/

# 一键对比 --sb off 与 --sb on（10 周期主存 + 完整 Spike DiffTest）
make exp-sb
```

- **GTKWave 观察重点**：拉出 `storeBuf.count`、`storeBuf.head`、`storeBuf.tail`、`storeBuf.fullFwd`、`storeBuf.canBypass` 与 `storeBuf.drainReq`，观察连续 `SW` 指令如何以每拍 1 条的速度瞬间灌入 Store Buffer 而流水线毫不卡顿，以及紧随其后的 `LW` 命中 `fullFwd = 1` 直接拿走数据！
- **思考题**：如果程序先执行 `SB` 写地址 `0x8000_1000`（字节 0），紧接着执行 `LB` 读同一个地址 `0x8000_1000`（只读字节 0），目前我们的 `StoreBuffer` 因为 `fwdMask == 4'b0001 != 4'b1111` 会先排空再读——如果你给 `DMemBus` 加上读取宽度信息，能否把“单字节命中单字节”也做成 0 周期转发？

---

下一章：[12_phase8b_out_of_order_core.md](12_phase8b_out_of_order_core.md) — 本项目皇冠上的明珠：2-Wide 乱序执行核心（Tomasulo + RAT + 16-ROB + OoO LSQ）！
