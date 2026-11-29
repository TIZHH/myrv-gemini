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
