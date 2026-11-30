# 00. 前置必修：Scala 语法、Chisel 6 硬件构造思维与项目工具链

在正式翻开第一个 CPU Commit 之前，本章帮你一次性扫清所有**语言与工具障碍**。你不需要提前精通 Scala 后端开发——写 Chisel 只需要掌握 Scala 约 15% 的核心语法，外加最关键的**“软件元编程生成硬件电路”**思维。

---

## 一、写 Chisel 必需的 Scala 核心语法速查

### 1. 变量与常量：`val` vs `var`
```scala
val width = 32          // 不可重新赋值（类似 C++ const），Chisel 中 95% 场景用 val
var idx   = 0           // 可重新赋值，仅用于编译期循环/参数解析（如 EmitVerilog.scala）
```
> **关键提醒**：在 Chisel 里，用 `val x = RegInit(0.U(32.W))` 声明一个硬件寄存器。`val` 表示 **Scala 引用 `x` 永远指向这个寄存器节点**，而给这个寄存器连硬件输入信号用的是 Chisel 操作符 `:=`（而不是 Scala 的 `=`）！

### 2. 类、单例对象与 `case class`
```scala
// 1. case class：不可变配置数据结构，自带 copy()、equals()、toString()
//    本项目用它管理全芯片参数（见 myrv/src/myrv/config/CoreConfig.scala）
case class CacheConfig(
  enabled: Boolean = true,
  sets: Int = 32,
  ways: Int = 2,
  lineBytes: Int = 16
) {
  def totalBytes: Int = sets * ways * lineBytes
}
val cfg4k = CacheConfig(sets = 128) // 带默认值 + 命名参数

// 2. object：全局单例（类似静态命名空间），用于存放枚举与常量表
object Rv32iInst {
  def ADD = BitPat("b0000000??????????000?????0110011")
}

// 3. class：硬件模块类，继承 Chisel 的 Module
class Alu extends Module { ... }
```

### 3. 集合、高阶函数与循环（硬件批量生成的利器！）
Chisel 比传统 Verilog 强大 10 倍的核心原因，就是可以直接用 Scala 的 `Seq` / `map` / `zipWithIndex` / `for` 来**批量生成硬件连线与多路选择器**：
```scala
// 生成 2 路同步 SRAM 数组（List/Seq of SyncReadMem）
val dataArrays = Seq.fill(cfg.ways)(SyncReadMem(cfg.sets, UInt(lineBits.W)))

// 对每一路生成命中判断电路，然后用 reduce(_ || _) 合成一个 OR 树
val wayHits = (0 until cfg.ways).map { w =>
  validRegs(w)(regIdx) && (rdTags(w) === regTag)
}
val lookupHit = wayHits.reduce(_ || _)

// 遍历索引并同时拿到元素和下标（常见于保留站 RS 的发射选择）
aluRs.zipWithIndex.map { case (entry, idx) =>
  entry.valid && entry.s1Ready && (idx.U =/= aluSel0)
}
```

### 4. `Option[T]`：优雅地做“可选硬件端口”
本项目实现**仿真/综合严格隔离**的核心技巧就是 `Option[T]`：
```scala
// 当 enableSimDebug == true 时才生成 CommitDebugIO 端口；综合时该端口完全不存在！
val dbg = if (cfg.enableSimDebug) Some(new CommitDebugIO) else None

// 仅当 Some(d) 存在时才连线；如果是 None 则什么电路都不生成
io.dbg.foreach { d =>
  d.valid := commit0Retire
  d.pc    := headRob.pc
}
```

### 5. 函数定义 `def`（复用组合逻辑子电路）
在模块内部用 `def` 写小辅助函数，相当于**零开销内联硬件模板**（如 `OooCore.scala` 里的 `resolveOp`、`snoopCdb`）：
```scala
def satUpdate(cnt: UInt, inc: Bool): UInt =
  Mux(inc, Mux(cnt === 3.U, 3.U, cnt + 1.U), Mux(cnt === 0.U, 0.U, cnt - 1.U))
```

