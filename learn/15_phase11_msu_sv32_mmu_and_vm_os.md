# 15. Phase 11a / 11b / 11c：M/S/U 三特权级、Sv32 MMU 与虚拟内存多进程 OS

- **对应 Commit**：
  - `6a17ab0`（`phase11a: M/S/U privilege modes, S-mode CSRs, trap delegation & SRET/SFENCE.VMA`）
  - `399711f`（`phase11b: implement Sv32 MMU (I/D-TLB + 2-level hardware PTW + Page Faults)`）
  - `8e11f68`（`phase11c: MyRvOS virtual-memory multi-process OS (M-SBI + S-Kernel + isolated U-Mode)`）
- **核心文件**：`CsrFile.scala`、`myrv/src/myrv/mmu/Sv32Mmu.scala`、`OooCore.scala`、`MyRvSocTop.scala`、`sw/tests/priv/test_priv_msu.S`、`sw/tests/priv/test_sv32.S`、`sw/os/myrv_vm_os/boot.S`、`sw/os/myrv_vm_os/kernel.c`

---

## 一、核心原理知识

`MyRvRTOS` 的 4 个任务虽然能并发运行，但它们全都运行在最高权限的 M-Mode 且共享同一片物理内存——任何一个任务写错指针，就能直接把整个内核踩死！
现代操作系统（Linux / xv6 / macOS / Windows）靠 CPU 硬件提供的**两大铁律**彻底解决安全与隔离问题：

### 1. 铁律一：M / S / U 三特权级与异常委托
| 特权级 | 编码 (`priv`) | 角色 | 权限边界 |
| :--- | :---: | :--- | :--- |
| **M-Mode（机器态）** | `3` (`2'b11`) | 固件 / OpenSBI | 最高权限，复位默认状态，不经过 MMU 地址翻译 |
| **S-Mode（监管态）** | `1` (`2'b01`) | 操作系统内核 | 管理页表（`satp`）、调度进程、处理系统调用与缺页 |
| **U-Mode（用户态）** | `0` (`2'b00`) | 用户进程 | 不能读写 M/S CSR、不能执行 `MRET`/`SRET`/`SFENCE.VMA`、不能访问 `U=0` 的内核内存，只能靠 `ECALL` 请求内核服务！ |

- **异常委托（`medeleg` / `mideleg`）**：默认所有异常都陷进 M-Mode。M-Mode 固件通过写 `medeleg` 把用户态 `ECALL`（cause 8）、非法指令（cause 2）和缺页异常（cause 12/13/15）**直接委托给 S-Mode**（硬件直接更新 `sepc`/`scause`/`stval` 并跳 `stvec`），大幅缩短系统调用开销！
- **`sscratch` 用户/内核栈原子交换**：用户进程进 S-Mode 陷阱时，用户 `sp` 不可信（甚至可能是非法地址）！所以 S-Mode 入口第一条指令必须是 **`csrrw sp, sscratch, sp`**——瞬间把用户 `sp` 换进 `sscratch`，同时拿到安全的内核栈顶（真 Linux 与 xv6-riscv 的标准写法！）。

### 2. 铁律二：Sv32 两级页表虚拟内存（MMU + TLB + 硬件 PTW）
开启 `satp.MODE = 1` 且处于 S/U-Mode 时，CPU 发出的所有取指和访存地址都是**虚拟地址（VA）**，必须由 **Sv32 MMU** 翻译成**物理地址（PA）**：

```
32-bit Virtual Address (VA):
┌──────────────┬──────────────┬────────────────┐
│  VPN[1] (10) │  VPN[0] (10) │ PageOffset (12)│
└──────┬───────┴──────┬───────┴────────┬───────┘
       │              │                │
       ▼              │                │
 [satp.PPN << 12] + VPN[1]*4           │
       │  (查 L1 页表项 PTE1)          │
       ├── 若 R=1 或 X=1：4 MiB 大页！直接拼 PA = {PTE1.PPN[1], VPN[0], Offset}
       └── 若 R=0 且 X=0：非叶指针！    │
                      ▼                │
              [PTE1.PPN << 12] + VPN[0]*4
                      │  (查 L0 页表项 PTE0)
                      ▼                ▼
               PA = { PTE0.PPN (20) , PageOffset (12) }
```

