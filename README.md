# MyRV-Gemini: Educational RV32IMA OoO CPU, Sv32 MMU & OS Lab in Chisel

A complete, step-by-step **RV32IMA** processor, **Sv32 MMU**, **FPGA SoC**, and **Operating System** lab written in **Chisel 6**, progressing from a bare project scaffold all the way to a **2-Wide Out-of-Order Execution Core (4.463 CoreMark/MHz, 1.995 IPC)** with **Dual-Slot Tournament Branch Prediction**, **Tomasulo RS + RAT + 16-ROB + OoO LSQ**, **Store Buffer**, **4 KB 2-Way BRAM I$/D$ + Next-Line Hardware Prefetcher**, **RV32A Atomics**, **M/S/U Privilege Modes**, **Sv32 MMU (I/D-TLB + 2-Level Hardware PTW)**, **Preemptive Multitasking RTOS (`MyRvRTOS`)**, and **Virtual-Memory Multi-Process OS (`MyRvOS`)**.

Every stage is committed cleanly so you can learn by reading `git log`, `git diff`, and GTKWave waveforms:
- **Sequential Study Curriculum (Recommended)**: Start with [learn/README.md](learn/README.md) (`00_scala_chisel_and_tools.md` → `15_phase11_msu_sv32_mmu_and_vm_os.md`), which introduces Scala/Chisel syntax & toolchain first, then pairs computer-architecture/OS theory with exact project implementation for every commit.
- **Measured Benchmarks & Experiment Logs**: See [docs/study_guide.md](docs/study_guide.md) for the complete experiment tables and design notes.

## Evolution Roadmap (Phase 0 → Phase 11)
1. **Phase 0**: Chisel 6 + Mill 1.4 scaffold, Verilator C++ harness (FST, UART, `tohost`, latency model), Spike DiffTest, Yosys check.
2. **Phase 1**: RV32I single-cycle baseline core + ISA tests + bare-metal C app (`hello_c`).
3. **Phase 2a**: 5-stage in-order pipeline (`IF → ID → EX → MEM → WB`) with full forwarding, load-use stall, branch flush, and multi-cycle memory handshake.
4. **Phase 2b**: RV32M multi-cycle `MulDivUnit` + synthesizable Zicsr Hardware PMU (`mcycle`, `minstret`, `mhpmcounter3..9`) + multi-kernel benchmark (`apps/bench`).
5. **Phase 3a**: Frontend Branch Prediction Unit (`Bpu.scala`: Always-Not-Taken / BTB+2-bit BHT / GShare+RAS).
6. **Phase 3b**: FPGA-friendly `SyncReadMem` I-Cache (1-cycle streaming hit) & Write-Back D-Cache (Direct-Mapped / 2-Way LRU, MMIO bypass, `FENCE` dirty flush).
7. **Phase 4**: Speculative GHR + Tournament Predictor (`--bp tournament`) & 2-stage pipelined multiplier (`MulPipe`: cuts MDU stalls by **71.5%**).
8. **Phase 5**: M-Mode precise exceptions (`ECALL`/`EBREAK`/Illegal/`MRET`, Spike DiffTest OK) + on-chip CLINT hardware timer interrupts (`apps/timer_irq`).
9. **Phase 6**: **2-Wide Asymmetric In-Order Superscalar Core** (`DualIssueCore`, `--width 2`, 4R2W `DualRegFile`, dual-retire Spike DiffTest) reaching **1.625 IPC**.
10. **Phase 7**: **Synthesizable Standalone FPGA SoC Top** (`MyRvFpgaTop`: 16 KB dual-port BRAM + 8N1 hardware `UartTx` + status LEDs), verified via 1-bit physical serial waveform decoding and Yosys synthesis.
11. **Phase 7b**: **Official EEMBC CoreMark** bare-metal port (`make coremark`) with all 4 official CRCs validated and exact hardware PMU `CoreMark/MHz` reporting.
12. **Phase 8a**: **4-Entry Store Buffer** (`StoreBuffer.scala`, `--sb on|off`) with 0-stall store absorption and byte-accurate Store-to-Load Forwarding.
13. **Phase 8b**: **2-Wide Out-of-Order Execution Core** (`OooCore.scala`, `--ooo`: 8-IFQ + Dual-Slot Tournament BPU + 32-RAT + 16-ROB + 6-AluRS + 2-MduRS + 4-OoO LSQ + 3-CDB) achieving **4.463 CoreMark/MHz** (1.236 IPC, **1.995 IPC** on `ilp_bench`).
14. **Phase 9**: **Next-Line I-Cache Stream Buffer Prefetcher** (`--prefetch on|off`) + **4 KB 2-Way BRAM Cache** (`--cache 4k`) + full Track A sweep (`make exp-ooo`), scaling 10-cycle RAM CoreMark to **3.133 CoreMark/MHz (2.12×)**.
15. **Phase 10**: **RV32A Atomics** (`LR.W`/`SC.W` + 9 `AMO*.W`) + **Bidirectional NS16550 UART** (`--interactive` live console) + **Preemptive Multitasking RTOS (`MyRvRTOS`)**.
16. **Phase 11**: **M/S/U Privilege Modes + Trap Delegation + Sv32 MMU** (`Sv32Mmu.scala`: 8-entry I/D-TLB + 2-level hardware PTW + precise Page Faults) + **Virtual-Memory Multi-Process OS (`MyRvOS`)** verified across all **61,303** retired OS instructions bit-for-bit against Spike!

## Quick Start Commands
```bash
# 1. Build flagship OoO + Sv32 MMU + 4KB Cache + Prefetch + Store Buffer simulator & run all 14 tests (Spike DiffTest)
make test CHISEL_ARGS="--ooo --bp tournament --cache 4k --sb on --prefetch on" MEM_LATENCY=10

# 2. Boot Operating Systems on our 2-Wide OoO RV32IMA + Sv32 MMU CPU!
make rtos CHISEL_ARGS="--ooo --bp tournament --cache 4k --sb on --prefetch on" MEM_LATENCY=10
make rtos-interactive CHISEL_ARGS="--ooo --bp tournament --cache 4k --sb on --prefetch on" MEM_LATENCY=10
make vm-os CHISEL_ARGS="--ooo --bp tournament --cache 4k --sb on --prefetch on" MEM_LATENCY=10

# 3. Run Official EEMBC CoreMark & microarchitecture sweeps
make coremark CHISEL_ARGS="--ooo --bp tournament --cache 4k --sb on --prefetch on" MEM_LATENCY=10
make exp-ooo           # Full Track A sweep: Scalar vs In-Order vs OoO + Cache/SB/Prefetch

# 4. Standalone FPGA SoC verification & full flagship Yosys synthesis (197,960 cells)
make test-fpga
make synth CHISEL_ARGS="--ooo --bp tournament --cache 4k --sb on --prefetch on"
```
