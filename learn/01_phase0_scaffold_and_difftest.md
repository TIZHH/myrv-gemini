# 01. Phase 0：工程骨架、仿真/综合隔离与 Spike DiffTest 地基

- **对应 Commit**：`28da8f7`（`phase0: init Chisel 6 + Mill scaffold, Verilator sim, Spike difftest & Yosys check`）
- **核心文件**：`build.mill`、`myrv/src/myrv/bus/MemBus.scala`、`myrv/src/myrv/EmitVerilog.scala`、`sim/sim_main.cpp`、`scripts/difftest.py`、`scripts/yosys_check.ys`

---

## 一、核心原理知识

### 1. 为什么在写第一条指令之前，要先搭“验证地基”？
很多初学者造 CPU 会直接开写 ALU 和译码器，跑两句汇编看波形觉得“好像对了”就继续往下叠流水线——结果叠到第 3 阶段出现隐藏 Bug，根本不知道是单周期译码错了、还是前递错了、还是缓存错了。

工业界芯片开发（包括 Rocket Chip、BOOM、香山）遵循**“验证先行”三大铁律**：
1. **黄金参考模型（DiffTest）**：把官方规范模拟器（Spike）当“标准答案”，每当我们的 CPU 退休（Commit）一条指令，立刻把 `(PC, 指令字, 写回目标寄存器 rd, 写回数据 wdata)` 与 Spike 逐条比对。
2. **仿真与综合严格解耦**：DiffTest 需要的调试观测口（`CommitDebugIO`）绝不能污染最终要上 FPGA 或流片的综合网表；同样，外部内存延迟模型放在 C++ 测试台，CPU 核心内部只认标准总线握手信号。
3. **持续可综合门禁（Yosys Check）**：每做一个功能，都用综合工具过一遍，确保我们没有不小心写出不可综合的语法或意外锁存器。

### 2. 解耦请求-响应总线（Decoupled Bus）
为了后面能无缝把“理想 0 周期内存”替换成“10 周期慢 RAM”或“多周期 Cache”，CPU 不能假设“发地址的同一拍数据一定回来”，而必须使用 **`reqValid` / `reqReady` / `respValid`** 握手协议：
- **发起请求**：Master 拉高 `reqValid` 并给出 `reqAddr`；只有当 Slave 同时拉高 `reqReady` 时，请求才算被接收（Handshake Fire）。
- **接收响应**：当 Slave 拉高 `respValid` 时，返回数据有效（0 周期内存可以在同一拍返回，多周期内存/Cache 则在若干拍后返回）。

### 3. `tohost` 退出约定与统一地址映射
为了同一份编译好的 ELF 既能跑在 Spike 上又能跑在我们的 Verilator 仿真器上，项目对齐了 RISC-V 官方约定：
- **主存 RAM**：`0x8000_0000` 起（16 MB），复位 `PC = 0x8000_0000`。
- **串口 UART TX**：`0x1000_0000`（兼容 NS16550），往该地址写 1 字节即向控制台打印 ASCII 字符。
- **`tohost` 符号**：测试程序往 `.tohost` 节写入 `1` 表示 `PASS`，写入 `(n << 1) | 1` 表示第 `n` 项测试失败。

---

## 二、MyRV-Gemini 项目实现详解

### 1. `MemBus.scala`：干净的总线与调试接口
- `IMemBus`：只读取指总线（`reqValid`, `reqReady`, `reqAddr`, `respValid`, `respData`）。
- `DMemBus`：读写数据总线，额外带 `reqWrite`、`reqWdata` 与 4-bit 字节写掩码 `reqWmask`（分别对应 32 位字里的 4 个字节，支持 `SB`/`SH`/`SW`）。
- `CommitDebugIO`：只在 `CoreConfig.enableSimDebug == true` 时通过 `Option[CommitDebugIO]` 实例化，综合模式（`--synth`）下该端口完全消失！

### 2. `EmitVerilog.scala`：双模式 Verilog 生成器
- `--sim`：打开 `enableSimDebug = true`，输出到 `generated/sim/MyRvSocTop.sv`，供 Verilator 编译仿真器。
- `--synth`：关闭 `enableSimDebug = false`，输出到 `generated/synth/MyRvSocTop.sv`，供 Yosys 综合检查。
- 传入 `firtool` 选项 `--lowering-options=disallowLocalVariables,disallowPackedArrays` 与 `-disable-all-randomization`，保证生成的 SystemVerilog 对 Yosys 和主流 FPGA 工具高度友好。

### 3. `sim/sim_main.cpp`：高性能 C++ 仿真驱动
- 维护一块 16 MB 内存数组 `ram`、加载 `.bin` 镜像、监听 `0x1000_0000` 串口输出与 `tohost` 退出。
- 支持两种内存模式：
  - `--mem-latency 0`：组合逻辑同周期返回（用于快速验证指令集功能与理想 IPC）。
  - `--mem-latency N`：通过 `PendingBusOp` 倒计时 `N` 拍后返回（用于测试多周期总线握手与后续 Cache 加速）。
- 每拍在上升沿前采样 `io_dbg_*` 写入 `commit.log`，并可选 `--trace out.fst` 导出波形。

### 4. `scripts/difftest.py`：逐指令黄金比对器
调用 `spike --isa=... --log-commits --log=... prog.elf`，解析从 `0x80000000` 到 `tohost` 写入为止的每一条退休指令，与 `commit.log` 逐一比对 `(pc, inst, rd, wdata)`；一旦出现不一致，立刻打印出错指令序号及前 3 条上下文。

---

## 三、动手实验与观察

```bash
# 查看 Phase 0 全部新增文件
git show 28da8f7 --stat

# 切到 Phase 0 跑冒烟测试与 Yosys 检查（最小骨架仅 110 个逻辑单元！）
git checkout 28da8f7
make smoke
make synth
gtkwave sw/build/smoke/smoke.fst
git checkout main
```

- **GTKWave 观察重点**：在 `smoke.fst` 里添加 `clock`、`reset`、`io_imem_reqAddr`、`io_dbg_pc`，观察复位释放 4 拍后 PC 如何每拍精确 `+4`。
- **思考题**：为什么 `sim_main.cpp` 在检测到 `tohost` 写入后还要额外多跑 2 拍（drain cycles）才退出？（提示：想想后面五级流水线里 `sw tohost` 在 MEM 阶段生效、但要到 WB 阶段才记录 `commit.log`！）

---

下一章：[02_phase1_single_cycle_rv32i.md](02_phase1_single_cycle_rv32i.md) — 正式实现完整的 RV32I 单周期处理器！
