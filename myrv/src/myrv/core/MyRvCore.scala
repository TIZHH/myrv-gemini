package myrv.core

import chisel3._
import chisel3.util._
import myrv.bus.{CommitDebugIO, DMemBus, IMemBus}
import myrv.config.CoreConfig

/**
  * Phase 5: 5-Stage Pipelined RV32IM Core with Tournament BPU, Pipelined MUL,
  * M-Mode Precise Exceptions (ECALL/EBREAK/Illegal/MRET) & CLINT Timer Interrupts.
  */
class MyRvCore(val cfg: CoreConfig) extends Module {
  val io = IO(new Bundle {
    val imem            = new IMemBus
    val dmem            = new DMemBus
    val dcacheFlushReq  = Output(Bool())
    val dcacheFlushDone = Input(Bool())
    val icacheMiss      = Input(Bool())
    val dcacheMiss      = Input(Bool())
    val timerIrq        = Input(Bool())
    val dbg             = if (cfg.enableSimDebug) Some(new CommitDebugIO) else None
  })

  private def isMulOp(op: MduOp.Type): Bool =
    (op === MduOp.MUL) || (op === MduOp.MULH) || (op === MduOp.MULHSU) || (op === MduOp.MULHU)

  private def isDivOp(op: MduOp.Type): Bool =
    (op === MduOp.DIV) || (op === MduOp.DIVU) || (op === MduOp.REM) || (op === MduOp.REMU)

  val bpu = Module(new Bpu(cfg))

  // ============================================================
  // Pipeline Registers
  // ============================================================
  val pc    = RegInit(cfg.resetPC.U(32.W))
  val ifId  = RegInit(0.U.asTypeOf(new IfIdReg(bpu.phtBits, bpu.rasBits)))
  val idEx  = RegInit(0.U.asTypeOf(new IdExReg(bpu.phtBits, bpu.rasBits)))
  val exMem = RegInit(0.U.asTypeOf(new ExMemReg))
  val memWb = RegInit(0.U.asTypeOf(new MemWbReg))

  // Forward declarations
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

  val pc4 = pc + 4.U
  bpu.io.queryPc := pc
  val predPc = Mux(bpu.io.predTaken, bpu.io.predTarget, pc4)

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
      pc                   := predPc
      ifId.valid           := true.B
      ifId.pc              := pc
      ifId.pc4             := pc4
      ifId.inst            := ifInstData
      ifId.predTaken       := bpu.io.predTaken
      ifId.predTarget      := bpu.io.predTarget
      ifId.predPhtIdx      := bpu.io.predPhtIdx
      ifId.predGhr         := bpu.io.predGhr
      ifId.predLocalTaken  := bpu.io.predLocalTaken
      ifId.predGshareTaken := bpu.io.predGshareTaken
      ifId.predRasSp       := bpu.io.predRasSp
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
  val idUsesRs2 = (idCtrl.op2Sel === Op2Sel.RS2) || idCtrl.memWrite || idIsCondBranch ||
    ((idCtrl.amoOp =/= AmoOp.NONE) && (idCtrl.amoOp =/= AmoOp.LR))

  when(memStall || exStall) {
    when(idEx.valid) {
      idEx.rs1Data := fwdRs1
      idEx.rs2Data := fwdRs2
    }
  }.otherwise {
    when(exRedirect || loadUseHazard || !ifId.valid) {
      idEx.valid := false.B
    }.otherwise {
      idEx.valid           := true.B
      idEx.pc              := ifId.pc
      idEx.pc4             := ifId.pc4
      idEx.inst            := ifId.inst
      idEx.ctrl            := idCtrl
      idEx.rs1Addr         := idRs1Addr
      idEx.rs2Addr         := idRs2Addr
      idEx.rdAddr          := idRdAddr
      idEx.rs1Data         := regFile.io.rs1Data
      idEx.rs2Data         := regFile.io.rs2Data
      idEx.imm             := immGen.io.imm
      idEx.predTaken       := ifId.predTaken
      idEx.predTarget      := ifId.predTarget
      idEx.predPhtIdx      := ifId.predPhtIdx
      idEx.predGhr         := ifId.predGhr
      idEx.predLocalTaken  := ifId.predLocalTaken
      idEx.predGshareTaken := ifId.predGshareTaken
      idEx.predRasSp       := ifId.predRasSp
    }
  }

