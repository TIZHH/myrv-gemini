# MyRV Architecture Notes

## System Memory Map
| Address Range | Device | Notes |
| :--- | :--- | :--- |
| `0x1000_0000` | UART TX (NS16550 compatible) | Byte write prints ASCII to console (also works in Spike!) |
| `0x8000_0000` - `0x80FF_FFFF` | Main RAM (16 MB) | Reset PC = `0x8000_0000`, matches Spike default RAM |
| `tohost` symbol (in `.tohost`) | Simulation Exit / Status | Writing `1` = PASS, `(n << 1) | 1` = FAIL at test `n` |

## FPGA-Friendly Design Principles
1. **Core / SoC decoupling**: `MyRvCore` communicates exclusively through `IMemBus` and `DMemBus`.
2. **Debug isolation**: Commit trace ports (`CommitDebugIO`) are wrapped in `Option[CommitDebugIO]` controlled by `CoreConfig.enableSimDebug`. `make synth` builds with `--synth` (`enableSimDebug = false`).
3. **Synchronous memories**: Large tables (Caches, BTB) use `SyncReadMem` so FPGA tools map them to BRAMs.

## Phase 1: Single-Cycle RV32I Baseline
- Datapath building blocks in `myrv/src/myrv/core/`:
  - `InstDefs.scala` + `Decoder.scala`: Full RV32I `ListLookup` decoder
  - `ImmGen.scala`: I / S / B / U / J immediate extraction
  - `RegFile.scala`: 32x32 register file with `x0` hardwired to 0
  - `Alu.scala` + `BranchUnit.scala`: 32-bit ALU & 6-way branch evaluator
  - `Lsu.scala`: Byte/halfword/word lane shifting & sign/zero extension
- All 37+ RV32I base instructions complete in 1 clock cycle (IPC = 1.000 under 0-cycle ideal memory), verified bit-for-bit against Spike.

## Phase 2a: 5-Stage In-Order Pipeline
- Stages: `IF -> [IfIdReg] -> ID -> [IdExReg] -> EX -> [ExMemReg] -> MEM -> [MemWbReg] -> WB`
- Hazard handling (`HazardUnit.scala`):
  - **EX/MEM -> EX forwarding** (ALU result or `PC+4` for JAL/JALR)
  - **MEM/WB -> EX forwarding** (ALU, Load, or `PC+4` result)
  - **WB -> ID internal bypass** in `RegFile(enableWbBypass = true)`
  - **Load-Use 1-cycle stall** (freezes PC & IF/ID, inserts bubble into ID/EX)
  - **Branch/Jump flush** in EX (2-cycle penalty before Phase 3a branch prediction)
- Decoupled IMem/DMem handshaking supports both `--mem-latency 0` and multi-cycle memory latencies (`--mem-latency N`) with safe in-flight fetch discard on redirects.

## Phase 2b: RV32M Multi-Cycle MDU & Zicsr Hardware PMU
- `MulDivUnit.scala`:
  - Unified 33x33 signed registered multiplier (2-cycle latency, FPGA DSP-friendly) supporting `MUL`, `MULH`, `MULHSU`, `MULHU`.
  - 32-cycle restoring binary divider supporting `DIV`, `DIVU`, `REM`, `REMU`, with 1-cycle fast-path for `div by 0` and `INT_MIN / -1`.
  - Clean EX-stage backpressure (`exStall`) freezes IF/ID/EX and inserts a bubble into EX/MEM.
- `CsrFile.scala`:
  - Implements `CSRRW/CSRRS/CSRRC/CSRRWI/CSRRSI/CSRRCI`, 64-bit `mcycle`/`minstret`, and synthesizable microarchitecture PMU counters (`mhpmcounter3..9`).

## Phase 3a: Frontend Branch Prediction Unit (`Bpu.scala`)
- Parameterized via `CoreConfig.bpMode` (`--bp none|bht2|gshare`):
  - `AlwaysNotTaken`: Baseline (always predicts `PC + 4`).
  - `Bht2Bit`: 64-entry direct-mapped BTB + 128-entry PC-indexed 2-bit saturating counter PHT.
  - `GShareRas`: 64-entry BTB + 128-entry GShare PHT (`PC ^ GHR`) + 8-entry Return Address Stack (RAS) with speculative IF push/pop and exact EX checkpoint recovery.
- Correct predictions incur **0 penalty cycles**; mispredictions flush IF/ID + ID/EX and redirect to `actualNextPc`.

## Phase 3b: FPGA-Friendly `SyncReadMem` I-Cache & Write-Back D-Cache
- `ICache.scala` (`myrv/src/myrv/cache/ICache.scala`):
  - Data and tag arrays use Chisel `SyncReadMem` so FPGA synthesis infers Block RAMs (verified as `$mem_v2` in Yosys).
  - Supports streaming back-to-back hits (`cpu.reqReady` asserted during `sLookup` hit), delivering **1 instruction/cycle (0 stall)** on I-Cache hits.
  - Parameterized via `CacheConfig(sets, ways, lineBytes)` (`--cache none|dm|2way`).
