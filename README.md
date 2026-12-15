# MyRV-Gemini: Educational RV32IM Microarchitecture Lab in Chisel

**Phase 7 实体串口上板分支** · [Vivado 批处理、GUI 和服务器串口验收](fpga/prodigy/README.md)。目标为 Single VU 的 CLK6 100 MHz 输入、B10 TX、SW2 和 LED36。预生成 RTL、固件和固定 XDC 已包含在仓库内。已做 Verilator 逻辑仿真，尚未验证 Vivado 实现和实板运行。

A step-by-step **RV32IM + Zicsr PMU + Branch Prediction + I/D-Cache** processor implemented in **Chisel 6**, verified with **Verilator**, bit-for-bit **Spike DiffTest**, and **Yosys** synthesis checks.

Each phase is recorded as a clean, self-contained git commit so you can study the microarchitecture evolution via `git log`, `git diff`, and GTKWave waveforms. See [docs/study_guide.md](docs/study_guide.md) for the full commit-by-commit study guide and measured experiment report.

## Commit History (Phase 0 → Phase 3b)
1. **Phase 0**: Chisel 6 + Mill 1.4 project scaffold, Verilator C++ harness (FST waveforms, NS16550 UART, `tohost`, configurable memory latency), Spike DiffTest comparator, Yosys synthesis script.
2. **Phase 1**: RV32I single-cycle baseline core (`Decoder`, `ImmGen`, `RegFile`, `Alu`, `BranchUnit`, `LsuAligner`) + ISA tests + bare-metal C app (`hello_c`).
3. **Phase 2a**: 5-stage in-order pipeline (`IF → ID → EX → MEM → WB`) with EX/MEM & MEM/WB forwarding, WB→ID bypass, load-use stall, branch flush, and multi-cycle bus handshaking.
4. **Phase 2b**: RV32M multi-cycle `MulDivUnit` (FPGA DSP-friendly 2-cycle multiplier + 32-cycle restoring divider) + synthesizable Zicsr Hardware PMU (`mcycle`, `minstret`, `mhpmcounter3..9`) + multi-kernel benchmark suite.
5. **Phase 3a**: Frontend Branch Prediction Unit (`Bpu.scala`: Always-Not-Taken / BTB + 2-bit BHT / BTB + GShare + 8-entry speculative RAS) + automated sweep (`make exp-bp`).
6. **Phase 3b**: FPGA-friendly `SyncReadMem` I-Cache (1-cycle streaming hit) & Write-Back D-Cache (Direct-Mapped / 2-Way LRU, MMIO bypass, `FENCE` dirty flush) + associativity conflict experiment (`make exp-cache`).

## Quick Start
```bash
# 1. Build Verilator simulator (default: GShare+RAS, 1KB 2-Way I$/D$) and run all tests
make test

# 2. Run Phase 3a Branch Predictor sweep (AlwaysNotTaken vs 2-bit BHT vs GShare+RAS)
make exp-bp

# 3. Run Phase 3b Cache & Associativity sweep (No-Cache vs 1KB DM vs 1KB 2-Way LRU @ 10-cycle RAM)
make exp-cache

# 4. Run Yosys synthesizability & cell-count check (enableSimDebug = false, FPGA-ready SV)
make synth

# 5. Export FST waveform and inspect in GTKWave
python3 scripts/run_tests.py --suite pipeline --march rv32im_zicsr --trace
gtkwave sw/build/pipeline/test_hazards/test_hazards.fst
```

## Key Measured Results
- **Branch Prediction** (`apps/bench`, ideal memory): `AlwaysNotTaken` 24.3% (IPC `0.698`) → `BTB + 2-bit BHT` 83.5% (IPC `0.801`, **1.15×**).
- **Cache Hierarchy** (`mem_latency = 10`):
  - General benchmark: No-Cache (`0.089` IPC) → 1 KB 2-Way LRU (`0.406` IPC, **4.52×**).
  - 1 KB stride conflict benchmark: 1 KB Direct-Mapped (`0.035` IPC, 2,048 misses) → 1 KB 2-Way LRU (`0.608` IPC, 0 misses, **17.0× over DM / 7.01× over No-Cache**).
- **Synthesizability**: Every phase passes `yosys` synthesis with `enableSimDebug = false` (Phase 3b full SoC: 49,585 cells with inferred `SyncReadMem` SRAM blocks).
