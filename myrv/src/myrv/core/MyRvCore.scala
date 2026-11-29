package myrv.core

import chisel3._
import chisel3.util._
import myrv.bus.{CommitDebugIO, DMemBus, IMemBus}
import myrv.config.CoreConfig

/**
  * Phase 2a: Classic 5-Stage In-Order Pipelined RV32I Core.
  *
  * Stages: IF -> ID -> EX -> MEM -> WB
  * Features:
  *   - Full EX/MEM -> EX and MEM/WB -> EX forwarding + WB -> ID register bypass
  *   - Load-Use 1-cycle stall (inserts bubble into EX)
  *   - Branch/Jump resolved in EX (2-cycle flush penalty; branch predictor added in Phase 3a)
  *   - Decoupled IMem/DMem bus handshaking supporting both 0-cycle and multi-cycle memory latency
  */
class MyRvCore(val cfg: CoreConfig) extends Module {
  val io = IO(new Bundle {
    val imem = new IMemBus
    val dmem = new DMemBus
    val dbg  = if (cfg.enableSimDebug) Some(new CommitDebugIO) else None
  })

  // ============================================================
  // Pipeline Registers
  // ============================================================
  val pc    = RegInit(cfg.resetPC.U(32.W))
  val ifId  = RegInit(0.U.asTypeOf(new IfIdReg))
  val idEx  = RegInit(0.U.asTypeOf(new IdExReg))
  val exMem = RegInit(0.U.asTypeOf(new ExMemReg))
  val memWb = RegInit(0.U.asTypeOf(new MemWbReg))

  // Forward declarations of hazard/stall/redirect signals
  val memStall      = Wire(Bool())
  val loadUseHazard = Wire(Bool())
  val exRedirect    = Wire(Bool())
  val exRedirectPc  = Wire(UInt(32.W))

  // ============================================================
  // Stage 1: IF (Instruction Fetch)
  // ============================================================
  val imemPending  = RegInit(false.B)
  val imemDiscard  = RegInit(false.B)
  val imemBufValid = RegInit(false.B)
  val imemBufData  = RegInit(0.U(32.W))

  val ifStallBack = memStall || loadUseHazard

  // Issue fetch request without combinational dependency on dmem.respValid (better FPGA Fmax)
  val imemReqFire = !imemPending && !imemBufValid && !loadUseHazard && !exRedirect
  io.imem.reqValid := imemReqFire
  io.imem.reqAddr  := pc

  val imemSameCycleResp = imemReqFire && io.imem.reqReady && io.imem.respValid
  val imemLateResp      = imemPending && io.imem.respValid && !imemDiscard
  val ifInstValid       = imemBufValid || imemSameCycleResp || imemLateResp
  val ifInstData        = Mux(imemBufValid, imemBufData, io.imem.respData)

  // Track multi-cycle in-flight instruction fetches & redirects safely
  when(exRedirect) {
    imemBufValid := false.B
    when(imemPending && !io.imem.respValid) {
      imemDiscard := true.B
    }.elsewhen(imemPending && io.imem.respValid) {
      imemPending := false.B
      imemDiscard := false.B
    }
  }.otherwise {
    when(imemReqFire && io.imem.reqReady && !io.imem.respValid) {
      imemPending := true.B
    }
    when(imemPending && io.imem.respValid) {
      imemPending := false.B
      when(imemDiscard) {
        imemDiscard := false.B
      }.elsewhen(ifStallBack) {
        imemBufValid := true.B
        imemBufData  := io.imem.respData
      }
    }
    when(imemBufValid && !ifStallBack) {
      imemBufValid := false.B
    }
  }

  // PC & IF/ID register updates
  val pc4 = pc + 4.U
  when(exRedirect && !memStall) {
    pc         := exRedirectPc
    ifId.valid := false.B
  }.elsewhen(!ifStallBack) {
    when(ifInstValid) {
      pc         := pc4
      ifId.valid := true.B
      ifId.pc    := pc
      ifId.pc4   := pc4
      ifId.inst  := ifInstData
    }.otherwise {
      // Wait for multi-cycle IMEM response: insert bubble into ID
      ifId.valid := false.B
    }
  }

