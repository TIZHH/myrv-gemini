# MyRV PQC-SoC v2 · Single VU Prodigy (XCVU440) 上板包

本目录包含可直接提交给 Vivado 综合的完整 RTL 与 16 KB BootROM，同时内置 **顺序超标量（`MyRvFpgaTop.sv`）** 与 **2-Wide 乱序核（`MyRvFpgaTop_ooo.sv`）** 两套预生成网表，专为后续在 **S2C Single VU (XCVU440)** 上运行后量子密码（PQC）打造。

## 已绑定物理引脚（`prodigy.xdc`）

| 信号 | 引脚 | 手册位置 | 功能 |
|---|---|---|---|
| `clk_p` / `clk_n` | `Y47` / `Y48` | CLK6 (Bank45, LVDS) | 100 MHz 差分系统时钟 |
| `rstn_fpga` | `AM41` | `SW2` (Bank43, LVCMOS18) | 复位按键（按下=低电平） |
| `uart_tx` | `B10` | `J1.H28` (Bank73, LVCMOS18) | 115200 8N1 串口发送 |
| `uart_rx` | `A10` | `J1.H29` (Bank73, LVCMOS18) | 115200 8N1 串口接收（Bootloader 下载） |
| `led_hb` | `BL52` | `LED35` (Bank39, LVCMOS18) | 心跳闪烁灯（~3 Hz，亮闪说明时钟/复位正常） |
| `led` | `BC54` | `LED36` (Bank40, LVCMOS18) | 自检 / 程序 PASS 常亮灯 |
| `led_fail` | `BK53` | `LED37` (Bank40, LVCMOS18) | 自检 / 程序 FAIL 报错灯 |

## 1. Vivado 一键综合（顺序核 & 乱序核）

无需安装 Mill/Chisel 或 RISC-V GCC，直接在 Vivado 主机运行：

```sh
cd fpga/prodigy

# 路线 1：2-Wide 顺序核（已实板验证 100 MHz WNS=+0.951 ns, 23k LUT, 130 BRAM）
vivado -mode batch -source build.tcl

# 路线 2：2-Wide 乱序核（OooCore + RV32A + M/S/U + Sv32 MMU，实测 100 MHz WNS 与极限 Fmax）
vivado -mode batch -source build.tcl -tclargs ooo
```

（若想只建工程在 GUI 里操作，追加 `gui`，例如 `-tclargs gui` 或 `-tclargs ooo gui`。）

运行结束后终端会直接打印 `CORE=... | WNS=... ns | WHS=... ns | Est Fmax=... MHz`，同时把详细报告输出在 `results/<时间戳>-<core>/` 目录下。

## 2. 上板烧录与验收

烧录生成的 `myrv.bit`，按一下 **SW2**：
- `LED35` 持续闪烁心跳；
- `LED36` 常亮 PASS，`LED37` 灭；
- 终端运行验证：
  ```sh
  PORT=/dev/ttyUSB0
  python3 check_uart.py "$PORT" --timeout 5
  ```

## 3. 2 秒串口下载任意新固件（无需重跑 Vivado！）

以后编译好链接在 `0x8000_0000`（使用 `sw/fpga/fpga_ram512k.ld` + `sw/fpga/fpga_crt0.S`）的任意 C / PQC 程序 `.bin`，直接通过 `A10` 串口下载运行：

```sh
python3 uart_load.py /dev/ttyUSB0 path/to/app.bin
```

程序跑完会自动安全返回 BootROM，随时可以继续下载下一版程序！

## 4. 一键实板跑全套 6 档后量子密码基准（ML-KEM + ML-DSA）

`pqc_bins/` 已预编译好 `demo_hello.bin` 以及全部 6 个 NIST 正式标准算法（`ml_kem_512/768/1024.bin` + `ml_dsa_44/65/87.bin`，每个仅 25–32 KB，无需在板子电脑安装 RISC-V GCC）：

```sh
python3 run_pqc_suite.py /dev/ttyUSB0
# 或只跑单个算法：
python3 run_pqc_suite.py /dev/ttyUSB0 --only ml_kem_768
```
