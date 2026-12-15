# MyRV cbf675d · Single VU 实体 LED 版

本包独立使用，不能混入上一版的虚拟 IO 约束。CPU 和固件沿用 Phase 7 双发射、16 KiB BRAM 版本。无需外接 LED 和串口线。板载时钟仍需通过板卡管理软件设置。

1. 手册第 11 页图 1-2 找到 J5 与 J6 之间的 LED35～37。第 69 页表 5-15 给出它们的引脚。LED35 是心跳，LED36 是 PASS，LED37 是 FAIL。均为高电平亮。按 PCM P_SW4 再松开可重启。UART TX 引到 PCM P_J6.1，首次验证留空。
2. 手册第 21、23 页说明上次保存的电压会恢复。先看 FPGA 模块上 J5、J8 电压指示灯，各记一个灯号。J5 的 LED19、20、21、22 分别对应 1.8、1.5、1.35、1.2 V。J8 的 LED31、32、33、34 顺序相同。如果看不清、没有唯一亮灯或为 1.35 V，先核对板卡管理界面和原厂约束，不要猜或随意改电压。
3. 在本目录用 Vivado Tcl Console 执行 `source led_pins.tcl`，再执行 `make_led_xdc LED22 LED34`（只适合实际亮灯是 LED22 和 LED34 的情况，按 J5、J8 顺序替换）。脚本返回生成的 XDC 文件名，支持 1.2、1.5、1.8 V。此操作仅生成文件，不改变板卡电压。
4. GUI 工程只加入 ProdigyTop.sv、MyRvFpgaTop.sv、hello.mem 和生成的一个 XDC。顶层 ProdigyTop，综合宏 ENABLE_INITIAL_MEM_=1。BoardTest.sv 只用于仿真。也可在本目录命令行直接运行 `vivado -mode batch -source build.tcl -tclargs PART LED22 LED34`，替换实际完整料号和两个指示灯号，脚本会自动生成 XDC。用 `get_parts xcvu440-flga2892-*` 查看候选，速度等级以实物资料为准。
5. 检查 Vivado 日志中的固件读入、IO 电压、RAM、DRC、布线和时序报告。使用与板卡匹配的正常供电和散热，设置全局时钟第 4 对为板载 50 MHz，按原配置方式下载 bit，确认时钟读回。按下并释放 P_SW4。LED35 约每秒闪 3 次，正常情况下 LED36 亮、LED37 灭。LED1 只反映 FPGA 配置完成。不要拆散热器或探测芯片底部焊球。

未在 Vivado 或实际板卡验证。逻辑仿真可在解压目录执行以下命令。

```sh
verilator --binary --timing -j 4 --top-module BoardTest --Mdir obj_board -DENABLE_INITIAL_MEM_ --Wno-WIDTH BoardTest.sv ProdigyTop.sv MyRvFpgaTop.sv
obj_board/VBoardTest
```
