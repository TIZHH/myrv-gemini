# 08. Phase 5：M-Mode 精确异常与 CLINT 硬件定时中断

- **对应 Commit**：`6bf6c76`（`phase5: add M-mode precise exceptions (ECALL/EBREAK/Illegal/MRET) & CLINT timer IRQ`）
- **核心文件**：`myrv/src/myrv/core/CsrFile.scala`、`myrv/src/myrv/soc/Clint.scala`、`sw/tests/priv/test_traps.S`、`sw/apps/timer_irq/main.c`

---

## 一、核心原理知识

### 1. 什么是“精确异常（Precise Exception）”？
流水线里同时飞着 5 条指令。假如处于 EX 级的第 3 条指令触发了异常（或来了外部时钟中断），处理器必须保证**看起来就像顺序执行一样干净**：
- 比它**更老**的指令（MEM、WB 级）：必须**全部正常执行完毕并提交**！
- **当前触发异常的指令**及比它**更年轻**的指令（IF、ID 级）：必须**全部作废冲刷**，绝不能修改任何寄存器或内存！
- 把当前指令的 PC 记入 `mepc`，跳到异常处理入口 `mtvec`；处理完后执行 `MRET` 返回 `mepc` 无缝续跑！

### 2. RISC-V M-Mode 核心特权 CSR 协作流程
| CSR（地址） | 作用 | 进入 Trap 时硬件自动做什么 | 执行 `MRET` 时硬件自动做什么 |
| :--- | :--- | :--- | :--- |
| **`mtvec`** (`0x305`) | 异常向量入口基址 | `PC := mtvec` | 不变 |
| **`mepc`** (`0x341`) | 保存被中断/异常指令的 PC | `mepc := trapPc` | `PC := mepc` |
| **`mcause`** (`0x342`) | 原因码（最高位 `1`=中断，`0`=同步异常） | 写入原因（如 `11`=M-ECALL，`3`=EBREAK，`2`=非法指令，`0x80000007`=时钟中断） | 不变 |
| **`mtval`** (`0x343`) | 附加信息（非法指令字 / 断点 PC / 缺页地址） | 写入 `trapVal` | 不变 |
| **`mstatus`** (`0x300`) | 全局状态（`MIE[3]`、`MPIE[7]`、`MPP[12:11]`） | `MPIE := MIE; MIE := 0; MPP := priv`（自动关中断防嵌套重入！） | `MIE := MPIE; MPIE := 1; MPP := 0`（恢复中断使能！） |
| **`mie` / `mip`** (`0x304`/`0x344`) | 中断使能 / 中断挂起标志 | `MTIE[7]` 与 `MTIP[7]` 同为 1 且 `MIE=1` 时触发时钟中断 | 不变 |

### 3. CLINT（Core-Local Interruptor）硬件定时器
RISC-V 标准把定时器做成一个 MMIO 外设（基址 `0x0200_0000`，必须走**非缓存直通**！）：
- `mtime`（`0x0200_BFF8`，64 位）：每个时钟周期自动加 1。
- `mtimecmp`（`0x0200_4000`，64 位）：软件写入下一次闹钟时刻。
- **硬件比较器**：只要 `mtime >= mtimecmp`，CLINT 就持续拉高 `timerIrq` 连到 CPU 的 `mip.MTIP`；软件在中断服务程序里把 `mtimecmp` 往后拨大（`mtime + interval`），`timerIrq` 自动拉低清中断！

---

## 二、MyRV-Gemini 项目实现详解

1. **`Clint.scala` & `MyRvSocTop.scala`**：
   - 在 `MyRvSocTop` 底层数据总线上做地址译码：`addr(31, 16) === 0x0200` 路由到片上 `Clint`，其余走外部主存/UART，且 `DCache` 因 `addr < 0x8000_0000` 自动对 CLINT 走非缓存旁路！
   - 复位时 `mtimecmp` 初始化为 `0xFFFF_FFFF_FFFF_FFFF`（全 1），避免复位瞬间误触发中断。
2. **EX 级精确中断注入（`MyRvCore.scala`）**：
   - 当 `csrFile.io.timerIrqPending && idEx.valid` 时，把处于 EX 级的指令直接劫持为异步时钟中断：冲刷当前指令（不进 EX/MEM）、保存它的 `idEx.pc` 到 `mepc`、冲刷 IF/ID 并跳往 `mtvec`；同时 MEM 和 WB 级的更老指令不受影响继续完成！
3. **验证闭环**：
   - `sw/tests/priv/test_traps.S`：测试 `ECALL`、`EBREAK`、非法指令 `0xFFFFFFFF` 及连续嵌套 `MRET`，100% 通过 **Spike DiffTest**！
   - `sw/apps/timer_irq/main.c`：前台死循环做运算，后台每 1,500 拍被 CLINT 硬件定时器强制抢占 1 次，连续 5 次精准保存恢复全部寄存器并打印时间戳！

---

## 三、动手实验与观察

```bash
git diff 17f00fd..6bf6c76 -- myrv/src/

git checkout 6bf6c76
make test
python3 scripts/run_tests.py --suite priv --march rv32im_zicsr --trace
gtkwave sw/build/priv/test_traps/test_traps.fst
git checkout main
```

- **GTKWave 观察重点**：在 `test_traps.fst` 里观察 `csrFile.io_trapTaken`、`csrFile.mepc`、`csrFile.mcause`、`csrFile.mstatusMie`、`csrFile.mstatusMpie` 与 `exRedirectPc`，看 `ECALL` 触发时 `mstatus.MIE` 清零、`MRET` 时跳回 `mepc` 且 `MPIE` 恢复为 1！
- **思考题**：在 `test_traps.S` 的异常处理函数里，为什么 `ECALL` 返回前软件必须手动写 `mepc = mepc + 4`，而 `timer_irq` 的时钟中断处理函数里绝对**不能**写 `mepc = mepc + 4`？

---

下一章：[09_phase6_dual_issue_superscalar.md](09_phase6_dual_issue_superscalar.md) — 打破 IPC=1.0 天花板：2-Wide 顺序超标量处理器！