- **TLB（Translation Lookaside Buffer）与 ASID**：每次访存都走两次内存查页表太慢了！我们在 MMU 内放置 **8 项全相联 I-TLB + 8 项全相联 D-TLB** 缓存热点映射，并记录 9-bit **ASID（进程地址空间 ID）** 与 **G（全局共享位）**；当软件修改页表后执行 **`SFENCE.VMA`** 刷新 TLB。
- **权限位检查（PTE bits `[7:0]` = `D A G U X W R V`）**：
  - `V=0` 或非法组合 `W=1, R=0` → 缺页！
  - U-Mode 访问 `U=0` 页（如内核代码/UART），或 S-Mode 访问 `U=1` 页（且 `sstatus.SUM=0`）→ 缺页！
  - 写只读页（`W=0`）、执行不可执行页（`X=0`）、或 `A=0` / 写时 `D=0` → 缺页！
  - 触发精确的 **取指缺页（`cause = 12`）**、**读缺页（`cause = 13`）** 或 **写/AMO 缺页（`cause = 15`）**，并把出错的虚拟地址写入 `stval`！

---

## 二、MyRV-Gemini 项目实现详解

### 1. 绝妙的系统拓扑：为什么把 `Sv32Mmu` 放在 Core 与 `ICache / StoreBuffer+DCache` 之间？
```
  OooCore (虚拟地址 VA) ──► Sv32Mmu (I-TLB / D-TLB / PTW) ──► ICache & StoreBuffer -> DCache (纯物理地址 PA!)
                                       ▲                                    │
                                       └────── 硬件 PTW 直接通过 D$ 读 PTE! ─┘
```
这一架构设计一举带来 **三大工程红利**：
1. **PIPT 物理缓存，零别名冲突**：`ICache`、`StoreBuffer`、`DCache` 全工作在物理地址上，切换进程 `satp` 时**无需冲刷 Cache**，且 MMIO 地址翻译后仍自然保持 `< 0x8000_0000` 走非缓存旁路！
2. **页表天然一致**：硬件 PTW 通过 `StoreBuffer + DCache` 读取页表项，OS 刚用 `sw` 写好的新 PTE **立刻对 PTW 可见**！
3. **M-Mode 零开销直通**：`!translateEn` 时 0 周期旁路，对 CoreMark 和所有 M-Mode 基准 **0 拍性能损失**！

### 2. 乱序核与 MMU 结合的三大精妙细节
1. **2-Wide 取指跨页保护**：当 2-Wide 取指正好落在 4 KiB 页的最后一个字（`pc[11:2] == 0x3FF`）时，`pc+4` 跨入了下一页——`OooCore` 直接将 `ifSlot1Avail` 屏蔽为 0，绝不跨页误取！
2. **错误路径投机安全**：如果乱序核投机取指或投机 Load 踩到了未映射的虚拟页，MMU 返回的 `imemFault`/`dmemFault` 只是给对应 ROB 条目标记 `isTrap = true`，**只有该指令真的爬到 ROB 队头才触发精确缺页**；若是错误路径则随 `robFlush` 悄无声息销毁！同时在 PTW 步行途中遇到 `SFENCE.VMA` 或特权级切换时，通过 `ptwAbort` 安全丢弃过期 PTE。
3. **写回式 D-Cache 与 I-Cache 的真实一致性教训（Phase 11b 实录！）**：
   当 OS 内核用 `sw` 把用户进程代码复制到物理页 `page_code_phys` 后，新代码还“脏”在 Write-Back `DCache` 里没落回主存！如果直接 `sret` 让 `ICache` 去取指，就会取到主存里的全 `0` 触发非法指令！**必须在复制代码后执行 `fence` 把脏行刷回主存**——这正是真实 RISC-V 操作系统加载器里 `fence` / `fence.i` 存在的根本原因！