- `DCache.scala` (`myrv/src/myrv/cache/DCache.scala`):
  - Write-Back + Write-Allocate policy with dirty-bit eviction FSM and LRU replacement (2-way).
  - Uncached MMIO pass-through for addresses `< 0x8000_0000` (e.g., UART at `0x1000_0000`).
  - Hardware `FENCE` flush FSM drains all dirty lines back to main memory cleanly before program exit or DMA handoff.

## Phase 4: Microarchitecture Tuning (Tournament BPU & 2-Stage Pipelined Multiplier)
- `Bpu.scala` upgraded with:
  - **Speculative GHR** updated in IF on conditional predictions and checkpoint-restored in EX on mispredictions.
  - **Tournament Predictor** (`--bp tournament`): 2-bit Choice PHT dynamically selecting between Local 2-bit BHT and Speculative GShare, plus 8-entry RAS.
- `MulPipe` + `DivUnit` (`MulDivUnit.scala`):
  - `MUL/MULH/MULHSU/MULHU` pipelined across `EX -> MEM` (zero `exStall`, FPGA DSP-friendly registered inputs; 1-cycle Mul-Use stall only if immediately dependent).
  - `DIV/DIVU/REM/REMU` remain in the 32-cycle iterative restoring divider.

## Phase 5: M-Mode Privileged Exceptions & CLINT Timer Interrupts
- M-mode CSRs (`CsrFile.scala`): `mstatus`, `mie`, `mtvec`, `mscratch`, `mepc`, `mcause`, `mtval`, `mip`.
- Precise synchronous exceptions (`ECALL`, `EBREAK`, Illegal Instruction) and `MRET` verified bit-for-bit against Spike (`sw/tests/priv/test_traps.S`).
- On-chip CLINT timer (`Clint.scala` at `0x0200_0000`, uncached MMIO bypassed by DCache) with `mtime`/`mtimecmp` driving preemptive Machine Timer Interrupts (`mcause = 0x80000007`, verified by `sw/apps/timer_irq`).

## Phase 6: 2-Wide Asymmetric In-Order Superscalar Core (`DualIssueCore.scala`)
- Selectable via `--width 2` (`CoreConfig.issueWidth = 2`), sharing the exact same `MyRvSocTop`, `ICache` (exposing 2 sequential instructions/cycle from each 128-bit `SyncReadMem` line!), `DCache`, `Clint`, and `Bpu`.
- `DualRegFile`: 4-read / 2-write register file with slot-1 write priority and WB→ID bypass.
- Asymmetric issue rules: Pipe 0 handles all RV32IM + Zicsr + Traps + Mem + Branch; Pipe 1 executes an independent pure-ALU instruction in parallel (with partial-issue skid buffer when slot 1 cannot co-issue).
- Dual-retire `CommitDebugIO` (`dbg0`, `dbg1`) logs both retired instructions per cycle for bit-for-bit Spike DiffTest, breaking **IPC > 1.0** on ILP-rich code!

## Phase 7: Synthesizable Standalone FPGA SoC Top (`MyRvFpgaTop.scala`)
- Wraps `MyRvSocTop(enableSimDebug = false)` with:
  - `OnChipBram.scala`: Dual-port `SyncReadMem` (16 KB BRAM) with `$readmemh` firmware initialization and hardware `tohost` PASS/FAIL LED monitor.
  - `UartTx.scala`: Real 8N1 hardware UART transmitter with 16-byte TX FIFO and configurable baud divider (`clockHz / baudRate`, e.g., 434 for 50 MHz @ 115200 baud).
  - 2-FF external reset synchronizer and heartbeat/PASS/FAIL board LEDs.
- Verified end-to-end via physical-pin 8N1 serial RX waveform decoding (`make test-fpga`) and Yosys synthesis (`make synth-fpga`).

## Phase 8a: 4-Entry Store Buffer with Store-to-Load Forwarding (`StoreBuffer.scala`)
- Sits between Core and `DCache` (`--sb on|off`):
  - **0-Stall Store Absorption**: Cacheable stores (`>= 0x8000_0000`) enqueue into the 4-entry FIFO in 0 stall cycles while draining asynchronously into `DCache`.
  - **Byte-Accurate Store-to-Load Forwarding**: Cacheable loads scan buffered stores oldest-to-newest; full-word matches forward in 0 stall cycles without touching `DCache`, non-conflicting loads bypass older buffered stores, and partial-byte overlaps drain cleanly first.
  - **Strict Ordering**: Uncached MMIO (`< 0x8000_0000`) and `FENCE` drain the Store Buffer completely before proceeding.

