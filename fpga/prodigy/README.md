# Phase 7 · Single VU 实体串口版

输入和 CPU 都是 **100 MHz**，`IBUFDS → BUFG → MyRvFpgaTop`，无分频。UART 每位 868 个周期，约 115207 baud，接收端设置 115200 8N1、无流控。

## 首次实板通过

- 验证版本为 `153a2d5`，运行在 S2C Single VU XCVU440 上。CPU 使用顺序双发射、两路组相联 I/D Cache 和 `bht2` 分支预测。
- Vivado GUI 完成综合、布局布线和 bitstream 生成。实板操作者确认布线后 100 MHz（10 ns）时序通过。
- JTAG 下载后，服务器通过 B10 实体串口持续收到 `MyRV Phase7 OK`。固件启动时执行一次 `hello_c` 自检，随后约每 100 ms 重发自检结果。

本记录依据实板操作者反馈。具体时序裕量、原始报告和 bitstream 未归档到仓库。

## 上板前核对

沿用原 `cpu_uart.xdc` 对应的 Single VU 机位和线缆，器件 `xcvu440-flga2892-2-e`。确认实物型号。Player Pro 选择板载第 6 对时钟，设为 100 MHz，检查读回。XDC 只约束时序，无法设置板载时钟发生器。

| 顶层端口 | 引脚 | 实物 |
|---|---|---|
| clk_p / clk_n | Y47 / Y48 | CLK6 LVDS，手册第 26 页 |
| uart_tx | B10 | J1 的 H28，手册第 33 页，沿用已验证的串口适配电路 |
| rstn_fpga | AM41 | 实体 SW2，按下复位，松开启动 |
| led | BC54 | 实体 LED36，自检通过并发送完成后亮，保持到复位 |

B10、AM41、BC54 的 XDC 沿用 LVCMOS18。确认 VCC_J1、VCC_J4、VCC_J5 均为 1.8 V（第 23 页 LED3、LED15、LED19），不匹配时先核对原机位配置。B10 没有直接连到板载 J14 或 P_J6。服务器必须能访问原串口接收设备，仅接 JTAG 不提供此串口。不要把 RS-232 电平直接接到 FPGA IO。

## 路线 A · Vivado 命令行

在仓库根目录运行，服务器只需有对应器件支持和许可的 Vivado，无需重编固件。

```sh
cd fpga/prodigy
vivado -mode batch -source build.tcl
```

每次在 `results/时间戳-进程号/` 创建独立工程。日志给出 `PROJECT` 和 `BITSTREAM` 路径。输出为 `myrv.xpr`、`myrv.bit` 和报告。脚本检查建立与保持时间并在负裕量时停止。若构建中断，查看当次运行的 `myrv.runs/*/runme.log`。不要下载旧目录中的 bit。脚本不自动给板卡编程。

## 路线 B · Vivado GUI

要在 GUI 中自己走完整流程，打开 Create Project → RTL Project，选一个新的可写目录。按下列清单添加文件。如果选择 Copy sources into project，后续 git pull 后也要重新导入新文件。

1. Add Sources 添加 `ProdigyTop.sv`、`MyRvFpgaTop.sv` 和 `hello.mem`。确认前两者为 SystemVerilog，后者为 Memory Initialization Files。**不要添加 BoardTest.sv**，里面有仿真用的原语模型。
2. Add Constraints 只添加 `prodigy.xdc`。选 Parts → `xcvu440-flga2892-2-e`。创建工程，将 `ProdigyTop` 设为 Top。
3. 在 Vivado Tcl Console 执行 `set_property verilog_define {ENABLE_INITIAL_MEM_=1} [get_filesets sources_1]`。这会启用 `$readmemh("hello.mem", Memory)`，缺少它时 CPU 可能没有启动程序。
4. Run Synthesis → Run Implementation → Open Implemented Design。检查下方报告后 Generate Bitstream。GUI 生成的文件通常是 `<工程名>.runs/impl_1/ProdigyTop.bit`。

