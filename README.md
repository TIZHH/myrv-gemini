# MyRV-Gemini: Educational RV32IM Microarchitecture Lab in Chisel

A step-by-step RV32IM processor implemented in **Chisel 6** with **Verilator**, **Spike DiffTest**, and **Yosys** synthesis checks.
Each phase is recorded as clean, self-contained git commits so you can study the microarchitecture evolution via `git log` and `git diff`.

## Commit Roadmap
- **Phase 0**: Chisel 6 + Mill 1.4 project scaffold, Verilator C++ harness (FST waveforms, UART, `tohost`, latency model), Spike DiffTest script, Yosys check.
- **Phase 1**: RV32I single-cycle baseline core + ISA tests + bare-metal C apps.
- **Phase 2a**: 5-stage in-order pipeline (`IF -> ID -> EX -> MEM -> WB`) with forwarding, load-use stall & branch flush.
- **Phase 2b**: RV32M multi-cycle multiplier/divider + Zicsr hardware PMU counters (`mcycle`, `minstret`, `mhpmcounter*`).
- **Phase 3a**: Frontend branch prediction (Always-Not-Taken vs BTB+2-bit BHT vs GShare+RAS).
- **Phase 3b**: FPGA-friendly `SyncReadMem` I-Cache & D-Cache (Direct-Mapped & 2-Way Set-Associative) + memory-latency experiments.

## Quick Start
```bash
# Build Verilator simulator and run smoke test
make smoke

# Check synthesizability & gate/cell statistics via Yosys (enableSimDebug = false)
make synth
```