### 3. `MyRvOS`（`sw/os/myrv_vm_os/`）：全链路 61,303 条指令过 Spike DiffTest！
- **M-Mode Mini-SBI** 配置 `medeleg` 后 `mret` 进入 **S-Mode 内核**。
- **S-Mode 内核** 为 `proc_a (PID 1, ASID 1)` 和 `proc_b (PID 2, ASID 2)` 构造两套完全独立的 Sv32 两级页表，映射内核和 UART 为 `U=0`（用户不可触碰），并把两进程各自的私有代码页/数据页都映射到**一模一样的虚拟地址 `0x0040_0000` / `0x0040_1000`**！
- 运行实况：
  - `proc_a` 往 `VA 0x0040_1000` 写入 `0xaaaa1111` 后 `SYS_YIELD` 让权；
  - `proc_b` 切换 `satp`（ASID 2）后往**同一个 `VA 0x0040_1000`** 写入 `0xbbbb2222` 再让权；
  - `proc_a` 切回后读 `VA 0x0040_1000`，依然稳稳读出 **`0xaaaa1111`**（地址空间彻底隔离！）；
  - 接着 `proc_b` 故意试图偷读内核地址 `0x8000_0000` → 硬件 MMU 瞬间拉响 **Load Page Fault (`scause=13, stval=0x80000000, sepc=0x00400028`)** → S-Mode 内核捕获并打印 `SIGSEGV: killed PID 2`，保住内核与 `proc_a` 平安收尾！
- **Yosys 综合**：`Sv32Mmu` 仅 **`9,945` 单元**，全功能 OS 旗舰 SoC 总计 **`197,960` 单元**，100% 可综合！

---

## 三、动手实验与观察

```bash
# 1. 运行全套 14 项测试（含 test_priv_msu 与 test_sv32，全部过 Spike DiffTest！）
make test CHISEL_ARGS="--ooo --bp tournament --cache 4k --sb on --prefetch on" MEM_LATENCY=10

# 2. 启动虚拟内存多进程操作系统 MyRvOS！
make vm-os CHISEL_ARGS="--ooo --bp tournament --cache 4k --sb on --prefetch on" MEM_LATENCY=10

# 3. 导出 test_sv32 波形，亲眼看硬件页表遍历器 PTW 自动查两级页表填进 TLB！
python3 scripts/run_tests.py --suite priv --march rv32ima_zicsr --mem-latency 10 --trace
gtkwave sw/build/priv/test_sv32/test_sv32.fst
```

- **GTKWave 观察重点**：在 `test_sv32.fst` 里拉出 `core.curPriv`、`mmu.translateEn`、`mmu.ptwState`、`mmu.ptwVa`、`mmu.itlbHit`、`mmu.dtlbHit`、`mmu.imemFaultResp`、`mmu.dmemFaultResp` 和 `core.csrFile.scause`/`stval`，完整追踪一条用户虚拟地址 `0x0040_2000` 如何历经 `pL1Req -> pL1Wait -> pL0Req -> pL0Wait` 填入 I-TLB，以及越权访问 `0x8000_0000` 如何精准触发 `scause = 13`！
- **终极思考题**：在 `MyRvOS` 里，现在每次切进程我们都写了 `csrw satp, ...; sfence.vma`。既然我们的 `Sv32Mmu` 已经实现了 **9-bit ASID 硬件标签**，并且 `proc_a` 用 `ASID=1`、`proc_b` 用 `ASID=2`，如果把进程切换时的 `sfence.vma` 去掉，两个进程能否在不清空对方 TLB 的情况下更快地切换？（你可以亲自删掉那一行 `sfence.vma` 跑一次 `make vm-os` 和 Spike DiffTest 验证！）

---

🎉 **恭喜你走完全部 16 篇教程！** 从 110 单元的空壳到 19.8 万单元的 **2-Wide 乱序执行 + Sv32 MMU + 缓存层次 + 操作系统** 全栈处理器，你已经完整掌握了现代计算机体系结构的核心脉络。接下来无论是去读 BOOM / 香山源码，还是挑战 PRF 物理寄存器堆、非阻塞 MSHR、双核 MESI 一致性或移植官方 FreeRTOS，你都已经拥有了坚实的底气！
