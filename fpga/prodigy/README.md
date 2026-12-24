# MyRV PQC-SoC v2 · Single VU Prodigy (XCVU440) 上板包

本目录包含可直接提交给 Vivado 综合的完整 RTL 与 16 KB BootROM，专为后续在 **S2C Single VU (XCVU440)** 上运行后量子密码（PQC，如 Kyber / Dilithium）打造。

## 硬件配置（相对 Phase 7 的基建升级）

| 项目 | Phase 7 基线 | 本版 PQC-SoC v2 |
|---|---|---|
| 核心配置 | 2-Wide 顺序 + BHT2 + 1 KB Cache | **2-Wide 顺序 + Tournament BPU + 16 KB 2-Way I$/D$ + StoreBuffer + Prefetch**（一键 `--ooo` 可切乱序核） |
| 片上内存 | 16 KB 单区 BRAM（改代码需重跑 Vivado） | **16 KB BootROM (`0x0000_0000`) + 512 KB MainRAM (`0x8000_0000`)** |
| BRAM 推断 | 仅 DCache/BRAM 单写口 | **ICache / DCache / BootROM / MainRAM 全部严格单写口 (`R0+W0` / `R0+RW0`)**，杜绝 Vivado `Synth 8-3391` |
| 串口 | 单向 `UartTx` | **双向 115200 8N1 `Uart`（16B TX / 64B RX FIFO）+ CRC32 串口下载器** |
| 性能剖析 | 32 位 `mcycle`（42 秒溢出） | **64 位 `rd_mcycle64()` / `rd_minstret64()` + 全套 PMU + 硬件自检（含 Kyber $q=3329$ 模乘测速）** |
| I$/D$ 一致性 | 仅 `FENCE` 刷 D-Cache | **`FENCE` 自动刷脏 D-Cache 并清空 I-Cache**，支持串口反复下载新固件直接运行 |

## 1. 在 Vivado 主机上综合与生成 Bitstream

无需安装 Mill/Chisel 或 RISC-V GCC，直接运行：

```sh
cd fpga/prodigy
vivado -mode batch -source build.tcl
```

或在 Vivado GUI 中只建工程：

```sh
vivado -mode batch -source build.tcl -tclargs gui
```

脚本会在 `fpga/prodigy/results/<时间戳>/` 下自动输出 `utilization.rpt`、`timing.rpt`、`clocks.rpt`、`drc.rpt` 和 `myrv.bit`（若 WNS/WHS < 0 会自动报错提醒）。

> **重点验收项**：检查 `utilization.rpt` 确认 `Block RAM Tile` 正常推断（约 130~160 块 RAMB36，绝不能展开成 Flip-Flops），检查 `timing.rpt` 确认 100 MHz 时序收敛（WNS ≥ 0）。

## 2. 上板烧录与验证（兼容现有 5 根物理引脚）

默认 `ProdigyTop.sv` 与 `prodigy.xdc` 完全沿用已验证的 5 根引脚（`CLK6 Y47/Y48`、`SW2 AM41`、`TX B10`、`LED36 BC54`），烧录 `myrv.bit` 后按下再松开 **SW2**：

```sh
PORT=/dev/ttyUSB0   # 换成板子串口设备
python3 check_uart.py "$PORT" --timeout 5
```

正常会看到 BootROM 依次完成 **512 KB MainRAM 扫描测试**、**Kyber `q=3329` 256 点 Montgomery 模乘 + 64 位 PMU 测速**，点亮 **LED36**，并周期性输出 `MyRV PQC-SoC READY`：

```text
=== MyRV PQC-SoC v2 BootROM ===
Core: 2-Wide InOrder | RAM=512KB | I$/D$=16KB | SB=1 | PF=1
[BOOT] Kyber-q3329 256x MontMul OK: sum=... cyc=... inst=... dmiss=...
[BOOT] Self-test PASS (512KB RAM + Cache + 64b PMU)

MyRV PQC-SoC READY
```

## 3. 接上 `uart_rx` 后实现“2 秒串口下载新算法”

一旦确认了你串口转接板对应的 RX 引脚（或改接板载 J14 `E33/D31`、PCM P_J6 `AY28/BA27`）：

1. 取消 `prodigy.xdc` 末尾 3 行 `uart_rx` 注释，填入实际引脚号；
2. 重新综合一次（加上 `rx` 参数）：
   ```sh
   vivado -mode batch -source build.tcl -tclargs rx
   ```
3. 以后编译好任何链接在 `0x8000_0000`（使用 `sw/fpga/fpga_ram512k.ld` + `sw/fpga/fpga_crt0.S`）的 C / PQC 算法 `.bin`，直接串口秒下：
   ```sh
   python3 uart_load.py /dev/ttyUSB0 path/to/app.bin
   ```

## 4. 顺手测试乱序核 (`OooCore`) 在 VU440 上的极限频率

在装有 Mill 与 RISC-V GCC 的开发机上，只需加一个 `--ooo` 参数即可重新生成乱序核版 `MyRvFpgaTop.sv`：

```sh
bash fpga/prodigy/regenerate.sh --ooo
```

然后提交到 Vivado 主机跑一轮 `build.tcl`，看 `timing.rpt` 中的 `WNS` 即可实测 `OooCore` 在 XCVU440 上的最高频率！
