package myrv.core

import chisel3._
import chisel3.util._
import myrv.bus.{CommitDebugIO, DMemBus, IMemBus}
import myrv.config.CoreConfig

/**
  * Phase 3b: 5-Stage Pipelined RV32IM Core with BPU, Streaming I-Cache Fetch,
  * D-Cache FENCE Flush Support, and Full Hardware PMU.
  */
class MyRvCore(val cfg: CoreConfig) extends Module {
  val io = IO(new Bundle {
    val imem            = new IMemBus
    val dmem            = new DMemBus
    val dcacheFlushReq  = Output(Bool())
    val dcacheFlushDone = Input(Bool())
    val icacheMiss      = Input(Bool())
    val dcacheMiss      = Input(Bool())
    val dbg             = if (cfg.enableSimDebug) Some(new CommitDebugIO) else None
  })

  val bpu = Module(new Bpu(cfg))

  // ============================================================
  // Pipeline Registers
  // ============================================================
  val pc    = RegInit(cfg.resetPC.U(32.W))
  val ifId  = RegInit(0.U.asTypeOf(new IfIdReg(bpu.phtBits, bpu.rasBits)))
  val idEx  = RegInit(0.U.asTypeOf(new IdExReg(bpu.phtBits, bpu.rasBits)))
  val exMem = RegInit(0.U.asTypeOf(new ExMemReg))
  val memWb = RegInit(0.U.asTypeOf(new MemWbReg))

  // Forward declarations of stall / redirect / forwarded operand signals
  val memStall      = Wire(Bool())
  val exStall       = Wire(Bool())
  val loadUseHazard = Wire(Bool())
  val exRedirect    = Wire(Bool())
  val exRedirectPc  = Wire(UInt(32.W))
  val fwdRs1        = Wire(UInt(32.W))
  val fwdRs2        = Wire(UInt(32.W))

  // ============================================================
  // Stage 1: IF (Instruction Fetch + Streaming 1-Cycle I-Cache Hit + BPU)
  // ============================================================
  val imemPending  = RegInit(false.B)
  val imemDiscard  = RegInit(false.B)
  val imemBufValid = RegInit(false.B)
  val imemBufData  = RegInit(0.U(32.W))

  val ifStallBack = memStall || exStall || loadUseHazard

  // Query BPU with current fetch PC
  val pc4    = pc + 4.U
  bpu.io.queryPc := pc
  val predPc = Mux(bpu.io.predTaken, bpu.io.predTarget, pc4)

  // Normal request (from idle) OR streaming back-to-back request on 1-cycle I-Cache hit
  val imemNormalReq = !imemPending && !imemBufValid && !loadUseHazard && !exStall && !exRedirect
  val imemStreamReq = imemPending && io.imem.respValid && !imemDiscard && !ifStallBack && !exRedirect

  io.imem.reqValid := imemNormalReq || imemStreamReq
  io.imem.reqAddr  := Mux(imemStreamReq, predPc, pc)

  val imemSameCycleResp = imemNormalReq && io.imem.reqReady && io.imem.respValid
  val imemLateResp      = imemPending && io.imem.respValid && !imemDiscard
  val ifInstValid       = imemBufValid || imemSameCycleResp || imemLateResp
  val ifInstData        = Mux(imemBufValid, imemBufData, io.imem.respData)

  val ifAdvance = ifInstValid && !ifStallBack && !exRedirect
  bpu.io.queryFire := ifAdvance

  when(exRedirect) {
    imemBufValid := false.B
    when(imemPending && !io.imem.respValid) {
      imemDiscard := true.B
    }.elsewhen(imemPending && io.imem.respValid) {
      imemPending := false.B
      imemDiscard := false.B
    }
  }.otherwise {
    when(imemNormalReq && io.imem.reqReady && !io.imem.respValid) {
      imemPending := true.B
    }
    when(imemPending && io.imem.respValid) {
      when(imemDiscard) {
        imemPending := false.B
        imemDiscard := false.B
      }.elsewhen(ifStallBack) {
        imemPending  := false.B
        imemBufValid := true.B
        imemBufData  := io.imem.respData
      }.otherwise {
        // Stay pending if the streaming next-PC request was accepted immediately
        imemPending := imemStreamReq && io.imem.reqReady
      }
    }
    when(imemBufValid && !ifStallBack) {
      imemBufValid := false.B
    }
  }