---

## 二、Chisel 6 硬件构造核心概念

### 1. 第一定律：区分“编译期（Scala）”与“运行期（硬件电路）”
这是初学 Chisel 最容易晕、但一旦开窍就彻底通透的法则：

| 维度 | Scala 编译期（Elaboration） | 硬件运行期（RTL 电路） |
| :--- | :--- | :--- |
| 数据类型 | `Int`, `Boolean`, `String` | `UInt(32.W)`, `SInt(32.W)`, `Bool()` |
| 条件分支 | `if (...) { ... } else { ... }`（决定**生成哪套电路**） | `when (...) { ... }.elsewhen (...) { ... }.otherwise { ... }` 或 `Mux(cond, a, b)`（生成**硬件多路选择器**） |
| 相等比较 | `==` / `!=` | `===` / `=/=`（**千万别混用！**） |
| 赋值连线 | `=` | `:=`（驱动硬件信号）或 `<>`（双向 Bundle 批量对接） |

### 2. 常用硬件原语速查
- **字面量与位宽**：`0.U(32.W)`、`true.B`、`"h80000000".U(32.W)`、`"b1111".U(4.W)`。
- **位切片与拼接**：`inst(19, 15)`（注意 Chisel 是 `[高位, 低位]`，包含两端）、`Cat(high, low)`（高位在前拼接）。
- **端口组 `Bundle` 与翻转 `Flipped`**：
  ```scala
  class IMemBus extends Bundle {
    val reqValid = Output(Bool())
    val reqReady = Input(Bool())
    val reqAddr  = Output(UInt(32.W))
  }
  // Master 端用 new IMemBus，Slave 端用 Flipped(new IMemBus)，连接用 <>
  ```
- **组合线网 `Wire` 与默认值 `WireDefault`**：
  - `val x = Wire(Bool())`：必须保证所有路径都有驱动，否则报未初始化错误。
  - `val hit = WireDefault(false.B)`：先给默认低电平，后面在 `when(...)` 里覆盖（最后一次生效原则，**Last-Connect Semantics**！）。
- **时序寄存器 `Reg` / `RegInit` / `RegNext`**：
  - `val pc = RegInit("h80000000".U(32.W))`：带同步复位的 32 位寄存器。
  - `VecInit(Seq.fill(16)(0.U.asTypeOf(new RobEntry)))`：可按硬件下标动态读写的寄存器数组。
- **片上 SRAM：`SyncReadMem`**（FPGA 友好的灵魂！）：
  - 与 `Reg(Vec(...))`（综合成海量触发器）不同，`SyncReadMem(sets, UInt(128.W))` 读操作有 **1 周期同步延迟**，FPGA 工具（Vivado / Yosys）会直接把它映射成高密度 **Block RAM (BRAM)**！
- **枚举状态机 `ChiselEnum` + `switch/is` + `MuxLookup`**：
  ```scala
  object State extends ChiselEnum { val sIdle, sLookup, sRefill = Value }
  val state = RegInit(State.sIdle)
  switch(state) {
    is(State.sIdle) { ... }
  }
  ```
- **优先级编码器 `PriorityEncoder` & 独热码 `UIntToOH`**：
  - `PriorityEncoder(mask)` 返回最低位为 `1` 的下标（大量用于保留站唤醒、空闲槽分配和 TLB 命中选择）。

---

## 三、本项目完整工具链地图

搞清楚每个工具负责什么，整个构建与验证闭环一目了然：

