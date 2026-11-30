# 02. Phase 1：RV32I 单周期 CPU 基线与裸机 C 运行环境

- **对应 Commit**：`ee09ed7`（`phase1: implement RV32I single-cycle CPU baseline with Spike DiffTest`）
- **核心文件**：`InstDefs.scala`、`Decoder.scala`、`ImmGen.scala`、`RegFile.scala`、`Alu.scala`、`BranchUnit.scala`、`Lsu.scala`、`MyRvCore.scala`、`sw/common/crt0.S`、`sw/common/link.ld`

---

## 一、核心原理知识

### 1. RISC-V RV32I 指令集的美学：高度规整的 6 种编码格式
RV32I 一共只有 **37 条基础整数指令**，全部定长 32 位，而且源寄存器 `rs1`（bits `19:15`）、`rs2`（bits `24:20`）和目标寄存器 `rd`（bits `11:7`）在所有格式中**位置完全固定**——这让硬件译码器面积极小、可以边译码边读寄存器堆！

| 格式 | 典型指令 | 立即数拼接特点 |
| :--- | :--- | :--- |
| **R-Type** | `ADD`, `SUB`, `AND`, `OR`, `XOR`, `SLT`, `SLL/SRL/SRA` | 无立即数，用 `funct7 + funct3` 区分运算 |
| **I-Type** | `ADDI`, `LW/LH/LB`, `JALR` | 12 位有符号立即数 `inst[31:20]` |
| **S-Type** | `SW/SH/SB` | 立即数拆成 `inst[31:25]` 与 `inst[11:7]`（为了不挤占 `rs2` 位置） |
| **B-Type** | `BEQ/BNE/BLT/BGE/BLTU/BGEU` | 13 位偶数偏移（最低位恒为 0，符号位仍在 `inst[31]`！） |
| **U-Type** | `LUI`, `AUIPC` | 高 20 位立即数 `inst[31:12] << 12` |
| **J-Type** | `JAL` | 21 位偶数跳转偏移（PC ±1 MiB 范围） |

> **为什么 B-Type 和 J-Type 的立即数位序看起来“乱七八糟”？**
> 这是 RISC-V 设计师刻意为硬件做的优化：把**符号位永远固定在 bit 31**，并且让大多数位在 I/S/B/J 四种格式里尽量复用同一根导线，极大减少 `ImmGen` 里的多路选择器！

### 2. 单周期 CPU 的五大执行阶段
在单周期处理器中，一条指令的整个生命周期压缩在 **1 个时钟周期** 内的组合逻辑链里完成：
```
[PC] ─► 取指(IMem) ─► 译码(Decoder) + 读寄存器(RegFile) + 立即数(ImmGen)
                         │
                         ▼
                  运算(Alu) / 分支判断(BranchUnit)
                         │
                         ▼
                  访存对齐(LsuAligner + DMem)
                         │
                         ▼
         时钟上升沿：同时更新 PC & 写回 RegFile(rd)！
```
- **优点**：逻辑直白、理想内存下 **IPC 恒为 1.000**、没有任何流水线冒险，是绝佳的 ISA 功能黄金基线。
- **缺点**：关键路径极长（要串行穿过 IMem → Decoder → RegFile → ALU → DMem → RegFile），导致最高主频很低。

### 3. 字节/半字访存对齐与符号扩展（LSU）
主存按 **32 位字（4 字节对齐）** 读写，但程序经常用 `LB/LBU/LH/LHU/SB/SH` 访问任意字节偏移 `addr[1:0]`：
- **Store（写入）**：根据 `addr[1:0]` 把 `rs2` 低 8 位或低 16 位左移到对应字节通道，并生成对应的 4-bit `wmask`（例如 `SB` 写偏移 2 时 `wmask = 4'b0100`）。
- **Load（读出）**：把总线读回的 32 位字右移 `addr[1:0] * 8` 位，再按 `isUnsigned` 做**零扩展（`LBU/LHU`）**或**符号扩展（`LB/LH`）**。

### 4. 裸机 C 程序是如何跑起来的？（`link.ld` + `crt0.S`）
没有操作系统时，GCC 编译出的 C 代码不会自动设置栈指针 `sp` 或清空全局变量（`.bss`）：
1. **链接脚本 `sw/common/link.ld`**：规定程序从 `0x8000_0000` 排布 `.text.init` → `.text` → `.rodata` → `.data` → `.tohost` → `.bss`，并在高地址定义 `__stack_top`。
2. **启动汇编 `sw/common/crt0.S`**：第一条指令 `_start` 位于 `0x8000_0000`，负责初始化 `sp`、把 `__bss_start..__bss_end` 清零、调用 `main()`，拿到返回值后写入 `tohost` 并 `fence` 退出。

---

## 二、MyRV-Gemini 项目实现详解

1. **`InstDefs.scala` & `Decoder.scala`**：
   - 使用 Chisel `ChiselEnum` 定义 `AluOp`、`ImmType`、`Op1Sel`、`Op2Sel`、`WbSrc`、`MemWidth`、`BrType`，杜绝魔法数字。
   - 用 Chisel `ListLookup(io.inst, default, table)` 生成真值表组合逻辑（综合工具会自动化简成极简逻辑门）。
2. **`RegFile.scala`**：
   - 32×32 位寄存器数组，`x0` 硬件写死返回 `0.U` 且忽略写入。
3. **`Alu.scala` & `BranchUnit.scala`**：
   - 特别注意 `SLT` vs `SLTU`（有符号 `.asSInt` vs 无符号比较）以及 `SRA`（算术右移必须转 `.asSInt` 保留符号位）vs `SRL`（逻辑右移），移位量取 `b(4, 0)` 低 5 位。
   - `JALR` 目标地址按 RISC-V 规范必须把最低位清零：`Cat(alu.io.out(31, 1), 0.U(1.W))`。
4. **`Lsu.scala` (`LsuAligner`)**：封装全部字节/半字对齐、写掩码和符号扩展逻辑（后面从 Phase 1 一直复用到 Phase 11 的乱序核！）。
5. **实测规模**：Yosys 综合仅 **8,373 个单元**（`RegFile` 5,260 + `Alu` 1,520），全部 RV32I 汇编测试及裸机 C 程序 `hello_c`（递归 `fib(20)=6765` + 冒泡排序 + 串口打印）100% 通过 Spike DiffTest！

---

## 三、动手实验与观察

```bash
git diff 28da8f7..ee09ed7 --stat

# 切到 Phase 1 跑完整 RV32I + 裸机 C 回归测试
git checkout ee09ed7
make test-rv32i
# 查看 hello_c 的反汇编，感受 C 代码如何变成 RV32I 汇编
riscv64-unknown-elf-objdump -d sw/build/apps/hello_c/hello_c.elf | head -n 60
git checkout main
```

- **GTKWave 观察重点**：在 `test_load_store.fst` 中同时拉出 `alu.io_out`（地址）、`lsu.io_busWmask`、`lsu.io_busWdata` 和 `lsu.io_loadData`，观察一条 `SB` 紧接 `LB`/`LBU` 时字节通道如何对齐和符号扩展。
- **思考题**：为什么 `LUI` 指令在 `Decoder.scala` 里需要专门的 `AluOp.COPY_B`（或 `Op1Sel.ZERO + ADD`）？如果用 `Op1Sel.RS1` 会发生什么？

---

下一章：[03_phase2a_five_stage_pipeline.md](03_phase2a_five_stage_pipeline.md) — 把单周期切分成经典的五级流水线！
