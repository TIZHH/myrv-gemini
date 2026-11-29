# MyRV-Gemini: Educational RV32IM Microarchitecture Lab in Chisel

A complete, step-by-step **RV32IM** processor & FPGA SoC lab written in **Chisel 6**, progressing from a bare project scaffold all the way to a **2-Wide Superscalar Core (IPC > 1.6)** with **Tournament Branch Prediction**, **Pipelined Multiplier**, **SyncReadMem I/D-Caches**, **M-Mode Traps & CLINT Timer Interrupts**, and a **Synthesizable Standalone FPGA SoC (BRAM + 8N1 Hardware UART TX)**.

Every stage is committed cleanly so you can learn by reading `git log`, `git diff`, and GTKWave waveforms. See [docs/study_guide.md](docs/study_guide.md) for the complete Chinese study guide and measured experiment tables.

## Evolution Roadmap (Phase 0 → Phase 7)
1. **Phase 0**: Chisel 6 + Mill 1.4 scaffold, Verilator C++ harness (FST, UART, `tohost`, latency model), Spike DiffTest, Yosys check.
2. **Phase 1**: RV32I single-cycle baseline core + ISA tests + bare-metal C app (`hello_c`).
3. **Phase 2a**: 5-stage in-order pipeline (`IF → ID → EX → MEM → WB`) with full forwarding, load-use stall, branch flush, and multi-cycle memory handshake.
4. **Phase 2b**: RV32M multi-cycle `MulDivUnit` + synthesizable Zicsr Hardware PMU (`mcycle`, `minstret`, `mhpmcounter3..9`) + multi-kernel benchmark (`apps/bench`).
5. **Phase 3a**: Frontend Branch Prediction Unit (`Bpu.scala`: Always-Not-Taken / BTB+2-bit BHT / GShare+RAS).
6. **Phase 3b**: FPGA-friendly `SyncReadMem` I-Cache (1-cycle streaming hit) & Write-Back D-Cache (Direct-Mapped / 2-Way LRU, MMIO bypass, `FENCE` dirty flush).
7. **Phase 4**: Speculative GHR + Tournament Predictor (`--bp tournament`) & 2-stage pipelined multiplier (`MulPipe`: cuts MDU stalls by **71.5%**).
8. **Phase 5**: M-Mode precise exceptions (`ECALL`/`EBREAK`/Illegal/`MRET`, Spike DiffTest OK) + on-chip CLINT hardware timer interrupts (`apps/timer_irq`).
9. **Phase 6**: **2-Wide Asymmetric In-Order Superscalar Core** (`DualIssueCore`, `--width 2`, 4R2W `DualRegFile`, dual-retire Spike DiffTest) breaking **1.625 IPC** (1.418 IPC with real BRAM caches @ 10-cycle RAM).
10. **Phase 7**: **Synthesizable Standalone FPGA SoC Top** (`MyRvFpgaTop`: 16 KB dual-port BRAM + 8N1 hardware `UartTx` + status LEDs), verified via 1-bit physical serial waveform decoding and Yosys synthesis.

## Quick Start Commands
```bash
# 1. Build default simulator and run full regression suite (11 tests + Spike DiffTest)
make test

# 2. Microarchitecture sweeps
make exp-bp            # Branch predictors + pipelined MUL comparison
make exp-cache         # No-Cache vs 1KB Direct-Mapped vs 1KB 2-Way LRU @ 10-cycle RAM
make exp-superscalar   # 1-Wide Scalar vs 2-Wide Superscalar (general + high-ILP workloads)

# 3. Standalone FPGA SoC verification (decodes 1-bit 8N1 UART TX pin waveform!) & Yosys synthesis
make test-fpga
make synth-fpga

# 4. Core SoC Yosys synthesizability check (enableSimDebug = false)
make synth CHISEL_ARGS="--width 2"
```
