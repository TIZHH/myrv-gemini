# 06. Phase 3b：FPGA 友好型 `SyncReadMem` I-Cache 与写回 D-Cache

- **对应 Commit**：`660b7c9`（`phase3b: add SyncReadMem I-Cache & Write-Back D-Cache with associativity experiments`）
- **核心文件**：`myrv/src/myrv/cache/ICache.scala`、`myrv/src/myrv/cache/DCache.scala`、`sw/apps/cache_bench/main.c`、`scripts/exp_cache.py`

---

## 一、核心原理知识

### 1. “内存墙”与局部性原理
现实中主存（DRAM / 慢速 SRAM）延迟往往是 10 ~ 100+ 个时钟周期。如果没有 Cache，哪怕 CPU 核心再快，每取一条指令、读一个数都要等 10 拍，IPC 会直接暴跌到 **0.08**！
Cache 利用程序的两大局部性把绝大多数访问拦在片上高速 SRAM 里：
- **时间局部性**：刚访问过的指令/变量很快会再次访问（循环体、栈顶局部变量）。
- **空间局部性**：访问地址 `X` 时，紧邻的 `X+4, X+8, X+12` 很快也会被访问 → 因此 Cache 按 **缓存行（Cache Line，本项目 16 字节 = 4 条指令）** 为单位整行填充。

### 2. 地址切分与组相联（Direct-Mapped vs 2-Way Set-Associative LRU）
一个 32 位地址被切成三段：`[ Tag | Set Index | Line Offset ]`。
- **直接映射（1-Way Direct-Mapped）**：每个 Set 只有 1 个坑位。如果程序交替访问两个刚好映射到同一个 Set 的地址（例如地址相差 1 KB），就会发生灾难性的**冲突颠簸（Conflict Thrashing）**，每次都 Miss！
- **2 路组相联（2-Way LRU）**：每个 Set 有 2 个坑位，并行比较两路 Tag；满时替换**最近最少使用（LRU）**的那一路——只需每 Set 1-bit `lruReg`，就能彻底消灭双地址冲突颠簸！

### 3. 写策略：Write-Through vs Write-Back + Write-Allocate
- **Write-Back（写回）**：Store 命中时只改 Cache 并置位 **`dirty`（脏位）**，不立刻写慢主存！只有当脏行被替换（Eviction）或软件执行 `FENCE` 时，才把脏行整行写回主存，极大节省内存带宽。
- **MMIO 非缓存旁路（Uncached Bypass）**：串口 UART（`0x1000_0000`）和定时器 CLINT（`0x0200_0000`）是硬件外设寄存器，**绝不能缓存**！凡是地址 `< 0x8000_0000`（即 `!addr(31)`）必须绕过 D-Cache 直通底层总线。

### 4. 为什么必须用 `SyncReadMem`？（FPGA BRAM 推断铁律）
如果用 `Reg(Vec(64, UInt(128.W)))` 写 1 KB 缓存，FPGA 会把它综合成上万个昂贵的触发器（FF）和巨大多路选择器！
改用 Chisel 的 **`SyncReadMem`**（读操作需要 1 拍时钟沿出数据），Yosys 和 Vivado 就能直接映射到片上 **Block RAM (BRAM)** 硬核。
- **如何做到 1 拍延迟的 SRAM 仍能每拍吐 1 条指令（流式 0 停顿）？**
  在 `ICache` 处于 `sLookup` 且命中时，**同一拍**把 `cpu.reqReady` 拉高，立刻把下一条 `PC+4` 的地址送进 `SyncReadMem` 读口——这样拍拍背靠背流水命中，稳态吞吐依然 **1 指令/拍**！

---

## 二、MyRV-Gemini 项目实现详解

1. **`ICache.scala`**：
   - 状态机：`sIdle` → `sLookup`（命中则单拍流式响应并接收下一请求）→ `sRefill`（Miss 时逐字回填 4 个 32 位字组成 128-bit 行写入 `SyncReadMem`）。
   - `validRegs` 和 `lruRegs` 很小，用普通寄存器实现以支持 1 周期复位清零。
2. **`DCache.scala`**：
   - 状态机：`sIdle` → `sLookup` → (`sWriteBack` 脏行写回) → `sRefill` → 写回/响应；另外包含 `sUncached`（MMIO 直通）与 `sFlushScan / sFlushRead`（收到 `FENCE` 指令时扫描所有 Set/Way，把全部脏行刷回主存，保证 `tohost` 与 DMA 数据一致！）。
3. **经典硬件 Bug 复盘（Phase 3b 真实踩坑！）**：
   - **Bug 1（停顿期 WB 前递丢失）**：在 `MyRvCore.scala` 里，当 MEM 级因 D-Cache Miss 拉高 `memStall` 停顿 15 拍时，第 1 拍 `memWb.valid` 被清空为气泡，但 `idEx` 仍被冻结等待——如果 `idEx` 原本在第 1 拍正靠 `MEM/WB → EX` 旁路拿操作数，第 2 拍 `memWb` 消失后它就拿错旧值了！
     - **修复**：在 `when(memStall || exStall)` 期间，把当前已经前递好的 `fwdRs1`/`fwdRs2` 直接锁存进 `idEx.rs1Data`/`idEx.rs2Data`！
   - **Bug 2（`firtool` 动态二维数组索引报错）**：`validRegs(flushWay)(flushSet)` 在 `disallowPackedArrays` 下会触发报错 → 改用显式 `Mux(flushWay === 0.U, validRegs(0)(flushSet), validRegs(1)(flushSet))` 完美解决。
4. **实测震撼对比（`mem_latency = 10`）**：
   - 综合基准 `apps/bench`：无缓存 `300,974` 拍（IPC `0.089`）→ 1KB 2-Way LRU **`66,584` 拍（IPC `0.406`，提速 4.52×！）**。
   - 1 KB 冲突微基准 `apps/cache_bench`（交替访问相距 1 KB 的两个数组）：Direct-Mapped 疯狂颠簸 **2,048 次 D$ Miss（IPC `0.035`，比无缓存还慢！）** → 2-Way LRU 降至 **0 Miss（IPC `0.608`，暴涨 17.4×！）**。

---

## 三、动手实验与观察

```bash
git diff fd82c28..660b7c9 -- myrv/src/myrv/cache/

# 切到 Phase 3b 一键复现 No-Cache vs DM vs 2-Way LRU 实验！
git checkout 660b7c9
make exp-cache
git checkout main
```

- **GTKWave 观察重点**：导出 `apps/cache_bench` 在 `--cache dm` 与 `--cache 2way` 下的波形，观察 `dcache.state`、`dcache.io_missPulse`、`dcache.victimWayReg`，亲眼见证 Direct-Mapped 每拍都在 `sWriteBack -> sRefill` 颠簸，而 2-Way 一路 `sLookup` 命中！
- **思考题**：为什么我们的 `crt0.S` 在 `sw a0, 0(tohost)` 之后必须跟一条 `fence` 指令？如果删掉那条 `fence`，在写回式 D-Cache 下仿真会发生什么？

---

下一章：[07_phase4_tournament_bpu_and_mulpipe.md](07_phase4_tournament_bpu_and_mulpipe.md) — 用 PMU 数据驱动精准调优：Tournament 分支预测与流水化乘法器！
