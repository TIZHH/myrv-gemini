package myrv.core

import chisel3._
import chisel3.util._

/**
  * Hardware Performance Monitoring Unit (PMU) event inputs.
  */
class PmuEvents extends Bundle {
  val instRetire     = Bool()
  val instRetire2    = Bool() // optional 2nd retired inst (Phase 6 dual-issue)
  val branchExec     = Bool()
  val branchMispred  = Bool()
  val loadUseStall   = Bool()
  val mduStall       = Bool()
  val memStall       = Bool()
  val icacheMiss     = Bool()
  val dcacheMiss     = Bool()
}

/**
  * Phase 5: Zicsr + M-Mode Privileged Trap CSRs + Hardware PMU.
  *
  * M-Mode Privileged CSRs (aligned with RISC-V Priv Spec & Spike):
  *   0x300 mstatus  (MIE[3], MPIE[7], MPP[12:11])
  *   0x304 mie      (MSIE[3], MTIE[7], MEIE[11])
  *   0x305 mtvec    (Direct mode trap vector base)
  *   0x340 mscratch
  *   0x341 mepc
  *   0x342 mcause
  *   0x343 mtval
  *   0x344 mip      (MTIP[7] wired live from CLINT timerIrq)
  */
class CsrFile extends Module {
  val io = IO(new Bundle {
    val valid = Input(Bool())
    val op    = Input(CsrOp())
    val addr  = Input(UInt(12.W))
    val wdata = Input(UInt(32.W))
    val wen   = Input(Bool())
    val rdata = Output(UInt(32.W))

    // Trap & MRET control
    val trapTaken  = Input(Bool())
    val trapPc     = Input(UInt(32.W))
    val trapCause  = Input(UInt(32.W))
    val trapVal    = Input(UInt(32.W))
    val mretTaken  = Input(Bool())
    val trapTarget = Output(UInt(32.W))
    val mretTarget = Output(UInt(32.W))

    // Interrupt interface (from CLINT)
    val timerIrq        = Input(Bool())
    val timerIrqPending = Output(Bool())

    // Hardware PMU events
    val pmu = Input(new PmuEvents)
  })

  // M-Mode Privileged CSRs
  val mstatusMie  = RegInit(false.B)
  val mstatusMpie = RegInit(false.B)
  val mstatusMpp  = RegInit(0.U(2.W))
  val mieReg      = RegInit(0.U(32.W))
  val mtvec       = RegInit(0.U(32.W))
  val mscratch    = RegInit(0.U(32.W))
  val mepc        = RegInit(0.U(32.W))
  val mcause      = RegInit(0.U(32.W))
  val mtval       = RegInit(0.U(32.W))

  val mstatusVal = Cat(0.U(19.W), mstatusMpp, 0.U(3.W), mstatusMpie, 0.U(3.W), mstatusMie, 0.U(3.W))
  val mipVal     = Cat(0.U(24.W), io.timerIrq, 0.U(7.W))

  io.trapTarget      := Cat(mtvec(31, 2), 0.U(2.W))
  io.mretTarget      := Cat(mepc(31, 2), 0.U(2.W))
  io.timerIrqPending := mstatusMie && mieReg(7) && io.timerIrq

  // Performance Counters
  val mcycle      = RegInit(0.U(64.W))
  val minstret    = RegInit(0.U(64.W))
  val hpmBranch   = RegInit(0.U(32.W))
  val hpmMispred  = RegInit(0.U(32.W))
  val hpmLoadUse  = RegInit(0.U(32.W))
  val hpmMduStall = RegInit(0.U(32.W))
  val hpmMemStall = RegInit(0.U(32.W))
  val hpmICMiss   = RegInit(0.U(32.W))
  val hpmDCMiss   = RegInit(0.U(32.W))

