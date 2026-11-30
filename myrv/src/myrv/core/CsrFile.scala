package myrv.core

import chisel3._
import chisel3.util._

/**
  * Hardware Performance Monitoring Unit (PMU) event inputs.
  */
class PmuEvents extends Bundle {
  val instRetire     = Bool()
  val instRetire2    = Bool() // optional 2nd retired inst (Phase 6 dual-issue / Phase 8b OoO)
  val branchExec     = Bool()
  val branchMispred  = Bool()
  val loadUseStall   = Bool()
  val mduStall       = Bool()
  val memStall       = Bool()
  val icacheMiss     = Bool()
  val dcacheMiss     = Bool()
}

/**
  * Phase 11a: Zicsr + Full M/S/U Privileged CSRs + Trap Delegation + Hardware PMU.
  *
  * Privilege modes (priv): 3 = Machine (M), 1 = Supervisor (S), 0 = User (U).
  *
  * M-Mode CSRs: mstatus(0x300), medeleg(0x302), mideleg(0x303), mie(0x304),
  *              mtvec(0x305), mcounteren(0x306), mscratch(0x340), mepc(0x341),
  *              mcause(0x342), mtval(0x343), mip(0x344)
  * S-Mode CSRs: sstatus(0x100), sie(0x104), stvec(0x105), scounteren(0x106),
  *              sscratch(0x140), sepc(0x141), scause(0x142), stval(0x143),
  *              sip(0x144), satp(0x180)
  */
class CsrFile extends Module {
  val io = IO(new Bundle {
    val valid = Input(Bool())
    val op    = Input(CsrOp())
    val addr  = Input(UInt(12.W))
    val wdata = Input(UInt(32.W))
    val wen   = Input(Bool())
    val rdata = Output(UInt(32.W))

    // Trap, MRET & SRET control
    val trapTaken  = Input(Bool())
    val trapPc     = Input(UInt(32.W))
    val trapCause  = Input(UInt(32.W))
    val trapVal    = Input(UInt(32.W))
    val mretTaken  = Input(Bool())
    val sretTaken  = Input(Bool())
    val trapTarget = Output(UInt(32.W))
    val mretTarget = Output(UInt(32.W))
    val sretTarget = Output(UInt(32.W))

    // Privilege & MMU status outputs
    val privMode   = Output(UInt(2.W))
    val satp       = Output(UInt(32.W))
    val statusSum  = Output(Bool())
    val statusMxr  = Output(Bool())

    // Interrupt interface (from CLINT + delegated STIP)
    val timerIrq        = Input(Bool())
    val timerIrqPending = Output(Bool())
    val irqCause        = Output(UInt(32.W))

    // Hardware PMU events
    val pmu = Input(new PmuEvents)
  })

  // Current Privilege Mode: 3 = M-Mode, 1 = S-Mode, 0 = U-Mode
  val priv = RegInit(3.U(2.W))

  // M-Mode & Shared Status CSRs
  val mstatusSie  = RegInit(false.B)
  val mstatusMie  = RegInit(false.B)
  val mstatusSpie = RegInit(false.B)
  val mstatusMpie = RegInit(false.B)
  val mstatusSpp  = RegInit(false.B)
  val mstatusMpp  = RegInit(0.U(2.W))
  val mstatusSum  = RegInit(false.B)
  val mstatusMxr  = RegInit(false.B)

  val medeleg    = RegInit(0.U(32.W))
  val mideleg    = RegInit(0.U(32.W))
  val mieReg     = RegInit(0.U(32.W))
  val mtvec      = RegInit(0.U(32.W))
  val mcounteren = RegInit(0.U(32.W))
  val mscratch   = RegInit(0.U(32.W))
  val mepc       = RegInit(0.U(32.W))
  val mcause     = RegInit(0.U(32.W))
  val mtval      = RegInit(0.U(32.W))
  val mipSsip    = RegInit(false.B)
  val mipStip    = RegInit(false.B)

  // S-Mode Privileged CSRs
  val stvec      = RegInit(0.U(32.W))
  val scounteren = RegInit(0.U(32.W))
  val sscratch   = RegInit(0.U(32.W))
  val sepc       = RegInit(0.U(32.W))
  val scause     = RegInit(0.U(32.W))
  val stval      = RegInit(0.U(32.W))
  val satpReg    = RegInit(0.U(32.W))

  val mstatusVal = Cat(
    0.U(12.W),
    mstatusMxr,
    mstatusSum,
    0.U(5.W),
    mstatusMpp,
    0.U(2.W),
    mstatusSpp,
    mstatusMpie,
    0.U(1.W),
    mstatusSpie,
    0.U(1.W),
    mstatusMie,
    0.U(1.W),
    mstatusSie,
    0.U(1.W)
  )
  // sstatus exposes MXR[19], SUM[18], SPP[8], SPIE[5], SIE[1]
  val sstatusMask = "h000C0122".U(32.W)
  val sstatusVal  = mstatusVal & sstatusMask

  val mipVal = Cat(0.U(24.W), io.timerIrq, 0.U(1.W), mipStip, 0.U(3.W), mipSsip, 0.U(1.W))
  val sieMask = "h00000222".U(32.W)
  val sieVal  = mieReg & mideleg & sieMask
  val sipVal  = mipVal & mideleg & sieMask

  // Interrupt eligibility (RISC-V Priv Spec):
  //   - M-Mode IRQs globally enabled if (priv < M) || mstatus.MIE
  //   - S-Mode IRQs globally enabled if (priv == U) || (priv == S && mstatus.SIE)
  val mTimerPending = ((priv < 3.U) || mstatusMie) && mieReg(7) && io.timerIrq
  val sTimerPending = ((priv === 0.U) || ((priv === 1.U) && mstatusSie)) && mieReg(5) && mipStip && mideleg(5)
  val sSoftPending  = ((priv === 0.U) || ((priv === 1.U) && mstatusSie)) && mieReg(1) && mipSsip && mideleg(1)