  // ============================================================
  // Stage 2: ID (Instruction Decode & Register Read)
  // ============================================================
  val decoder = Module(new Decoder)
  decoder.io.inst := ifId.inst
  val idCtrl = decoder.io.ctrl

  val immGen = Module(new ImmGen)
  immGen.io.inst    := ifId.inst
  immGen.io.immType := idCtrl.immType

  val idRs1Addr = ifId.inst(19, 15)
  val idRs2Addr = ifId.inst(24, 20)
  val idRdAddr  = ifId.inst(11, 7)

  val regFile = Module(new RegFile(enableWbBypass = true))
  regFile.io.rs1Addr := idRs1Addr
  regFile.io.rs2Addr := idRs2Addr
  regFile.io.wen     := memWb.valid && memWb.rdWen
  regFile.io.rdAddr  := memWb.rdAddr
  regFile.io.rdData  := memWb.wbData

  val idIsCondBranch = (idCtrl.brType =/= BrType.NONE) &&
    (idCtrl.brType =/= BrType.JAL) && (idCtrl.brType =/= BrType.JALR)
  val idUsesRs1 = (idCtrl.op1Sel === Op1Sel.RS1) || idIsCondBranch || (idCtrl.brType === BrType.JALR)
  val idUsesRs2 = (idCtrl.op2Sel === Op2Sel.RS2) || idCtrl.memWrite || idIsCondBranch

  // ID/EX register update
  when(!memStall) {
    when(exRedirect || loadUseHazard || !ifId.valid) {
      idEx.valid := false.B
    }.otherwise {
      idEx.valid   := true.B
      idEx.pc      := ifId.pc
      idEx.pc4     := ifId.pc4
      idEx.inst    := ifId.inst
      idEx.ctrl    := idCtrl
      idEx.rs1Addr := idRs1Addr
      idEx.rs2Addr := idRs2Addr
      idEx.rdAddr  := idRdAddr
      idEx.rs1Data := regFile.io.rs1Data
      idEx.rs2Data := regFile.io.rs2Data
      idEx.imm     := immGen.io.imm
    }
  }

  // ============================================================
  // Stage 3: EX (Execute, Forwarding & Branch Resolution)
  // ============================================================
  val hazard = Module(new HazardUnit)
  hazard.io.idValid    := ifId.valid
  hazard.io.idUsesRs1  := idUsesRs1
  hazard.io.idUsesRs2  := idUsesRs2
  hazard.io.idRs1Addr  := idRs1Addr
  hazard.io.idRs2Addr  := idRs2Addr
  hazard.io.exValid    := idEx.valid
  hazard.io.exMemRead  := idEx.ctrl.memRead
  hazard.io.exRs1Addr  := idEx.rs1Addr
  hazard.io.exRs2Addr  := idEx.rs2Addr
  hazard.io.exRdAddr   := idEx.rdAddr
  hazard.io.memValid   := exMem.valid
  hazard.io.memRdWen   := exMem.ctrl.rdWen
  hazard.io.memMemRead := exMem.ctrl.memRead
  hazard.io.memRdAddr  := exMem.rdAddr
  hazard.io.wbValid    := memWb.valid
  hazard.io.wbRdWen    := memWb.rdWen
  hazard.io.wbRdAddr   := memWb.rdAddr

  loadUseHazard := hazard.io.loadUseHazard

  val memForwardData = Mux(exMem.ctrl.wbSrc === WbSrc.PC4, exMem.pc4, exMem.aluOut)
  val wbForwardData  = memWb.wbData

  val fwdRs1 = MuxLookup(hazard.io.fwdA, idEx.rs1Data)(
    Seq(
      FwdSel.FROM_MEM -> memForwardData,
      FwdSel.FROM_WB  -> wbForwardData
    )
  )
  val fwdRs2 = MuxLookup(hazard.io.fwdB, idEx.rs2Data)(
    Seq(
      FwdSel.FROM_MEM -> memForwardData,
      FwdSel.FROM_WB  -> wbForwardData
    )
  )

