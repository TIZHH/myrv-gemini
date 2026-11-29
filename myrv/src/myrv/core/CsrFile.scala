package myrv.core

import chisel3._
import chisel3.util._

/**
  * Hardware Performance Monitoring Unit (PMU) event inputs.
  * All counters are synthesizable CSRs so real hardware metrics can be printed
  * directly over UART in both Verilator simulation and FPGA boards.
  */
class PmuEvents extends Bundle {
  val instRetire     = Bool()
  val branchExec     = Bool()
  val branchMispred  = Bool()
  val loadUseStall   = Bool()
  val mduStall       = Bool()
  val memStall       = Bool()
  val icacheMiss     = Bool()
  val dcacheMiss     = Bool()
}

/**
  * Minimal Zicsr + Synthesizable Hardware Performance Counters (PMU).
  *
  * CSR Map:
  *   0x340 mscratch
  *   0xB00 / 0xB80 mcycle / mcycleh     (mirrors at 0xC00 / 0xC80)
  *   0xB02 / 0xB82 minstret / minstreth (mirrors at 0xC02 / 0xC82)
  *   0xB03 mhpmcounter3 : executed branches & jumps
  *   0xB04 mhpmcounter4 : branch/jump mispredictions (flushes)
  *   0xB05 mhpmcounter5 : load-use hazard stall cycles
  *   0xB06 mhpmcounter6 : MDU (mul/div) stall cycles
  *   0xB07 mhpmcounter7 : memory / cache stall cycles
  *   0xB08 mhpmcounter8 : I-Cache misses
  *   0xB09 mhpmcounter9 : D-Cache misses
  */
class CsrFile extends Module {
  val io = IO(new Bundle {
    val valid = Input(Bool())
    val op    = Input(CsrOp())
    val addr  = Input(UInt(12.W))
    val wdata = Input(UInt(32.W))
    val wen   = Input(Bool()) // false for CSRRS/CSRRC with rs1/uimm == 0
    val rdata = Output(UInt(32.W))
    val pmu   = Input(new PmuEvents)
  })

  val mscratch = RegInit(0.U(32.W))
  val mcycle   = RegInit(0.U(64.W))
  val minstret = RegInit(0.U(64.W))

  val hpmBranch   = RegInit(0.U(32.W))
  val hpmMispred  = RegInit(0.U(32.W))
  val hpmLoadUse  = RegInit(0.U(32.W))
  val hpmMduStall = RegInit(0.U(32.W))
  val hpmMemStall = RegInit(0.U(32.W))
  val hpmICMiss   = RegInit(0.U(32.W))
  val hpmDCMiss   = RegInit(0.U(32.W))

  // Continuous hardware counter increments
  mcycle := mcycle + 1.U
  when(io.pmu.instRetire)    { minstret    := minstret + 1.U }
  when(io.pmu.branchExec)    { hpmBranch   := hpmBranch + 1.U }
  when(io.pmu.branchMispred) { hpmMispred  := hpmMispred + 1.U }
  when(io.pmu.loadUseStall)  { hpmLoadUse  := hpmLoadUse + 1.U }
  when(io.pmu.mduStall)      { hpmMduStall := hpmMduStall + 1.U }
  when(io.pmu.memStall)      { hpmMemStall := hpmMemStall + 1.U }
  when(io.pmu.icacheMiss)    { hpmICMiss   := hpmICMiss + 1.U }
  when(io.pmu.dcacheMiss)    { hpmDCMiss   := hpmDCMiss + 1.U }

  // Read mux
  val rval = MuxLookup(io.addr, 0.U(32.W))(
    Seq(
      "h340".U -> mscratch,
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
      "hF13".U -> "h20260001".U(32.W),
      "hF14".U -> 0.U(32.W)
    )
  )
  io.rdata := rval

  // Write logic (takes effect on CSRRW or non-zero CSRRS/CSRRC)
  val newVal = MuxLookup(io.op, rval)(
    Seq(
      CsrOp.RW -> io.wdata,
      CsrOp.RS -> (rval | io.wdata),
      CsrOp.RC -> (rval & (~io.wdata))
    )
  )

  when(io.valid && io.wen && (io.op =/= CsrOp.NONE)) {
    switch(io.addr) {
      is("h340".U) { mscratch := newVal }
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
