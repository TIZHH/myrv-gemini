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