  val alu = Module(new Alu)
  alu.io.op := idEx.ctrl.aluOp
  alu.io.a  := MuxLookup(idEx.ctrl.op1Sel, fwdRs1)(
    Seq(
      Op1Sel.RS1  -> fwdRs1,
      Op1Sel.PC   -> idEx.pc,
      Op1Sel.ZERO -> 0.U
    )
  )
  alu.io.b := MuxLookup(idEx.ctrl.op2Sel, fwdRs2)(
    Seq(
      Op2Sel.RS2 -> fwdRs2,
      Op2Sel.IMM -> idEx.imm
    )
  )

  val brUnit = Module(new BranchUnit)
  brUnit.io.brType := idEx.ctrl.brType
  brUnit.io.rs1    := fwdRs1
  brUnit.io.rs2    := fwdRs2

  val exBranchTaken = idEx.valid && brUnit.io.taken
  exRedirect   := exBranchTaken && !memStall
  exRedirectPc := Mux(idEx.ctrl.brType === BrType.JALR, Cat(alu.io.out(31, 1), 0.U(1.W)), alu.io.out)

  // EX/MEM register update
  when(!memStall) {
    exMem.valid     := idEx.valid
    exMem.pc        := idEx.pc
    exMem.pc4       := idEx.pc4
    exMem.inst      := idEx.inst
    exMem.ctrl      := idEx.ctrl
    exMem.rdAddr    := idEx.rdAddr
    exMem.aluOut    := alu.io.out
    exMem.storeData := fwdRs2
  }

  // ============================================================
  // Stage 4: MEM (Data Memory Access)
  // ============================================================
  val lsu = Module(new LsuAligner)
  lsu.io.addrOffset := exMem.aluOut(1, 0)
  lsu.io.memWidth   := exMem.ctrl.memWidth
  lsu.io.isUnsigned := exMem.ctrl.memUnsig
  lsu.io.storeData  := exMem.storeData
  lsu.io.busRdata   := io.dmem.respRdata

  val memNeedAccess = exMem.valid && (exMem.ctrl.memRead || exMem.ctrl.memWrite)
  val dmemPending   = RegInit(false.B)

  io.dmem.reqValid := memNeedAccess && !dmemPending
  io.dmem.reqWrite := exMem.ctrl.memWrite
  io.dmem.reqAddr  := Cat(exMem.aluOut(31, 2), 0.U(2.W))
  io.dmem.reqWdata := lsu.io.busWdata
  io.dmem.reqWmask := Mux(exMem.ctrl.memWrite, lsu.io.busWmask, 0.U)

  when(io.dmem.reqValid && io.dmem.reqReady && !io.dmem.respValid) {
    dmemPending := true.B
  }.elsewhen(dmemPending && io.dmem.respValid) {
    dmemPending := false.B
  }

  memStall := memNeedAccess && !io.dmem.respValid

  val memWbData = MuxLookup(exMem.ctrl.wbSrc, exMem.aluOut)(
    Seq(
      WbSrc.ALU -> exMem.aluOut,
      WbSrc.MEM -> lsu.io.loadData,
      WbSrc.PC4 -> exMem.pc4
    )
  )

  // MEM/WB register update
  when(memStall) {
    memWb.valid := false.B
  }.otherwise {
    memWb.valid  := exMem.valid
    memWb.pc     := exMem.pc
    memWb.inst   := exMem.inst
    memWb.rdWen  := exMem.ctrl.rdWen
    memWb.rdAddr := exMem.rdAddr
    memWb.wbData := memWbData
  }

  // ============================================================
  // Stage 5: WB (Writeback & Simulation Commit Trace)
  // ============================================================
  // RegFile write port is driven directly from memWb above.
  io.dbg.foreach { d =>
    d.valid  := memWb.valid
    d.pc     := memWb.pc
    d.inst   := memWb.inst
    d.rdWen  := memWb.rdWen && (memWb.rdAddr =/= 0.U)
    d.rdAddr := memWb.rdAddr
    d.rdData := memWb.wbData
  }
}
