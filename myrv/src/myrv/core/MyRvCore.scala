package myrv.core

import chisel3._
import chisel3.util._
import myrv.bus.{CommitDebugIO, DMemBus, IMemBus}
import myrv.config.CoreConfig

/**
  * Phase 1: Single-Cycle RV32I Processor Core.
  *
  * Executes every RV32I instruction (Fetch -> Decode -> Execute -> Mem -> Writeback)
  * in a single clock cycle. Serves as the clean golden baseline before refactoring
  * the exact same submodules into a 5-stage pipeline in Phase 2.
  */
class MyRvCore(val cfg: CoreConfig) extends Module {
  val io = IO(new Bundle {
    val imem = new IMemBus
    val dmem = new DMemBus
    val dbg  = if (cfg.enableSimDebug) Some(new CommitDebugIO) else None
  })

  // ----------------
  // 1. Instruction Fetch
  // ----------------
  val pc    = RegInit(cfg.resetPC.U(32.W))
  val pc4   = pc + 4.U

  io.imem.reqValid := true.B
  io.imem.reqAddr  := pc

  val inst = io.imem.respData

  // ----------------
  // 2. Decode & Register Read
  // ----------------
  val decoder = Module(new Decoder)
  decoder.io.inst := inst
  val ctrl = decoder.io.ctrl

  val immGen = Module(new ImmGen)
  immGen.io.inst    := inst
  immGen.io.immType := ctrl.immType
  val imm = immGen.io.imm

  val rs1Addr = inst(19, 15)
  val rs2Addr = inst(24, 20)
  val rdAddr  = inst(11, 7)

  val regFile = Module(new RegFile(enableWbBypass = false))
  regFile.io.rs1Addr := rs1Addr
  regFile.io.rs2Addr := rs2Addr
  val rs1Data = regFile.io.rs1Data
  val rs2Data = regFile.io.rs2Data

  // ----------------
  // 3. Execute (ALU + Branch)
  // ----------------
  val alu = Module(new Alu)
  alu.io.op := ctrl.aluOp
  alu.io.a  := MuxLookup(ctrl.op1Sel, rs1Data)(
    Seq(
      Op1Sel.RS1  -> rs1Data,
      Op1Sel.PC   -> pc,
      Op1Sel.ZERO -> 0.U
    )
  )
  alu.io.b := MuxLookup(ctrl.op2Sel, rs2Data)(
    Seq(
      Op2Sel.RS2 -> rs2Data,
      Op2Sel.IMM -> imm
    )
  )
  val aluOut = alu.io.out

  val brUnit = Module(new BranchUnit)
  brUnit.io.brType := ctrl.brType
  brUnit.io.rs1    := rs1Data
  brUnit.io.rs2    := rs2Data
  val brTaken = brUnit.io.taken

  // JALR clears bit 0 of target address per RISC-V spec
  val brTarget = Mux(ctrl.brType === BrType.JALR, Cat(aluOut(31, 1), 0.U(1.W)), aluOut)
  val nextPc   = Mux(brTaken, brTarget, pc4)

  // ----------------
  // 4. Memory Access (Combinational read, synchronous write at posedge)
  // ----------------
  val lsu = Module(new LsuAligner)
  lsu.io.addrOffset := aluOut(1, 0)
  lsu.io.memWidth   := ctrl.memWidth
  lsu.io.isUnsigned := ctrl.memUnsig
  lsu.io.storeData  := rs2Data
  lsu.io.busRdata   := io.dmem.respRdata

  val memAccess = ctrl.memRead || ctrl.memWrite
  io.dmem.reqValid := io.imem.respValid && memAccess
  io.dmem.reqWrite := ctrl.memWrite
  io.dmem.reqAddr  := Cat(aluOut(31, 2), 0.U(2.W))
  io.dmem.reqWdata := lsu.io.busWdata
  io.dmem.reqWmask := Mux(ctrl.memWrite, lsu.io.busWmask, 0.U)

  // ----------------
  // 5. Writeback & PC Update
  // ----------------
  val wbData = MuxLookup(ctrl.wbSrc, aluOut)(
    Seq(
      WbSrc.ALU -> aluOut,
      WbSrc.MEM -> lsu.io.loadData,
      WbSrc.PC4 -> pc4
    )
  )

  val commitFire = io.imem.respValid && (!memAccess || io.dmem.respValid)

  regFile.io.wen    := commitFire && ctrl.rdWen
  regFile.io.rdAddr := rdAddr
  regFile.io.rdData := wbData

  when(commitFire) {
    pc := nextPc
  }

  // ----------------
  // 6. Optional Simulation Debug Port (stripped when enableSimDebug = false)
  // ----------------
  io.dbg.foreach { d =>
    d.valid  := commitFire
    d.pc     := pc
    d.inst   := inst
    d.rdWen  := ctrl.rdWen && (rdAddr =/= 0.U)
    d.rdAddr := rdAddr
    d.rdData := wbData
  }
}