  // ============================================================
  // Stage 3: EX (ALU, MUL/DIV, CSR/Traps/IRQ & Branch Resolution)
  // ============================================================
  val exIsDiv  = idEx.valid && isDivOp(idEx.ctrl.mduOp)
  val memIsMul = exMem.valid && isMulOp(exMem.ctrl.mduOp)

  val hazard = Module(new HazardUnit)
  hazard.io.idValid    := ifId.valid
  hazard.io.idUsesRs1  := idUsesRs1
  hazard.io.idUsesRs2  := idUsesRs2
  hazard.io.idRs1Addr  := idRs1Addr
  hazard.io.idRs2Addr  := idRs2Addr
  hazard.io.exValid    := idEx.valid
  hazard.io.exMemRead  := idEx.ctrl.memRead || isMulOp(idEx.ctrl.mduOp) || (idEx.ctrl.amoOp =/= AmoOp.NONE)
  hazard.io.exRs1Addr  := idEx.rs1Addr
  hazard.io.exRs2Addr  := idEx.rs2Addr
  hazard.io.exRdAddr   := idEx.rdAddr
  hazard.io.memValid   := exMem.valid
  hazard.io.memRdWen   := exMem.ctrl.rdWen
  hazard.io.memMemRead := exMem.ctrl.memRead || isMulOp(exMem.ctrl.mduOp) || (exMem.ctrl.amoOp =/= AmoOp.NONE)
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

  val mulPipe = Module(new MulPipe)
  mulPipe.io.stall := memStall
  mulPipe.io.op    := idEx.ctrl.mduOp
  mulPipe.io.a     := fwdRs1
  mulPipe.io.b     := fwdRs2

  val divUnit = Module(new DivUnit)
  divUnit.io.flush := false.B

  // Zicsr, Privileged Traps & Hardware PMU
  val csrFile = Module(new CsrFile)
  csrFile.io.timerIrq := io.timerIrq

  val exIllegal  = idEx.valid && !idEx.ctrl.valid
  val exEcall    = idEx.valid && idEx.ctrl.isEcall
  val exEbreak   = idEx.valid && idEx.ctrl.isEbreak
  val exSyncTrap = exIllegal || exEcall || exEbreak
  val exMret     = idEx.valid && idEx.ctrl.isMret
  val exTimerIrq = idEx.valid && csrFile.io.timerIrqPending && !exSyncTrap && !exMret && !divUnit.io.busy
  val exTrapAny  = exSyncTrap || exTimerIrq

  val trapCause = Mux(
    exTimerIrq,
    "h80000007".U(32.W), // Machine Timer Interrupt
    Mux(
      exIllegal,
      2.U(32.W),         // Illegal instruction
      Mux(exEbreak, 3.U(32.W), 11.U(32.W)) // Breakpoint / M-mode ECALL
    )
  )
  val trapVal = Mux(exIllegal, idEx.inst, Mux(exEbreak, idEx.pc, 0.U(32.W)))

  divUnit.io.reqValid  := exIsDiv && !divUnit.io.busy && !memStall && !exTrapAny
  divUnit.io.op        := idEx.ctrl.mduOp
  divUnit.io.a         := fwdRs1
  divUnit.io.b         := fwdRs2
  divUnit.io.respReady := !memStall

  exStall := exIsDiv && !divUnit.io.respValid && !exTrapAny

  val exIsCsr = idEx.valid && (idEx.ctrl.csrOp =/= CsrOp.NONE) && !exTrapAny
  csrFile.io.valid     := exIsCsr && !memStall && !exStall
  csrFile.io.op        := idEx.ctrl.csrOp
  csrFile.io.addr      := idEx.inst(31, 20)
  csrFile.io.wdata     := Mux(idEx.ctrl.csrImm, Cat(0.U(27.W), idEx.rs1Addr), fwdRs1)
  csrFile.io.wen       := (idEx.ctrl.csrOp === CsrOp.RW) || (idEx.rs1Addr =/= 0.U)
  csrFile.io.trapTaken := exTrapAny && !memStall && !exStall
  csrFile.io.trapPc    := idEx.pc
  csrFile.io.trapCause := trapCause
  csrFile.io.trapVal   := trapVal
  csrFile.io.mretTaken := exMret && !memStall && !exStall
  csrFile.io.sretTaken := false.B