  mcycle := mcycle + 1.U
  val retireInc = io.pmu.instRetire.asUInt +& io.pmu.instRetire2.asUInt
  when(retireInc =/= 0.U)    { minstret    := minstret + retireInc }
  when(io.pmu.branchExec)    { hpmBranch   := hpmBranch + 1.U }
  when(io.pmu.branchMispred) { hpmMispred  := hpmMispred + 1.U }
  when(io.pmu.loadUseStall)  { hpmLoadUse  := hpmLoadUse + 1.U }
  when(io.pmu.mduStall)      { hpmMduStall := hpmMduStall + 1.U }
  when(io.pmu.memStall)      { hpmMemStall := hpmMemStall + 1.U }
  when(io.pmu.icacheMiss)    { hpmICMiss   := hpmICMiss + 1.U }
  when(io.pmu.dcacheMiss)    { hpmDCMiss   := hpmDCMiss + 1.U }

  // CSR Read Mux
  val rval = MuxLookup(io.addr, 0.U(32.W))(
    Seq(
      "h300".U -> mstatusVal,
      "h304".U -> mieReg,
      "h305".U -> mtvec,
      "h340".U -> mscratch,
      "h341".U -> mepc,
      "h342".U -> mcause,
      "h343".U -> mtval,
      "h344".U -> mipVal,
      "hB00".U -> mcycle(31, 0),
      "hB80".U -> mcycle(63, 32),
      "hC00".U -> mcycle(31, 0),
      "hC80".U -> mcycle(63, 32),
      "hB02".U -> minstret(31, 0),
      "hB82".U -> minstret(63, 32),
      "hC02".U -> minstret(31, 0),
      "hC82".U -> minstret(63, 32),
      "hB03".U -> hpmBranch,
      "hB04".U -> hpmMispred,
      "hB05".U -> hpmLoadUse,
      "hB06".U -> hpmMduStall,
      "hB07".U -> hpmMemStall,
      "hB08".U -> hpmICMiss,
      "hB09".U -> hpmDCMiss,
      "hF11".U -> 0.U(32.W),
      "hF12".U -> 0.U(32.W),
      "hF13".U -> "h20260005".U(32.W),
      "hF14".U -> 0.U(32.W)
    )
  )
  io.rdata := rval

  val newVal = MuxLookup(io.op, rval)(
    Seq(
      CsrOp.RW -> io.wdata,
      CsrOp.RS -> (rval | io.wdata),
      CsrOp.RC -> (rval & (~io.wdata))
    )
  )

  // Trap / MRET state transitions have priority over normal CSR writes
  when(io.trapTaken) {
    mepc        := Cat(io.trapPc(31, 2), 0.U(2.W))
    mcause      := io.trapCause
    mtval       := io.trapVal
    mstatusMpie := mstatusMie
    mstatusMie  := false.B
    mstatusMpp  := 3.U(2.W)
  }.elsewhen(io.mretTaken) {
    mstatusMie  := mstatusMpie
    mstatusMpie := true.B
    mstatusMpp  := 0.U(2.W)
  }.elsewhen(io.valid && io.wen && (io.op =/= CsrOp.NONE)) {
    switch(io.addr) {
      is("h300".U) {
        mstatusMie  := newVal(3)
        mstatusMpie := newVal(7)
        mstatusMpp  := newVal(12, 11)
      }
      is("h304".U) { mieReg := newVal & "h00000888".U(32.W) }
      is("h305".U) { mtvec := Cat(newVal(31, 2), 0.U(2.W)) }
      is("h340".U) { mscratch := newVal }
      is("h341".U) { mepc := Cat(newVal(31, 2), 0.U(2.W)) }
      is("h342".U) { mcause := newVal }
      is("h343".U) { mtval := newVal }
      is("hB00".U) { mcycle := Cat(mcycle(63, 32), newVal) }
      is("hB80".U) { mcycle := Cat(newVal, mcycle(31, 0)) }
      is("hB02".U) { minstret := Cat(minstret(63, 32), newVal) }
      is("hB82".U) { minstret := Cat(newVal, minstret(31, 0)) }
      is("hB03".U) { hpmBranch := newVal }
      is("hB04".U) { hpmMispred := newVal }
      is("hB05".U) { hpmLoadUse := newVal }
      is("hB06".U) { hpmMduStall := newVal }
      is("hB07".U) { hpmMemStall := newVal }
      is("hB08".U) { hpmICMiss := newVal }
      is("hB09".U) { hpmDCMiss := newVal }
    }
  }
}