## Phase 8b: 2-Wide Out-of-Order Execution Core (`OooCore.scala`)
- Selectable via `--ooo` (`CoreConfig.enableOoo = true`), sharing `MyRvSocTop`, `StoreBuffer`, `ICache`, `DCache`, and `Clint`:
  - **Front-End**: 2-wide streaming fetch + **Dual-Slot Tournament BPU** (`Bpu(cfg, dualQuery = true)` predicting both `pc` and `pc+4`) + 8-entry Instruction Fetch Queue (IFQ).
  - **Rename & Dispatch**: 32-entry Register Alias Table (RAT) + 16-entry Data-in-ROB Reorder Buffer (ROB), dispatching up to 2 instructions/cycle with intra-pair RAW rename bypass.
  - **Out-of-Order Execution & 3-Port CDB**:
    - 6-entry ALU/Branch RS feeding `Alu0 + BranchUnit` (`CDB0`) and `Alu1` (`CDB1`) in parallel.
    - 2-entry MDU RS feeding 2-cycle `MUL` and flushable 32-cycle `DivUnit` (`CDB2`).
    - 4-entry Out-of-Order Load/Store Queue (LSQ) with byte-accurate store-to-load forwarding and in-order store commit at ROB head.
  - **Commit & Precise Recovery**: Up to 2 in-order commits/cycle to `DualRegFile` (`ALU+ALU`, `ALU+LOAD`, `LOAD+ALU`, `BR+ALU`), CSR commit wakeup broadcast, and 1-cycle precise ROB-head rollback for branch mispredicts, synchronous traps, `MRET`, and CLINT timer IRQs.

## Phase 9: Next-Line I-Cache Stream Prefetcher & 4 KB Cache (`ICache.scala`, `exp_ooo.py`)
- `ICache.scala` (`--prefetch on|off`):
  - Adds a 1-line **Next-Line Hardware Stream Buffer** that prefetches line `L + 1` in the background while the CPU executes from `SyncReadMem`.
  - Stream-buffer hit promotes the prefetched line into I-Cache in 1 cycle with zero backing-RAM miss; in-flight prefetch hits seamlessly merge into `sRefill`; unrelated misses cleanly drain any single in-flight word (`sDrainPf`).
- `--cache 4k` (`128 sets × 2 ways × 16 B` = 4 KB BRAM-friendly I$/D$), reducing CoreMark I-Cache misses by 69% and D-Cache misses by 92% under 10-cycle RAM (`3.133 CoreMark/MHz`, 2.12× over 2-Wide In-Order baseline).

## Phase 10: RV32A Atomics, Bidirectional UART & Preemptive RTOS (`AmoAlu.scala`, `sw/os/myrv_rtos/`)
- **RV32A (`AmoAlu.scala`)**: Full `LR.W`/`SC.W` reservation tracking + all 9 `AMO*.W` operations (`SWAP/ADD/XOR/AND/OR/MIN/MAX/MINU/MAXU`) in both `OooCore` (serializing ROB-head FSM + wakeup) and `MyRvCore`, verified bit-for-bit against Spike (`rv32ima_zicsr`).
- **Bidirectional NS16550 UART (`sim/sim_main.cpp`)**: Adds RX FIFO (`0x1000_0000` RBR + `0x1000_0005` LSR bit 0 DR) with `--uart-input` and `--interactive` live stdin console.
- **`MyRvRTOS` (`make rtos`, `make rtos-interactive`)**: 4-task preemptive multitasking kernel using CLINT Timer IRQ round-robin switching, `ECALL` cooperative yield, `LR/SC` spinlocks, `AMOADD` counters, and an interactive shell (`help`, `ps`, `stats`, `quit`).

## Phase 11: M/S/U Privilege Modes, Sv32 MMU & Virtual-Memory Multi-Process OS (`Sv32Mmu.scala`, `sw/os/myrv_vm_os/`)
- **M/S/U Privilege Architecture (`CsrFile.scala`, `OooCore.scala`)**:
  - Full M/S/U privilege levels (`priv = 3/1/0`), S-Mode CSRs (`sstatus`, `sie`, `stvec`, `scounteren`, `sscratch`, `sepc`, `scause`, `stval`, `sip`, `satp`), `medeleg`/`mideleg` delegation, `SRET`/`SFENCE.VMA`, and exact ROB-head privilege violation traps.
- **Sv32 MMU (`Sv32Mmu.scala`)**:
  - 0-cycle bypass in M-Mode or `satp.MODE == 0`.
  - 8-entry I-TLB + 8-entry D-TLB (ASID & Global aware) + shared 2-level hardware Page Table Walker (4 MiB superpages & 4 KiB pages) reading PTEs coherently through `StoreBuffer + DCache`.
  - Precise OoO Instruction/Load/Store Page Faults (`cause = 12/13/15`, exact `stval`) verified against Spike (`priv/test_sv32.S`).
- **`MyRvOS` (`make vm-os`)**: M-Mode mini-SBI + S-Mode kernel (`sscratch` stack swap) running two isolated U-Mode processes at identical virtual address `0x0040_0000` (ASID 1 & 2) with syscalls and hardware `SIGSEGV` fault isolation — all 61,303 retired OS instructions matched Spike bit-for-bit!