  // Branch resolution & prediction verification
  val brUnit = Module(new BranchUnit)
  brUnit.io.brType := idEx.ctrl.brType
  brUnit.io.rs1    := fwdRs1
  brUnit.io.rs2    := fwdRs2

  val exIsBranch = idEx.valid && (idEx.ctrl.brType =/= BrType.NONE) && !exTrapAny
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
  val exMispredict   = idEx.valid && !exTrapAny && !exMret &&
    ((exIsBranch && (dirMismatch || targetMismatch)) || (!exIsBranch && idEx.predTaken))

  exRedirect := (exTrapAny || exMret || exMispredict) && !memStall && !exStall
  exRedirectPc := Mux(
    exTrapAny,
    csrFile.io.trapTarget,
    Mux(exMret, csrFile.io.mretTarget, actualNextPc)
  )

  bpu.io.updValid       := exIsBranch && !memStall && !exStall
  bpu.io.updPc          := idEx.pc
  bpu.io.updPc4         := idEx.pc4
  bpu.io.updIsCond      := exIsCond
  bpu.io.updIsUncond    := exIsUncond
  bpu.io.updIsCall      := exIsCall
  bpu.io.updIsRet       := exIsRet
  bpu.io.updTaken       := actualTaken
  bpu.io.updTarget      := actualTarget
  bpu.io.updPhtIdx      := idEx.predPhtIdx
  bpu.io.updGhr         := idEx.predGhr
  bpu.io.updLocalTaken  := idEx.predLocalTaken
  bpu.io.updGshareTaken := idEx.predGshareTaken
  bpu.io.updMispred     := exMispredict
  bpu.io.updRasSp       := idEx.predRasSp

  val exResult = Mux(exIsDiv, divUnit.io.respData, Mux(exIsCsr, csrFile.io.rdata, alu.io.out))

  // Connect PMU events
  csrFile.io.pmu.instRetire    := memWb.valid
  csrFile.io.pmu.instRetire2   := false.B
  csrFile.io.pmu.branchExec    := exIsBranch && !memStall && !exStall
  csrFile.io.pmu.branchMispred := exMispredict && !memStall && !exStall
  csrFile.io.pmu.loadUseStall  := loadUseHazard && !memStall && !exStall && !exRedirect
  csrFile.io.pmu.mduStall      := exStall && !memStall
  csrFile.io.pmu.memStall      := memStall || (!ifInstValid && !ifStallBack && !exRedirect)
  csrFile.io.pmu.icacheMiss    := io.icacheMiss
  csrFile.io.pmu.dcacheMiss    := io.dcacheMiss