  when(exRedirect && !memStall && !exStall) {
    pc         := exRedirectPc
    ifId.valid := false.B
  }.elsewhen(!ifStallBack) {
    when(ifInstValid) {
      pc              := predPc
      ifId.valid      := true.B
      ifId.pc         := pc
      ifId.pc4        := pc4
      ifId.inst       := ifInstData
      ifId.predTaken  := bpu.io.predTaken
      ifId.predTarget := bpu.io.predTarget
      ifId.predPhtIdx := bpu.io.predPhtIdx
      ifId.predRasSp  := bpu.io.predRasSp
    }.otherwise {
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

  when(memStall || exStall) {
    // Capture any WB-stage (or MEM-stage) forwarded value before MEM/WB drains during a stall!
    when(idEx.valid) {
      idEx.rs1Data := fwdRs1
      idEx.rs2Data := fwdRs2
    }
  }.otherwise {
    when(exRedirect || loadUseHazard || !ifId.valid) {
      idEx.valid := false.B
    }.otherwise {
      idEx.valid      := true.B
      idEx.pc         := ifId.pc
      idEx.pc4        := ifId.pc4
      idEx.inst       := ifId.inst
      idEx.ctrl       := idCtrl
      idEx.rs1Addr    := idRs1Addr
      idEx.rs2Addr    := idRs2Addr
      idEx.rdAddr     := idRdAddr
      idEx.rs1Data    := regFile.io.rs1Data
      idEx.rs2Data    := regFile.io.rs2Data
      idEx.imm        := immGen.io.imm
      idEx.predTaken  := ifId.predTaken
      idEx.predTarget := ifId.predTarget
      idEx.predPhtIdx := ifId.predPhtIdx
      idEx.predRasSp  := ifId.predRasSp
    }
  }

  // ============================================================
  // Stage 3: EX (ALU, MDU, CSR/PMU & Branch Verification / Training)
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

  fwdRs1 := MuxLookup(hazard.io.fwdA, idEx.rs1Data)(
    Seq(
      FwdSel.FROM_MEM -> memForwardData,
      FwdSel.FROM_WB  -> wbForwardData
    )
  )
  fwdRs2 := MuxLookup(hazard.io.fwdB, idEx.rs2Data)(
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

  // Multi-cycle RV32M unit
  val exIsMdu = idEx.valid && (idEx.ctrl.mduOp =/= MduOp.NONE)
  val mdu     = Module(new MulDivUnit)
  mdu.io.reqValid  := exIsMdu && !mdu.io.busy && !memStall
  mdu.io.op        := idEx.ctrl.mduOp
  mdu.io.a         := fwdRs1
  mdu.io.b         := fwdRs2
  mdu.io.respReady := !memStall

  exStall := exIsMdu && !mdu.io.respValid

  // Zicsr & Hardware PMU counters
  val exIsCsr = idEx.valid && (idEx.ctrl.csrOp =/= CsrOp.NONE)
  val csrFile = Module(new CsrFile)
  csrFile.io.valid := exIsCsr && !memStall && !exStall
  csrFile.io.op    := idEx.ctrl.csrOp
  csrFile.io.addr  := idEx.inst(31, 20)
  csrFile.io.wdata := Mux(idEx.ctrl.csrImm, Cat(0.U(27.W), idEx.rs1Addr), fwdRs1)
  csrFile.io.wen   := (idEx.ctrl.csrOp === CsrOp.RW) || (idEx.rs1Addr =/= 0.U)

  // Branch resolution & prediction verification
  val brUnit = Module(new BranchUnit)
  brUnit.io.brType := idEx.ctrl.brType
  brUnit.io.rs1    := fwdRs1
  brUnit.io.rs2    := fwdRs2

  val exIsBranch = idEx.valid && (idEx.ctrl.brType =/= BrType.NONE)
  val exIsUncond = (idEx.ctrl.brType === BrType.JAL) || (idEx.ctrl.brType === BrType.JALR)
  val exIsCond   = exIsBranch && !exIsUncond

  val rdIsLink  = (idEx.rdAddr === 1.U) || (idEx.rdAddr === 5.U)
  val rs1IsLink = (idEx.rs1Addr === 1.U) || (idEx.rs1Addr === 5.U)
  val exIsCall  = exIsUncond && rdIsLink
  val exIsRet   = (idEx.ctrl.brType === BrType.JALR) && !rdIsLink && rs1IsLink

  val actualTaken  = exIsBranch && brUnit.io.taken
  val actualTarget = Mux(idEx.ctrl.brType === BrType.JALR, Cat(alu.io.out(31, 1), 0.U(1.W)), alu.io.out)
  val actualNextPc = Mux(actualTaken, actualTarget, idEx.pc4)

  val targetMismatch = actualTaken && (actualTarget =/= idEx.predTarget)
  val dirMismatch    = actualTaken =/= idEx.predTaken
  val exMispredict   = idEx.valid && ((exIsBranch && (dirMismatch || targetMismatch)) || (!exIsBranch && idEx.predTaken))

  exRedirect   := exMispredict && !memStall && !exStall
  exRedirectPc := actualNextPc

  bpu.io.updValid    := exIsBranch && !memStall && !exStall
  bpu.io.updPc       := idEx.pc
  bpu.io.updPc4      := idEx.pc4
  bpu.io.updIsCond   := exIsCond
  bpu.io.updIsUncond := exIsUncond
  bpu.io.updIsCall   := exIsCall
  bpu.io.updIsRet    := exIsRet
  bpu.io.updTaken    := actualTaken
  bpu.io.updTarget   := actualTarget
  bpu.io.updPhtIdx   := idEx.predPhtIdx
  bpu.io.updMispred  := exMispredict
  bpu.io.updRasSp    := idEx.predRasSp

  val exResult = Mux(exIsMdu, mdu.io.respData, Mux(exIsCsr, csrFile.io.rdata, alu.io.out))

  // Connect PMU events (including I-Cache / D-Cache miss counters)
  csrFile.io.pmu.instRetire    := memWb.valid
  csrFile.io.pmu.branchExec    := exIsBranch && !memStall && !exStall
  csrFile.io.pmu.branchMispred := exRedirect
  csrFile.io.pmu.loadUseStall  := loadUseHazard && !memStall && !exStall && !exRedirect
  csrFile.io.pmu.mduStall      := exStall && !memStall
  csrFile.io.pmu.memStall      := memStall || (!ifInstValid && !ifStallBack && !exRedirect)
  csrFile.io.pmu.icacheMiss    := io.icacheMiss
  csrFile.io.pmu.dcacheMiss    := io.dcacheMiss

  // EX/MEM register update
  when(!memStall) {
    when(exStall) {
      exMem.valid := false.B
    }.otherwise {
      exMem.valid     := idEx.valid
      exMem.pc        := idEx.pc
      exMem.pc4       := idEx.pc4
      exMem.inst      := idEx.inst
      exMem.ctrl      := idEx.ctrl
      exMem.rdAddr    := idEx.rdAddr
      exMem.aluOut    := exResult
      exMem.storeData := fwdRs2
    }
  }

  // ============================================================
  // Stage 4: MEM (Data Memory Access + FENCE D-Cache Flush)
  // ============================================================
  val lsu = Module(new LsuAligner)
  lsu.io.addrOffset := exMem.aluOut(1, 0)
  lsu.io.memWidth   := exMem.ctrl.memWidth
  lsu.io.isUnsigned := exMem.ctrl.memUnsig
  lsu.io.storeData  := exMem.storeData
  lsu.io.busRdata   := io.dmem.respRdata

  val memNeedAccess = exMem.valid && (exMem.ctrl.memRead || exMem.ctrl.memWrite)
  val memIsFence    = exMem.valid && exMem.ctrl.isFence
  val dmemPending   = RegInit(false.B)

  io.dmem.reqValid := memNeedAccess && !dmemPending
  io.dmem.reqWrite := exMem.ctrl.memWrite
  io.dmem.reqAddr  := Cat(exMem.aluOut(31, 2), 0.U(2.W))
  io.dmem.reqWdata := lsu.io.busWdata
  io.dmem.reqWmask := Mux(exMem.ctrl.memWrite, lsu.io.busWmask, 0.U)

  io.dcacheFlushReq := memIsFence

  when(io.dmem.reqValid && io.dmem.reqReady && !io.dmem.respValid) {
    dmemPending := true.B
  }.elsewhen(dmemPending && io.dmem.respValid) {
    dmemPending := false.B
  }

  memStall := (memNeedAccess && !io.dmem.respValid) || (memIsFence && !io.dcacheFlushDone)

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
  io.dbg.foreach { d =>
    d.valid  := memWb.valid
    d.pc     := memWb.pc
    d.inst   := memWb.inst
    d.rdWen  := memWb.rdWen && (memWb.rdAddr =/= 0.U)
    d.rdAddr := memWb.rdAddr
    d.rdData := memWb.wbData
  }
}
