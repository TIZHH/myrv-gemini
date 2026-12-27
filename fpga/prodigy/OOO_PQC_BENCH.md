# Out-of-Order Core (`OooCore`) + Crypto-Agile PQC Accelerators Benchmark

Branch: `fpga/pqc-ooo-v1`  
Hardware Config: `OooCore` (2-Wide Out-of-Order + Sv32 MMU + Tournament BPU + 16 KB 2-Way I$/D$ + 4-entry StoreBuffer + Prefetcher) + `KeccakAccel` (6-mode Streaming Hardware Sampler @ `0x1001_0000`) + Universal 16-Slot `NttAccel` (`0x1002_0000`), `--mem-latency 1`.  
All outputs verified **100% bit-for-bit identical** to native x86 PQClean golden CRCs (`all_ok=1`, `rej_ok=1`).

## 1. Reproducible Build & Simulation Commands

```bash
mill myrv.run --sim --target-dir generated/sim_ooo \
  --ooo --bp tournament --cache 16k --sb on --prefetch on --keccak on --ntt on

verilator --cc --exe --build --trace-fst -j 0 \
  --Wno-UNUSED --Wno-UNDRIVEN --Wno-WIDTH \
  -Mdir build/obj_dir_ooo -o ../VMyRvSocTop_ooo \
  generated/sim_ooo/MyRvSocTop.sv sim/sim_main.cpp
```

## 2. ML-KEM (Kyber) on `OooCore`: Pure-SW vs HW-Keccak+Sampler+NTT

| Variant | Operation | OoO Pure-SW Cycles (IPC) | OoO HWKN Cycles (IPC) | HW Speedup (Cycles) | OoO HWKN @ 40 MHz | OoO HWKN @ 100 MHz | In-Order HWKN @ 100 MHz (Ref) |
|---|---|---:|---:|---:|---:|---:|---:|
| **ML-KEM-512** | KeyGen | `832,835` (1.04) | **`36,472`** (0.52) | **22.8×** | 0.912 ms | 0.365 ms | `39,294` (0.393 ms) |
| | Encaps | `925,519` (1.05) | **`41,093`** (0.54) | **22.5×** | 1.027 ms | 0.411 ms | `45,830` (0.458 ms) |
| | Decaps | `1,075,557` (1.07) | **`61,039`** (0.63) | **17.6×** | 1.526 ms | 0.610 ms | `71,336` (0.713 ms) |
| **ML-KEM-512** *(5-iter warm min)* | KG / Enc / Dec | — | **`32,398` / `40,171` / `60,152`** | — | 0.81 / 1.00 / 1.50 ms | **0.32 / 0.40 / 0.60 ms** | `34,452` / `44,928` / `70,578` |
| **ML-KEM-768** | KeyGen | `1,382,914` (1.04) | **`58,723`** (0.47) | **23.5×** | 1.468 ms | 0.587 ms | `61,966` (0.620 ms) |
| | Encaps | `1,583,189` (1.03) | **`64,389`** (0.48) | **24.6×** | 1.610 ms | 0.644 ms | `69,875` (0.699 ms) |
| | Decaps | `1,792,710` (1.03) | **`91,362`** (0.59) | **19.6×** | 2.284 ms | 0.914 ms | `104,537` (1.045 ms) |
| **ML-KEM-1024** | KeyGen | `2,153,264` (1.04) | **`86,423`** (0.44) | **24.9×** | 2.161 ms | 0.864 ms | `91,226` (0.912 ms) |
| | Encaps | `2,358,922` (1.04) | **`92,879`** (0.43) | **25.4×** | 2.322 ms | 0.929 ms | `97,885` (0.979 ms) |
| | Decaps | `2,615,373` (1.05) | **`126,636`** (0.55) | **20.7×** | 3.166 ms | 1.266 ms | `141,125` (1.411 ms) |

## 3. Key Architectural Observations

1. **MMIO Ordering Safety**: `OooCore` automatically marks non-cacheable MMIO addresses (`!addr[31]` -> `0x1001_xxxx` Keccak/Sampler, `0x1002_xxxx` NTT) as non-speculative ROB-head accesses, passing all 6 ML-KEM SW & HWKN benchmarks bit-exact with zero RTL bugs.
2. **OoO Cycle Advantage Shrinks After Hardware Offload**:
   - In **Pure-SW**, `OooCore` outperforms `DualIssueCore` (In-Order) by **~1.42×** in cycles (`833k` vs `1,179k` on ML-KEM-512 KeyGen) because heavy Keccak/NTT ALU loops have abundant ILP (IPC `1.04~1.07`).
   - With **HW-Keccak+Sampler+NTT**, `OooCore` only saves **5%–15%** cycles over `DualIssueCore` (`36.5k` vs `39.3k` KG; `61.0k` vs `71.3k` Dec), because the remaining cycles are dominated by in-order MMIO transfers and accelerator latency rather than pure ALU ILP.
3. **Wall-Clock Reality (40 MHz vs 100 MHz)**:
   - At current unpipelined OoO FPGA frequency (**40 MHz**), OoO+HWKN (`0.91 / 1.03 / 1.53 ms`) is still **2.1×–2.3× slower** in wall-clock time than our 100 MHz In-Order+HWKN (`0.39 / 0.46 / 0.71 ms`).
   - Only if OoO timing is closed near **≥90 MHz** will OoO+HWKN surpass In-Order+HWKN in real latency.