  // EX/MEM register update (squash trapping / interrupted instructions so they do not commit!)
  when(!memStall) {
    when(exStall || exTrapAny) {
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
  // Stage 4: MEM (Data Memory Access, RV32A Atomics, MUL Stage 2 & FENCE Flush)
  // ============================================================
  val lsu = Module(new LsuAligner)
  lsu.io.addrOffset := exMem.aluOut(1, 0)
  lsu.io.memWidth   := exMem.ctrl.memWidth
  lsu.io.isUnsigned := exMem.ctrl.memUnsig
  lsu.io.storeData  := exMem.storeData
  lsu.io.busRdata   := io.dmem.respRdata

  val memNeedAccess = exMem.valid && (exMem.ctrl.memRead || exMem.ctrl.memWrite)
  val memIsFence    = exMem.valid && exMem.ctrl.isFence
  val memIsAmo      = exMem.valid && (exMem.ctrl.amoOp =/= AmoOp.NONE)
  val dmemPending   = RegInit(false.B)

  // RV32A LR/SC reservation & AMO 2-phase write state
  val lrValid    = RegInit(false.B)
  val lrAddr     = RegInit(0.U(30.W))
  val amoPhase2  = RegInit(false.B) // true during AMO*.W write phase
  val amoOldReg  = RegInit(0.U(32.W))
  val amoAlu     = Module(new AmoAlu)
  amoAlu.io.op     := exMem.ctrl.amoOp
  amoAlu.io.oldVal := amoOldReg
  amoAlu.io.rs2Val := exMem.storeData

  val memIsLr  = memIsAmo && (exMem.ctrl.amoOp === AmoOp.LR)
  val memIsSc  = memIsAmo && (exMem.ctrl.amoOp === AmoOp.SC)
  val memIsRmw = memIsAmo && !memIsLr && !memIsSc
  val scOk     = lrValid && (lrAddr === exMem.aluOut(31, 2))
  val amoNeedsBus = memIsLr || (memIsSc && scOk) || memIsRmw
  val amoReqWrite = (memIsSc && scOk) || (memIsRmw && amoPhase2)

  io.dmem.reqValid := (memNeedAccess || amoNeedsBus) && !dmemPending
  io.dmem.reqWrite := Mux(memIsAmo, amoReqWrite, exMem.ctrl.memWrite)
  io.dmem.reqAddr  := Cat(exMem.aluOut(31, 2), 0.U(2.W))
  io.dmem.reqWdata := Mux(memIsSc, exMem.storeData, Mux(memIsRmw, amoAlu.io.newVal, lsu.io.busWdata))
  io.dmem.reqWmask := Mux(memIsAmo, Mux(amoReqWrite, "b1111".U(4.W), 0.U(4.W)), Mux(exMem.ctrl.memWrite, lsu.io.busWmask, 0.U))

  io.dcacheFlushReq := memIsFence

  val dmemRespFire = (io.dmem.reqValid && io.dmem.reqReady && io.dmem.respValid) || (dmemPending && io.dmem.respValid)

  when(io.dmem.reqValid && io.dmem.reqReady && !io.dmem.respValid) {
    dmemPending := true.B
  }.elsewhen(dmemPending && io.dmem.respValid) {
    dmemPending := false.B
  }

  val amoDone = WireDefault(false.B)
  val amoWbVal = WireDefault(0.U(32.W))
  when(memIsLr) {
    amoDone  := dmemRespFire
    amoWbVal := io.dmem.respRdata
    when(dmemRespFire) {
      lrValid := true.B
      lrAddr  := exMem.aluOut(31, 2)
    }
  }.elsewhen(memIsSc) {
    when(!scOk) {
      amoDone  := true.B
      amoWbVal := 1.U(32.W)
      lrValid  := false.B
    }.otherwise {
      amoDone  := dmemRespFire
      amoWbVal := 0.U(32.W)
      when(dmemRespFire) {
        lrValid := false.B
      }
    }
  }.elsewhen(memIsRmw) {
    when(!amoPhase2) {
      when(dmemRespFire) {
        amoOldReg := io.dmem.respRdata
        amoPhase2 := true.B
      }
    }.otherwise {
      amoDone  := dmemRespFire
      amoWbVal := amoOldReg
      when(dmemRespFire) {
        amoPhase2 := false.B
        when(lrValid && (lrAddr === exMem.aluOut(31, 2))) {
          lrValid := false.B
        }
      }
    }
  }

  when((exTrapAny || exMret) && !memStall && !exStall) {
    lrValid := false.B
  }.elsewhen(exMem.valid && exMem.ctrl.memWrite && dmemRespFire && lrValid && (exMem.aluOut(31, 2) === lrAddr)) {
    lrValid := false.B
  }

  memStall := (memNeedAccess && !io.dmem.respValid) || (memIsAmo && !amoDone) || (memIsFence && !io.dcacheFlushDone)

  val memWbData = Mux(
    memIsMul,
    mulPipe.io.memOut,
    Mux(
      memIsAmo,
      amoWbVal,
      MuxLookup(exMem.ctrl.wbSrc, exMem.aluOut)(
        Seq(
          WbSrc.ALU -> exMem.aluOut,
          WbSrc.MEM -> lsu.io.loadData,
          WbSrc.PC4 -> exMem.pc4
        )
      )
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
    d.valid   := memWb.valid
    d.pc      := memWb.pc
    d.inst    := memWb.inst
    d.rdWen   := memWb.rdWen && (memWb.rdAddr =/= 0.U)
    d.rdAddr  := memWb.rdAddr
    d.rdData  := memWb.wbData
    d.valid1  := false.B
    d.pc1     := 0.U
    d.inst1   := 0.U
    d.rdWen1  := false.B
    d.rdAddr1 := 0.U
    d.rdData1 := 0.U
  }
}