  io.timerIrqPending := mTimerPending || sTimerPending || sSoftPending
  io.irqCause        := Mux(mTimerPending, "h80000007".U(32.W), Mux(sTimerPending, "h80000005".U(32.W), "h80000001".U(32.W)))

  // Trap delegation decision (M -> S when priv <= S and corresponding delegation bit is set)
  val trapIsIrq   = io.trapCause(31)
  val trapCode    = io.trapCause(4, 0)
  val delegateToS = (priv <= 1.U) && Mux(trapIsIrq, mideleg(trapCode), medeleg(trapCode))

  io.trapTarget := Mux(delegateToS, Cat(stvec(31, 2), 0.U(2.W)), Cat(mtvec(31, 2), 0.U(2.W)))
  io.mretTarget := Cat(mepc(31, 2), 0.U(2.W))
  io.sretTarget := Cat(sepc(31, 2), 0.U(2.W))
  io.privMode   := priv
  io.satp       := satpReg
  io.statusSum  := mstatusSum
  io.statusMxr  := mstatusMxr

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
      // S-Mode CSRs
      "h100".U -> sstatusVal,
      "h104".U -> sieVal,
      "h105".U -> stvec,
      "h106".U -> scounteren,
      "h140".U -> sscratch,
      "h141".U -> sepc,
      "h142".U -> scause,
      "h143".U -> stval,
      "h144".U -> sipVal,
      "h180".U -> satpReg,
      // M-Mode CSRs
      "h300".U -> mstatusVal,
      "h302".U -> medeleg,
      "h303".U -> mideleg,
      "h304".U -> mieReg,
      "h305".U -> mtvec,
      "h306".U -> mcounteren,
      "h340".U -> mscratch,
      "h341".U -> mepc,
      "h342".U -> mcause,
      "h343".U -> mtval,
      "h344".U -> mipVal,
      // Counters & IDs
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
      "hF13".U -> "h20260011".U(32.W),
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

  // Trap / MRET / SRET transitions take priority over normal CSR writes
  when(io.trapTaken) {
    when(delegateToS) {
      sepc        := Cat(io.trapPc(31, 2), 0.U(2.W))
      scause      := io.trapCause
      stval       := io.trapVal
      mstatusSpie := mstatusSie
      mstatusSie  := false.B
      mstatusSpp  := priv(0)
      priv        := 1.U(2.W)
    }.otherwise {
      mepc        := Cat(io.trapPc(31, 2), 0.U(2.W))
      mcause      := io.trapCause
      mtval       := io.trapVal
      mstatusMpie := mstatusMie
      mstatusMie  := false.B
      mstatusMpp  := priv
      priv        := 3.U(2.W)
    }
  }.elsewhen(io.mretTaken) {
    priv        := mstatusMpp
    mstatusMie  := mstatusMpie
    mstatusMpie := true.B
    mstatusMpp  := 0.U(2.W)
  }.elsewhen(io.sretTaken) {
    priv        := Cat(0.U(1.W), mstatusSpp)
    mstatusSie  := mstatusSpie
    mstatusSpie := true.B
    mstatusSpp  := false.B
  }.elsewhen(io.valid && io.wen && (io.op =/= CsrOp.NONE)) {
    switch(io.addr) {
      // S-Mode CSRs
      is("h100".U) {
        mstatusSie  := newVal(1)
        mstatusSpie := newVal(5)
        mstatusSpp  := newVal(8)
        mstatusSum  := newVal(18)
        mstatusMxr  := newVal(19)
      }
      is("h104".U) {
        val m = mideleg & sieMask
        mieReg := (mieReg & (~m)) | (newVal & m)
      }
      is("h105".U) { stvec := Cat(newVal(31, 2), 0.U(2.W)) }
      is("h106".U) { scounteren := newVal }
      is("h140".U) { sscratch := newVal }
      is("h141".U) { sepc := Cat(newVal(31, 2), 0.U(2.W)) }
      is("h142".U) { scause := newVal }
      is("h143".U) { stval := newVal }
      is("h144".U) {
        when(mideleg(1)) { mipSsip := newVal(1) }
      }
      is("h180".U) { satpReg := newVal }

      // M-Mode CSRs
      is("h300".U) {
        mstatusSie  := newVal(1)
        mstatusMie  := newVal(3)
        mstatusSpie := newVal(5)
        mstatusMpie := newVal(7)
        mstatusSpp  := newVal(8)
        when(newVal(12, 11) =/= 2.U) { mstatusMpp := newVal(12, 11) }
        mstatusSum  := newVal(18)
        mstatusMxr  := newVal(19)
      }
      is("h302".U) { medeleg := newVal & "h0000B1FF".U(32.W) }
      is("h303".U) { mideleg := newVal & "h00000222".U(32.W) }
      is("h304".U) { mieReg := newVal & "h00000AAA".U(32.W) }
      is("h305".U) { mtvec := Cat(newVal(31, 2), 0.U(2.W)) }
      is("h306".U) { mcounteren := newVal }
      is("h340".U) { mscratch := newVal }
      is("h341".U) { mepc := Cat(newVal(31, 2), 0.U(2.W)) }
      is("h342".U) { mcause := newVal }
      is("h343".U) { mtval := newVal }
      is("h344".U) {
        mipSsip := newVal(1)
        mipStip := newVal(5)
      }

      // Counters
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