也可以在 `fpga/prodigy` 执行 `vivado -mode batch -source build.tcl -tclargs gui`，它只建工程。用 GUI 打开日志列出的 `myrv.xpr`，从第 4 步开始。

如果旧工程报 `Synth 8-3391`、`Memory_reg`、`131072 bits`，先更新 `MyRvFpgaTop.sv`。新版 `mem_4096x32` 有 `R0_*` 和 `RW0_*` 两组端口，而不是旧版的 `R0_*`、`R1_*`、`W0_*`、`W1_*`。如果原日志路径包含 `.srcs/sources_1/imports/`，Vivado 还在用工程内副本，`git pull` 不会更新它。删除工程里对旧 SV 的引用，再添加更新后的 SV，或新建工程。确认 `ENABLE_INITIAL_MEM_=1` 仍然开启，重新 Run Synthesis。不要通过 `dissolveMemorySizeLimit` 把 16 KiB 启动 RAM 展开成触发器。

## 两条路线的共同验收

- 看综合日志，确认没有读不到 `hello.mem` 或丢弃初始化的警告。核对 IO、RAM 推断、时钟周期 10 ns、布线完成、无 DRC 错误、必要时序路径都已约束且 WNS/WHS ≥ 0。若 100 MHz 时序不满足，先处理关键路径，不能仅改 XDC 周期。
- 沿用旧工程的 JTAG 下载流程。在 Vivado Hardware Manager 中 Open Target，确认目标 U1，Program Device 选本次 bit。复核板上 CLK6 后按下再松开 SW2。
- 在连接串口适配器的 Linux 服务器执行以下命令。若运行 Vivado 和接串口的是不同主机，请在有串口的主机上执行接收操作。

```sh
ls -l /dev/serial/by-id/
ls -l /dev/ttyUSB* /dev/ttyACM* 2>/dev/null
# 换成以前能收到 MYRV CPU UART OK 的那个设备
PORT=/dev/ttyUSB0
python3 check_uart.py "$PORT" --timeout 5
echo $?
```

`check_uart.py` 只读，退出码 0 为收到 OK，1 为固件 FAIL，2 为未收到完整结果或设备错误。要持续观察可运行 `picocom -b 115200 --flow n "$PORT"`，按 Ctrl+A、Ctrl+X 退出。同一时间只开一个接收程序。打开终端后按下并松开 SW2，可以看到一次启动输出和随后约每 100 ms 一次的结果。

```text
[hello_c] MyRV RV32I bare-metal C test
fib(20) = 6765
sorted  = -100, -7, 0, 7, 13, 13, 42, 99
[hello_c] OK!

MyRV Phase7 OK
```

晚打开终端只看到重复结果是正常的。若 LED36 亮但无数据，优先检查原 B10 接收路径、设备号、串口占用和读权限。乱码时检查实际时钟和 115200 8N1。灯灭且无数据时核对 SW2、时钟、固件初始化和时序。收到旧的 `MYRV CPU UART OK` 说明需要检查下载的 bit 或串口设备。

## 可选 · 从源码重建或仿真

在 `fpga/prodigy` 执行 `bash regenerate.sh` 会覆盖本目录的 `MyRvFpgaTop.sv` 与 `hello.mem`。需要 Mill、RISC-V GCC 和 Python。固件用 `bram.ld` 限制在 16 KiB 内，调用现有 hello_c 自检，再写 tohost，持续重发同一结果。生成器同步提取 tohost 地址，两个文件要配套更新。

```sh
verilator --binary --timing -j 4 --top-module BoardTest --Mdir obj_board \
  -DENABLE_INITIAL_MEM_ --Wno-WIDTH --Wno-TIMESCALEMOD BoardTest.sv ProdigyTop.sv MyRvFpgaTop.sv
obj_board/VBoardTest
```

仿真用 10 ns 时钟，从顶层 TX 按 115200 采样并校验文本、重发、复位与 LED。它无法验证 FPGA 时序、供电或服务器的实际接线。
