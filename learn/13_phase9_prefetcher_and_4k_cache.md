# 13. Phase 9：Next-Line 硬件流预取器、4 KB 缓存与路线 A 终极对比

- **对应 Commit**：`4084169`（`phase9: I-Cache Next-Line Stream Prefetcher, 4KB 2-way cache & Track A sweep`）
- **核心文件**：`myrv/src/myrv/cache/ICache.scala`、`myrv/src/myrv/EmitVerilog.scala`、`scripts/exp_ooo.py`

---

## 一、核心原理知识

### 1. 硬件预取器（Hardware Prefetcher / Jouppi Stream Buffer）
程序执行指令具有极强的**顺序空间局部性**：如果 CPU 刚刚 Miss 了缓存行 `L`，大概率几拍后就会继续顺序取到缓存行 `L + 1`！
**Next-Line Stream Buffer（下一行流预取缓冲）** 的核心思想：
- 在 `ICache` 旁放一个轻量的 **1 行预取缓冲（`pfBuf`，仅 128 bit + 28 bit 标签）**。
- 每当一次 I-Cache Miss 回填完行 `L` 时，趁着 CPU 正在从 `SyncReadMem` 里执行行 `L` 的 4 条指令，预取器立刻在**后台偷偷发起对 `L + 1` 的主存读取**！
- 下一次 CPU 顺序跨行到 `L + 1` 并发生 I-Cache Miss 时，出现 3 种情况：
  1. **Stream Buffer 命中（`pfValid && pfLineAddr == L+1`）**：已经预取完了！1 拍直接把 `pfBuf` 写入 `ICache` 返回给 CPU（**0 慢主存停顿！**），并立刻继续后台预取 `L + 2`！
  2. **在途预取合并（In-Flight Merge）**：预取器已经取到一半（例如第 2 个字）！不用作废重来，无缝把 `pfBuf`、`pfCnt` 移交给 `sRefill` 状态机接着取剩下 2 个字！
  3. **无关 Miss（分支跳去远处 `T`）**：取消旧预取；若旧预取正好有 1 个字在主存总线上在途，先进入 `sDrainPf` 等那 1 个响应安全丢弃，再开始回填 `T`（严守总线协议不串包！）。

### 2. 带宽 vs 预取及时性（Timeliness）定量定律
这是一个在论文和工业设计里极其经典的现象：
- 预取有没有用，取决于 **“CPU 吃完行 `L` 的时间”** 能否覆盖 **“从主存搬来行 `L+1` 的时间”**！
- 在我们的 2-Wide 取指核上，行 `L` 有 4 条指令，CPU 最快只需 **2 拍** 就能吃完；而 32-bit 窄总线在 10 周期延迟下搬完 4 个字需要 **`4 × 11 = 44` 拍**！所以当 1 KB I-Cache 频繁容量缺失时，预取只能帮每条顺序流省下最前面那几拍（触发在途合并）。
- **真正治本的办法**：匹配工作集容量！CoreMark 的热循环代码约 3~4 KB，把缓存从 1 KB 扩到 **4 KB 2-Way（128 sets × 2 ways × 16 B，仍为 FPGA BRAM 友好尺寸）**，容量缺失瞬间雪崩式下降！

---

## 二、MyRV-Gemini 项目实现详解

1. **`ICache.scala` 升级**：
   - 通过 `CacheConfig.enablePrefetch`（`--prefetch on|off`）参数化控制；关闭时不产生任何预取寄存器。
   - **关键互斥规则**：后台预取只允许在 `pfCanRun = pfActive && (state == sIdle || (state == sLookup && lookupHit))` 时驱动底层 `io.mem`，绝对不与 Miss 处理逻辑抢总线，彻底避免状态冲突！
2. **`EmitVerilog.scala` 新增 `--cache 4k`**：
   - `CacheConfig(enabled = true, sets = 128, ways = 2, lineBytes = 16)`，4 KB I$ + 4 KB D$。
   - Yosys 综合检查：旗舰配置 `--ooo --bp tournament --cache 4k --sb on --prefetch on` 总计 `177,119` 单元，全部 SRAM 干净推断。
3. **路线 A 完整演进实测数据（`make exp-ooo`，10 周期慢主存）**：

| 演进配置（均含 Tournament BPU + MulPipe） | CoreMark/MHz | 加速比 | CM Cycles | CM IPC | I$ Miss | D$ Miss | `apps/bench` IPC |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 2-Wide 顺序 + 1KB 2-Way (SB OFF) | 1.481 | 1.00× | 675,128 | 0.410 | 5,135 | 723 | 0.422 |
| + **Store Buffer** (`--sb on`) | 1.520 | 1.03× | 657,888 | 0.420 | 5,135 | 723 | 0.439 |
| + **2-Wide 乱序核心** (`--ooo`) | 1.968 | 1.33× | 507,994 | 0.545 | 5,364 | 742 | 0.588 |
| + **Next-Line 预取** (`--prefetch on`) | 1.980 | 1.34× | 505,016 | 0.548 | 5,309 | 744 | 0.592 |
| + **4KB 2-Way 缓存** (`--cache 4k`) | **3.133** | **2.12×** | **319,114** | **0.867** | **1,642 (-69%)** | **62 (-92%)** | **0.928 (2.20×)** |

---

## 三、动手实验与观察

```bash
git diff 0d5b9b0..4084169 -- myrv/src/myrv/cache/ICache.scala

# 一键复现路线 A 全部 8 组配置对比（理想内存 3 组 + 10 周期主存 5 组）
make exp-ooo
```

- **GTKWave 观察重点**：拉出 `icache.state`、`icache.pfActive`、`icache.pfValid`、`icache.pfLineAddr`、`icache.pfCnt`，观察 I-Cache 每次回填结束后如何自动启动 `L+1` 后台预取，以及命中 `pfBufHit` 时 1 周期秒级提升！
- **思考题**：如果把外部 `io.mem` 从 32-bit 一次搬 1 个字，改成 **128-bit 宽总线一次搬整条缓存行**（延迟从 44 拍降到 11 拍），Next-Line 预取器的提速幅度会发生什么变化？

---

下一章：[14_phase10_rv32a_uart_and_rtos.md](14_phase10_rv32a_uart_and_rtos.md) — 正式迈入操作系统世界：`RV32A` 原子扩展、双向交互 UART 与抢占式多任务 RTOS！