```
  Chisel 6 (.scala)
        │  [1. Mill + CIRCT firtool]
        ▼
  SystemVerilog (.sv)  ─────────────────────► [5. Yosys] 可综合性检查 & 逻辑单元/BRAM 统计
        │
        │  [2. Verilator + sim/sim_main.cpp]
        ▼
  高速 C++ 仿真器 (build/VMyRvSocTop)
        ▲
        │  [3. riscv64-unknown-elf-gcc] 编译 .S / .c -> .elf / .bin
        │
  ┌─────┴─────────────────────────────┐
  │ 仿真输出                           │
  ├─► UART 串口文字 / 交互终端         │
  ├─► .fst 波形 ──► [4. GTKWave]       │
  └─► commit.log ──► [6. Spike DiffTest] 逐指令黄金比对！
```

### 各工具职责与常用命令
1. **Mill 1.4 (`build.mill`)**：Scala/Chisel 构建工具（比 sbt 更快、增量缓存极佳）。
   - `mill myrv.run --sim --target-dir generated/sim --ooo`：把 Chisel 生成为 SystemVerilog（`generated/sim/MyRvSocTop.sv`）。
2. **CIRCT `firtool`（内置在 Chisel 6 中）**：把 Chisel 中间表示（FIRRTL）优化并降级成干净可读的 SystemVerilog，并在编译期就能**静态检测出组合逻辑环（Combinational Cycle）**。
3. **Verilator 5.x**：把 SystemVerilog 编译成高度优化的多线程 C++ 仿真可执行文件（`build/VMyRvSocTop`），每秒可跑几十万到上百万时钟周期，并支持导出高压缩比 **FST** 波形。
   - 提示：本项目在无网络/受限缓存环境下编译时可加 `CCACHE_DISABLE=1`。
4. **RISC-V 交叉工具链 (`riscv64-unknown-elf-gcc` / `objcopy` / `objdump` / `nm`)**：
   - 使用 `-march=rv32ima_zicsr -mabi=ilp32` 把汇编和裸机 C 编译成 32 位 RISC-V ELF 与纯二进制镜像（`.bin`）。
   - 用 `objdump -d prog.elf` 反汇编对照波形查指令地址，极其好用！
5. **Spike (`riscv-isa-sim`) + `scripts/difftest.py`**：
   - RISC-V 官方指令集黄金模拟器。运行 `spike --isa=rv32ima_zicsr --log-commits` 记录每一条退休指令的 `(PC, 指令字, 写回寄存器, 写回值)`，再与我们 CPU 的 `commit.log` 逐条比对。哪怕第 50,000 条指令的某一位算错，也能秒级精准定位！
6. **Yosys (`scripts/yosys_check.ys`)**：
   - 开源逻辑综合工具。检查 `--synth`（关闭 `enableSimDebug`）生成的 Verilog 是否 100% 可综合、无锁存器隐患，并给出每个模块的精确单元数（Cells）与 SRAM 映射报告。
7. **GTKWave**：图形化波形查看器，直接打开 `.fst` 文件观察任意时钟沿的内部寄存器与信号跳变。

### 核心 `Makefile` 快捷入口速查
```bash
make sim   CHISEL_ARGS="--ooo --cache 4k --sb on --prefetch on"   # 生成 Verilog 并编译 Verilator 仿真器
make test  CHISEL_ARGS="--ooo --cache 4k --sb on --prefetch on" MEM_LATENCY=10  # 跑全套 14 项测试 + Spike DiffTest
make synth CHISEL_ARGS="--ooo --cache 4k --sb on --prefetch on"   # Yosys 可综合性检查
make coremark CHISEL_ARGS="--ooo --cache 4k --sb on --prefetch on" MEM_LATENCY=10  # 官方 CoreMark 跑分
make rtos  CHISEL_ARGS="--ooo --cache 4k --sb on --prefetch on" MEM_LATENCY=10  # 跑抢占式多任务 RTOS
make vm-os CHISEL_ARGS="--ooo --cache 4k --sb on --prefetch on" MEM_LATENCY=10  # 跑虚拟内存多进程 OS
```

---

准备好之后，打开下一章：[01_phase0_scaffold_and_difftest.md](01_phase0_scaffold_and_difftest.md)，正式搭建我们的 CPU 工程地基！
