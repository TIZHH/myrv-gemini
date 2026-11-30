# 10. Phase 7 & 7b：独立可综合 FPGA SoC 与官方 EEMBC CoreMark 跑分

- **对应 Commit**：
  - `cbf675d`（`phase7: add standalone synthesizable FPGA SoC top (BRAM + 8N1 UART TX + LEDs)`）
  - `2cefbf7`（`phase7b: integrate official EEMBC CoreMark benchmark & CoreMark/MHz PMU harness`）
- **核心文件**：`myrv/src/myrv/fpga/MyRvFpgaTop.scala`、`OnChipBram.scala`、`UartTx.scala`、`sim/fpga_sim_main.cpp`、`sw/apps/coremark/core_portme.c`

---

## 一、核心原理知识

### 1. 从“仿真顶层”到“真 FPGA 顶层”差在哪？
之前的 `MyRvSocTop` 把内存和串口都留给了 C++ 测试台（`sim_main.cpp`）。要把 CPU 真正烧进 FPGA 开发板，芯片顶层只能有真实物理引脚：**时钟 `clock`、异步复位按键 `rst_n`、1-bit 串口发送线 `uart_tx`、几颗状态 LED**！
因此在片内必须补齐三个真实硬件外设：
1. **片上双口 BRAM（`OnChipBram`）**：用 Chisel `SyncReadMem` + `$readmemh` 初始化固件，把 `.bin` 转成 `.hex` 随 bitstream 一起固化进 FPGA Block RAM，上电即自举运行！
2. **8N1 硬件串口发送器（`UartTx`）**：按波特率分频（如 50 MHz / 115200 = 434 拍/bit），把并行字节按 **`1 bit 起始位(0) → 8 bit 数据(LSB 在先) → 1 bit 停止位(1)`** 串行打到 1-bit `uart_tx` 引脚上，并配一个 16 字节硬件 FIFO 防止 CPU 连续打印时丢字符。
3. **复位同步器（2-FF Reset Synchronizer）**：把开发板外部异步按键复位同步到系统时钟域，消除亚稳态。

### 2. 什么是官方 EEMBC CoreMark 与 `CoreMark/MHz`？
自己写的微基准很难和业界处理器横向对比。**EEMBC CoreMark** 是全球处理器领域最公认的通用整数性能基准，包含 4 大核心算法并做严格的 **4 项 CRC 校验**（防编译器作弊或算错）：
1. **链表操作（`crclist`）**：密集指针跳转与访存（考验 Load-Use 隐藏与乱序调度）；
2. **矩阵运算（`crcmatrix`）**：密集乘加（考验乘法器吞吐与 ILP）；
3. **有限状态机（`crcstate`）**：复杂不可预测条件分支（考验分支预测与误预测惩罚）；
4. **CRC 校验（`crcfinal`）**：密集循环与位运算。
- **核心指标**：`CoreMark/MHz = 1,000,000 / 单次迭代时钟周期数`（衡量**同主频下的微架构效率**，不依赖主频高低，非常适合评估 RTL 架构优劣！常见 ARM Cortex-M3/M4 约 `3.0 ~ 3.4 CoreMark/MHz`）。

---

## 二、MyRV-Gemini 项目实现详解

### 1. Phase 7 独立 FPGA SoC（`MyRvFpgaTop`）
- **零侵入封装**：直接复用 `MyRvSocTop(enableSimDebug = false)`，外面接 `OnChipBram`（16 KB 双口，同时服务 I$/D$ + 监听 `tohost` 点亮 `io_ledPass`/`io_ledFail`）和 `UartTx`。
- **物理引脚级闭环验证（`sim/fpga_sim_main.cpp`）**：不偷看任何内部信号！C++ 端实现了一个真实的 **8N1 串口波形采样解码器**，只盯着 `io_uartTx` 这一根 1-bit 线逐比特采样，完整还原出 `hello_c` 的 109 字节输出并看到 `io_ledPass = 1`！
- **踩坑小贴士**：CIRCT `firtool` 会用 `` `ifdef ENABLE_INITIAL_MEM_ `` 包裹 `$readmemh`，因此在 `Makefile` 的 `test-fpga` 中必须给 Verilator 传入 `-DENABLE_INITIAL_MEM_` 才会加载固件镜像！
- **Yosys 综合（`make synth-fpga`）**：`MyRvFpgaTop`（2-Wide + BHT2 + 1KB 2-Way + 16KB BRAM + 8N1 UART）仅 **67,824 个单元**，BRAM 与 FIFO 全部干净推断！

### 2. Phase 7b 官方 CoreMark 裸机移植（`sw/apps/coremark/`）
- 移植官方 Apache-2.0 `eembc/coremark` 源码，在 `core_portme.h/.c` 中对接 `mcycle`/`minstret` 硬件 PMU，用定点整数精确打印 3 位小数 `CoreMark/MHz` 和完整 PMU 账单。
- **建立路线 A 基准线（精确 `276,956` 指令，4 项官方 CRC 全匹配）**：
  - Spike 理想 1.0 IPC 参考：`3.610 CoreMark/MHz`
  - 1-Wide 标量（理想内存）：`3.255 CoreMark/MHz`（`307,171` 拍，IPC `0.901`）
  - 2-Wide 顺序超标量（理想内存）：`3.573 CoreMark/MHz`（`279,850` 拍，IPC `0.989`）
  - **2-Wide + 1KB 2-Way Cache @ 10 周期 RAM**：仅 **`1.481 CoreMark/MHz`**（`675,128` 拍，其中 **`394,719` 拍全是访存停顿**，I$ Miss 5,135 次、D$ Miss 723 次）——精准锚定了后面 Phase 8–9 的攻坚靶心！

---

## 三、动手实验与观察

```bash
# 1. 跑独立 FPGA SoC 物理引脚 8N1 波形解码仿真 & Yosys 综合
make test-fpga
make synth-fpga
gtkwave sw/build/fpga_hello/fpga_uart.fst

# 2. 跑官方 CoreMark（可自由切换 --width 1 / --width 2 / --ooo 和 MEM_LATENCY！）
make coremark CHISEL_ARGS="--width 2 --bp tournament --cache 2way --sb off" MEM_LATENCY=10
```

- **GTKWave 观察重点**：在 `fpga_uart.fst` 里看 `io_uartTx` 这一根 1-bit 线上的方波（起始位 0 → 8 个数据位 → 停止位 1）以及 `io_ledPass` 变高的瞬间！
- **思考题**：为什么 CoreMark 的代码段只有约 8 KB，在 1 KB I-Cache 下却发生了 5,135 次 I-Cache Miss？（想想容量缺失 Capacity Miss 与循环工作集的关系！）

---

下一章：[11_phase8a_store_buffer.md](11_phase8a_store_buffer.md) — 隐藏写延迟的第一步：4 项写缓冲与 Store-to-Load Forwarding！
