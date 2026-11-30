package myrv.core

import chisel3._
import chisel3.util._
import myrv.bus.{CommitDebugIO, DMemBus, IMemBus}
import myrv.config.CoreConfig

/**
  * Phase 6: 2-Wide Asymmetric In-Order Superscalar RV32IM Core (IPC > 1.0!).
  *
  * Pipeline Architecture (5 stages, dual-fetch / dual-issue / dual-retire):
  *   - Pipe 0 (Primary)  : Full RV32IM + Zicsr + M-mode Traps/IRQ + Branch + Load/Store
  *   - Pipe 1 (Secondary): Pure RV32I ALU (ADD/SUB/ADDI/SLT/XOR/OR/AND/Shift/LUI/AUIPC)
  *
  * Co-issue conditions (slot0 older, slot1 younger):
  *   1. Both slots valid, no Load/Mul-Use dependency on either slot
  *   2. slot1 is a pure ALU instruction; slot0 is not a CSR/Fence/Trap/MRET
  *   3. No intra-pair RAW dependency (slot1 does not read slot0.rd)
  *   4. No intra-pair WAW dependency (slot1.rd != slot0.rd)
  *
  * When slot1 cannot co-issue, slot0 issues alone and slot1 slides into slot0
  * via a 1-entry partial-issue skid without discarding the fetched instruction.
  */
class DualIssueCore(val cfg: CoreConfig) extends Module {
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

  // Secondary-pipe compact pipeline registers (ALU-only!)
  class IdExPipe1 extends Bundle {
    val valid   = Bool()
    val pc      = UInt(32.W)
    val inst    = UInt(32.W)
    val aluOp   = AluOp()
    val op1Sel  = Op1Sel()
    val op2Sel  = Op2Sel()
    val rdWen   = Bool()
    val rs1Addr = UInt(5.W)
    val rs2Addr = UInt(5.W)
    val rdAddr  = UInt(5.W)
    val rs1Data = UInt(32.W)
    val rs2Data = UInt(32.W)
    val imm     = UInt(32.W)
  }

  class ExMemPipe1 extends Bundle {
    val valid  = Bool()
    val pc     = UInt(32.W)
    val inst   = UInt(32.W)
    val rdWen  = Bool()
    val rdAddr = UInt(5.W)
    val aluOut = UInt(32.W)
  }

  class DualIfIdReg extends Bundle {
    val valid0          = Bool()
    val pc0             = UInt(32.W)
    val pc4_0           = UInt(32.W)
    val inst0           = UInt(32.W)
    val predTaken       = Bool()
    val predTarget      = UInt(32.W)
    val predPhtIdx      = UInt(bpu.phtBits.W)
    val predGhr         = UInt(bpu.phtBits.W)
    val predLocalTaken  = Bool()
    val predGshareTaken = Bool()
    val predRasSp       = UInt(bpu.rasBits.W)

    val valid1 = Bool()
    val pc1    = UInt(32.W)
    val inst1  = UInt(32.W)
  }

  // ============================================================
  // Pipeline Registers
  // ============================================================
  val pc     = RegInit(cfg.resetPC.U(32.W))
  val ifId   = RegInit(0.U.asTypeOf(new DualIfIdReg))
  val idEx0  = RegInit(0.U.asTypeOf(new IdExReg(bpu.phtBits, bpu.rasBits)))
  val idEx1  = RegInit(0.U.asTypeOf(new IdExPipe1))
  val exMem0 = RegInit(0.U.asTypeOf(new ExMemReg))
  val exMem1 = RegInit(0.U.asTypeOf(new ExMemPipe1))
  val memWb0 = RegInit(0.U.asTypeOf(new MemWbReg))
  val memWb1 = RegInit(0.U.asTypeOf(new MemWbReg))

  // Forward declarations
  val memStall         = Wire(Bool())
  val exStall          = Wire(Bool())
  val slot0LoadMulDep  = Wire(Bool())
  val partialIssueHold = Wire(Bool())
  val exRedirect       = Wire(Bool())
  val exRedirectPc     = Wire(UInt(32.W))

  val fwd0Rs1 = Wire(UInt(32.W))
  val fwd0Rs2 = Wire(UInt(32.W))
  val fwd1Rs1 = Wire(UInt(32.W))
  val fwd1Rs2 = Wire(UInt(32.W))

  // ============================================================
  // Stage 1: IF (Dual-Instruction Fetch + Streaming I-Cache Hit + BPU)
  // ============================================================
  val imemPending  = RegInit(false.B)
  val imemDiscard  = RegInit(false.B)
  val imemBufValid = RegInit(false.B)
  val imemBufData0 = RegInit(0.U(32.W))
  val imemBufData1 = RegInit(0.U(32.W))
  val imemBufS1V   = RegInit(false.B)

  val ifStallBack = memStall || exStall || slot0LoadMulDep || partialIssueHold

  val pc4 = pc + 4.U
  val pc8 = pc + 8.U
  bpu.io.queryPc := pc

  val imemNormalReq = !imemPending && !imemBufValid && !slot0LoadMulDep && !partialIssueHold && !exStall && !exRedirect
  val imemStreamReq = imemPending && io.imem.respValid && !imemDiscard && !ifStallBack && !exRedirect

  val imemSameCycleResp = imemNormalReq && io.imem.reqReady && io.imem.respValid
  val imemLateResp      = imemPending && io.imem.respValid && !imemDiscard
  val ifInstValid       = imemBufValid || imemSameCycleResp || imemLateResp

  val ifInst0      = Mux(imemBufValid, imemBufData0, io.imem.respData)
  val ifInst1      = Mux(imemBufValid, imemBufData1, io.imem.respData1)
  val ifSlot1Avail = Mux(imemBufValid, imemBufS1V, io.imem.respSlot1Valid)

  // If slot0 is predicted taken, drop slot1 and redirect immediately to predTarget
  val fetchDual  = ifSlot1Avail && !bpu.io.predTaken
  val nextPcPred = Mux(bpu.io.predTaken, bpu.io.predTarget, Mux(fetchDual, pc8, pc4))

  io.imem.reqValid := imemNormalReq || imemStreamReq
  io.imem.reqAddr  := Mux(imemStreamReq, nextPcPred, pc)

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
        imemBufData0 := io.imem.respData
        imemBufData1 := io.imem.respData1
        imemBufS1V   := io.imem.respSlot1Valid
      }.otherwise {
        imemPending := imemStreamReq && io.imem.reqReady
      }
    }
    when(imemBufValid && !ifStallBack) {
      imemBufValid := false.B
    }
  }

  // ============================================================
  // Stage 2: ID (Dual Decode, 4R2W RegFile & Co-Issue Dependency Check)
  // ============================================================
  val dec0 = Module(new Decoder)
  dec0.io.inst := ifId.inst0
  val ctrl0 = dec0.io.ctrl

  val dec1 = Module(new Decoder)
  dec1.io.inst := ifId.inst1
  val ctrl1 = dec1.io.ctrl

  val immGen0 = Module(new ImmGen)
  immGen0.io.inst    := ifId.inst0
  immGen0.io.immType := ctrl0.immType

  val immGen1 = Module(new ImmGen)
  immGen1.io.inst    := ifId.inst1
  immGen1.io.immType := ctrl1.immType

  val rs1Addr0 = ifId.inst0(19, 15)
  val rs2Addr0 = ifId.inst0(24, 20)
  val rdAddr0  = ifId.inst0(11, 7)

  val rs1Addr1 = ifId.inst1(19, 15)
  val rs2Addr1 = ifId.inst1(24, 20)
  val rdAddr1  = ifId.inst1(11, 7)

  val regFile = Module(new DualRegFile)
  regFile.io.rs1Addr0 := rs1Addr0
  regFile.io.rs2Addr0 := rs2Addr0
  regFile.io.rs1Addr1 := rs1Addr1
  regFile.io.rs2Addr1 := rs2Addr1
  regFile.io.wen0     := memWb0.valid && memWb0.rdWen
  regFile.io.rdAddr0  := memWb0.rdAddr
  regFile.io.rdData0  := memWb0.wbData
  regFile.io.wen1     := memWb1.valid && memWb1.rdWen
  regFile.io.rdAddr1  := memWb1.rdAddr
  regFile.io.rdData1  := memWb1.wbData

  def usesRs1(c: CtrlSignals): Bool = {
    val isCondBr = (c.brType =/= BrType.NONE) && (c.brType =/= BrType.JAL) && (c.brType =/= BrType.JALR)
    (c.op1Sel === Op1Sel.RS1) || isCondBr || (c.brType === BrType.JALR)
  }
  def usesRs2(c: CtrlSignals): Bool = {
    val isCondBr = (c.brType =/= BrType.NONE) && (c.brType =/= BrType.JAL) && (c.brType =/= BrType.JALR)
    (c.op2Sel === Op2Sel.RS2) || c.memWrite || isCondBr
  }

  val u0Rs1 = usesRs1(ctrl0)
  val u0Rs2 = usesRs2(ctrl0)
  val u1Rs1 = usesRs1(ctrl1)
  val u1Rs2 = usesRs2(ctrl1)

  // Load-Use / Mul-Use hazard check against EX Pipe 0
  val ex0IsLoadOrMul = idEx0.valid && (idEx0.ctrl.memRead || isMulOp(idEx0.ctrl.mduOp)) && (idEx0.rdAddr =/= 0.U)
  slot0LoadMulDep := ifId.valid0 && ex0IsLoadOrMul &&
    ((u0Rs1 && (rs1Addr0 === idEx0.rdAddr)) || (u0Rs2 && (rs2Addr0 === idEx0.rdAddr)))
  val slot1LoadMulDep = ifId.valid1 && ex0IsLoadOrMul &&
    ((u1Rs1 && (rs1Addr1 === idEx0.rdAddr)) || (u1Rs2 && (rs2Addr1 === idEx0.rdAddr)))

  // Dual-issue eligibility checks
  val slot0AllowsCoIssue = ctrl0.valid && (ctrl0.csrOp === CsrOp.NONE) &&
    !ctrl0.isFence && !ctrl0.isEcall && !ctrl0.isEbreak && !ctrl0.isMret

  val slot1IsPureAlu = ctrl1.valid && (ctrl1.mduOp === MduOp.NONE) && (ctrl1.csrOp === CsrOp.NONE) &&
    !ctrl1.memRead && !ctrl1.memWrite && (ctrl1.brType === BrType.NONE) &&
    !ctrl1.isFence && !ctrl1.isEcall && !ctrl1.isEbreak && !ctrl1.isMret

  val intraRaw = ctrl0.rdWen && (rdAddr0 =/= 0.U) &&
    ((u1Rs1 && (rs1Addr1 === rdAddr0)) || (u1Rs2 && (rs2Addr1 === rdAddr0)))
  val intraWaw = ctrl0.rdWen && ctrl1.rdWen && (rdAddr0 =/= 0.U) && (rdAddr0 === rdAddr1)

  val dualIssueFire = ifId.valid0 && ifId.valid1 && !slot0LoadMulDep && !slot1LoadMulDep &&
    slot0AllowsCoIssue && slot1IsPureAlu && !intraRaw && !intraWaw

  // Partial issue: slot0 issues alone while slot1 slides into slot0 for next cycle
  partialIssueHold := ifId.valid0 && ifId.valid1 && !slot0LoadMulDep && !dualIssueFire

  // PC & IF/ID update (handles redirect, partial-issue slide, and dual fetch)
  when(exRedirect && !memStall && !exStall) {
    pc          := exRedirectPc
    ifId.valid0 := false.B
    ifId.valid1 := false.B
  }.elsewhen(!memStall && !exStall && !slot0LoadMulDep) {
    when(partialIssueHold) {
      // Slide slot1 into slot0; hold PC until slot1 finishes issuing next cycle
      ifId.valid0          := true.B
      ifId.pc0             := ifId.pc1
      ifId.pc4_0           := ifId.pc1 + 4.U
      ifId.inst0           := ifId.inst1
      ifId.predTaken       := false.B
      ifId.predTarget      := ifId.pc1 + 4.U
      ifId.predPhtIdx      := 0.U
      ifId.predGhr         := ifId.predGhr
      ifId.predLocalTaken  := false.B
      ifId.predGshareTaken := false.B
      ifId.predRasSp       := ifId.predRasSp
      ifId.valid1          := false.B
    }.otherwise {
      when(ifInstValid) {
        pc                   := nextPcPred
        ifId.valid0          := true.B
        ifId.pc0             := pc
        ifId.pc4_0           := pc4
        ifId.inst0           := ifInst0
        ifId.predTaken       := bpu.io.predTaken
        ifId.predTarget      := bpu.io.predTarget
        ifId.predPhtIdx      := bpu.io.predPhtIdx
        ifId.predGhr         := bpu.io.predGhr
        ifId.predLocalTaken  := bpu.io.predLocalTaken
        ifId.predGshareTaken := bpu.io.predGshareTaken
        ifId.predRasSp       := bpu.io.predRasSp

        ifId.valid1 := fetchDual
        ifId.pc1    := pc4
        ifId.inst1  := ifInst1
      }.otherwise {
        ifId.valid0 := false.B
        ifId.valid1 := false.B
      }
    }
  }

  // ID/EX register update (Pipe 0 + Pipe 1)
  when(memStall || exStall) {
    when(idEx0.valid) {
      idEx0.rs1Data := fwd0Rs1
      idEx0.rs2Data := fwd0Rs2
    }
    when(idEx1.valid) {
      idEx1.rs1Data := fwd1Rs1
      idEx1.rs2Data := fwd1Rs2
    }
  }.otherwise {
    when(exRedirect || slot0LoadMulDep || !ifId.valid0) {
      idEx0.valid := false.B
      idEx1.valid := false.B
    }.otherwise {
      idEx0.valid           := true.B
      idEx0.pc              := ifId.pc0
      idEx0.pc4             := ifId.pc4_0
      idEx0.inst            := ifId.inst0
      idEx0.ctrl            := ctrl0
      idEx0.rs1Addr         := rs1Addr0
      idEx0.rs2Addr         := rs2Addr0
      idEx0.rdAddr          := rdAddr0
      idEx0.rs1Data         := regFile.io.rs1Data0
      idEx0.rs2Data         := regFile.io.rs2Data0
      idEx0.imm             := immGen0.io.imm
      idEx0.predTaken       := ifId.predTaken
      idEx0.predTarget      := ifId.predTarget
      idEx0.predPhtIdx      := ifId.predPhtIdx
      idEx0.predGhr         := ifId.predGhr
      idEx0.predLocalTaken  := ifId.predLocalTaken
      idEx0.predGshareTaken := ifId.predGshareTaken
      idEx0.predRasSp       := ifId.predRasSp

      idEx1.valid   := dualIssueFire
      idEx1.pc      := ifId.pc1
      idEx1.inst    := ifId.inst1
      idEx1.aluOp   := ctrl1.aluOp
      idEx1.op1Sel  := ctrl1.op1Sel
      idEx1.op2Sel  := ctrl1.op2Sel
      idEx1.rdWen   := ctrl1.rdWen
      idEx1.rs1Addr := rs1Addr1
      idEx1.rs2Addr := rs2Addr1
      idEx1.rdAddr  := rdAddr1
      idEx1.rs1Data := regFile.io.rs1Data1
      idEx1.rs2Data := regFile.io.rs2Data1
      idEx1.imm     := immGen1.io.imm
    }
  }

  // ============================================================
  // Stage 3: EX (Dual Forwarding + Pipe 0 Full EX + Pipe 1 ALU)
  // ============================================================
  val mem0FwdData = Mux(exMem0.ctrl.wbSrc === WbSrc.PC4, exMem0.pc4, exMem0.aluOut)
  val mem0CanFwd  = exMem0.valid && exMem0.ctrl.rdWen && !exMem0.ctrl.memRead && !isMulOp(exMem0.ctrl.mduOp)

  // Priority: exMem1 (youngest) > exMem0 > memWb1 > memWb0 > regFile
  def forwardOperand(rsAddr: UInt, raw: UInt): UInt = {
    val hitM1 = exMem1.valid && exMem1.rdWen && (exMem1.rdAddr =/= 0.U) && (exMem1.rdAddr === rsAddr)
    val hitM0 = mem0CanFwd && (exMem0.rdAddr =/= 0.U) && (exMem0.rdAddr === rsAddr)
    val hitW1 = memWb1.valid && memWb1.rdWen && (memWb1.rdAddr =/= 0.U) && (memWb1.rdAddr === rsAddr)
    val hitW0 = memWb0.valid && memWb0.rdWen && (memWb0.rdAddr =/= 0.U) && (memWb0.rdAddr === rsAddr)
    Mux(
      hitM1,
      exMem1.aluOut,
      Mux(hitM0, mem0FwdData, Mux(hitW1, memWb1.wbData, Mux(hitW0, memWb0.wbData, raw)))
    )
  }

  fwd0Rs1 := forwardOperand(idEx0.rs1Addr, idEx0.rs1Data)
  fwd0Rs2 := forwardOperand(idEx0.rs2Addr, idEx0.rs2Data)
  fwd1Rs1 := forwardOperand(idEx1.rs1Addr, idEx1.rs1Data)
  fwd1Rs2 := forwardOperand(idEx1.rs2Addr, idEx1.rs2Data)

  // Pipe 0 ALU
  val alu0 = Module(new Alu)
  alu0.io.op := idEx0.ctrl.aluOp
  alu0.io.a  := MuxLookup(idEx0.ctrl.op1Sel, fwd0Rs1)(
    Seq(Op1Sel.RS1 -> fwd0Rs1, Op1Sel.PC -> idEx0.pc, Op1Sel.ZERO -> 0.U)
  )
  alu0.io.b := MuxLookup(idEx0.ctrl.op2Sel, fwd0Rs2)(
    Seq(Op2Sel.RS2 -> fwd0Rs2, Op2Sel.IMM -> idEx0.imm)
  )

  // Pipe 1 ALU (parallel second execution unit!)
  val alu1 = Module(new Alu)
  alu1.io.op := idEx1.aluOp
  alu1.io.a  := MuxLookup(idEx1.op1Sel, fwd1Rs1)(
    Seq(Op1Sel.RS1 -> fwd1Rs1, Op1Sel.PC -> idEx1.pc, Op1Sel.ZERO -> 0.U)
  )
  alu1.io.b := MuxLookup(idEx1.op2Sel, fwd1Rs2)(
    Seq(Op2Sel.RS2 -> fwd1Rs2, Op2Sel.IMM -> idEx1.imm)
  )

  // Pipe 0 Pipelined MUL & Iterative DIV
  val ex0IsDiv  = idEx0.valid && isDivOp(idEx0.ctrl.mduOp)
  val mem0IsMul = exMem0.valid && isMulOp(exMem0.ctrl.mduOp)

  val mulPipe = Module(new MulPipe)
  mulPipe.io.stall := memStall
  mulPipe.io.op    := idEx0.ctrl.mduOp
  mulPipe.io.a     := fwd0Rs1
  mulPipe.io.b     := fwd0Rs2

  val divUnit = Module(new DivUnit)
  divUnit.io.flush := false.B

  // Pipe 0 CSR, Privileged Traps & Hardware PMU
  val csrFile = Module(new CsrFile)
  csrFile.io.timerIrq := io.timerIrq

  val exIllegal  = idEx0.valid && !idEx0.ctrl.valid
  val exEcall    = idEx0.valid && idEx0.ctrl.isEcall
  val exEbreak   = idEx0.valid && idEx0.ctrl.isEbreak
  val exSyncTrap = exIllegal || exEcall || exEbreak
  val exMret     = idEx0.valid && idEx0.ctrl.isMret
  val exTimerIrq = idEx0.valid && csrFile.io.timerIrqPending && !exSyncTrap && !exMret && !divUnit.io.busy
  val exTrapAny  = exSyncTrap || exTimerIrq

  val trapCause = Mux(
    exTimerIrq,
    "h80000007".U(32.W),
    Mux(exIllegal, 2.U(32.W), Mux(exEbreak, 3.U(32.W), 11.U(32.W)))
  )
  val trapVal = Mux(exIllegal, idEx0.inst, Mux(exEbreak, idEx0.pc, 0.U(32.W)))

  divUnit.io.reqValid  := ex0IsDiv && !divUnit.io.busy && !memStall && !exTrapAny
  divUnit.io.op        := idEx0.ctrl.mduOp
  divUnit.io.a         := fwd0Rs1
  divUnit.io.b         := fwd0Rs2
  divUnit.io.respReady := !memStall

  exStall := ex0IsDiv && !divUnit.io.respValid && !exTrapAny

  val exIsCsr = idEx0.valid && (idEx0.ctrl.csrOp =/= CsrOp.NONE) && !exTrapAny
  csrFile.io.valid     := exIsCsr && !memStall && !exStall
  csrFile.io.op        := idEx0.ctrl.csrOp
  csrFile.io.addr      := idEx0.inst(31, 20)
  csrFile.io.wdata     := Mux(idEx0.ctrl.csrImm, Cat(0.U(27.W), idEx0.rs1Addr), fwd0Rs1)
  csrFile.io.wen       := (idEx0.ctrl.csrOp === CsrOp.RW) || (idEx0.rs1Addr =/= 0.U)
  csrFile.io.trapTaken := exTrapAny && !memStall && !exStall
  csrFile.io.trapPc    := idEx0.pc
  csrFile.io.trapCause := trapCause
  csrFile.io.trapVal   := trapVal
  csrFile.io.mretTaken := exMret && !memStall && !exStall
  csrFile.io.sretTaken := false.B

  // Pipe 0 Branch resolution
  val brUnit = Module(new BranchUnit)
  brUnit.io.brType := idEx0.ctrl.brType
  brUnit.io.rs1    := fwd0Rs1
  brUnit.io.rs2    := fwd0Rs2

  val exIsBranch = idEx0.valid && (idEx0.ctrl.brType =/= BrType.NONE) && !exTrapAny
  val exIsUncond = (idEx0.ctrl.brType === BrType.JAL) || (idEx0.ctrl.brType === BrType.JALR)
  val exIsCond   = exIsBranch && !exIsUncond

  val rdIsLink  = (idEx0.rdAddr === 1.U) || (idEx0.rdAddr === 5.U)
  val rs1IsLink = (idEx0.rs1Addr === 1.U) || (idEx0.rs1Addr === 5.U)
  val exIsCall  = exIsUncond && rdIsLink
  val exIsRet   = (idEx0.ctrl.brType === BrType.JALR) && !rdIsLink && rs1IsLink

  val actualTaken  = exIsBranch && brUnit.io.taken
  val actualTarget = Mux(idEx0.ctrl.brType === BrType.JALR, Cat(alu0.io.out(31, 1), 0.U(1.W)), alu0.io.out)
  val actualNextPc = Mux(actualTaken, actualTarget, idEx0.pc4)

  val targetMismatch = actualTaken && (actualTarget =/= idEx0.predTarget)
  val dirMismatch    = actualTaken =/= idEx0.predTaken
  val exMispredict   = idEx0.valid && !exTrapAny && !exMret &&
    ((exIsBranch && (dirMismatch || targetMismatch)) || (!exIsBranch && idEx0.predTaken))

  exRedirect := (exTrapAny || exMret || exMispredict) && !memStall && !exStall
  exRedirectPc := Mux(
    exTrapAny,
    csrFile.io.trapTarget,
    Mux(exMret, csrFile.io.mretTarget, actualNextPc)
  )

  bpu.io.updValid       := exIsBranch && !memStall && !exStall
  bpu.io.updPc          := idEx0.pc
  bpu.io.updPc4         := idEx0.pc4
  bpu.io.updIsCond      := exIsCond
  bpu.io.updIsUncond    := exIsUncond
  bpu.io.updIsCall      := exIsCall
  bpu.io.updIsRet       := exIsRet
  bpu.io.updTaken       := actualTaken
  bpu.io.updTarget      := actualTarget
  bpu.io.updPhtIdx      := idEx0.predPhtIdx
  bpu.io.updGhr         := idEx0.predGhr
  bpu.io.updLocalTaken  := idEx0.predLocalTaken
  bpu.io.updGshareTaken := idEx0.predGshareTaken
  bpu.io.updMispred     := exMispredict
  bpu.io.updRasSp       := idEx0.predRasSp

  val ex0Result = Mux(ex0IsDiv, divUnit.io.respData, Mux(exIsCsr, csrFile.io.rdata, alu0.io.out))

  // Connect PMU events (retires up to 2 instructions per cycle!)
  csrFile.io.pmu.instRetire    := memWb0.valid
  csrFile.io.pmu.instRetire2   := memWb1.valid
  csrFile.io.pmu.branchExec    := exIsBranch && !memStall && !exStall
  csrFile.io.pmu.branchMispred := exMispredict && !memStall && !exStall
  csrFile.io.pmu.loadUseStall  := slot0LoadMulDep && !memStall && !exStall && !exRedirect
  csrFile.io.pmu.mduStall      := exStall && !memStall
  csrFile.io.pmu.memStall      := memStall || (!ifInstValid && !ifStallBack && !exRedirect)
  csrFile.io.pmu.icacheMiss    := io.icacheMiss
  csrFile.io.pmu.dcacheMiss    := io.dcacheMiss

  // EX/MEM register update (squash Pipe 1 whenever Pipe 0 redirects or traps!)
  when(!memStall) {
    when(exStall || exTrapAny) {
      exMem0.valid := false.B
      exMem1.valid := false.B
    }.otherwise {
      exMem0.valid     := idEx0.valid
      exMem0.pc        := idEx0.pc
      exMem0.pc4       := idEx0.pc4
      exMem0.inst      := idEx0.inst
      exMem0.ctrl      := idEx0.ctrl
      exMem0.rdAddr    := idEx0.rdAddr
      exMem0.aluOut    := ex0Result
      exMem0.storeData := fwd0Rs2

      exMem1.valid  := idEx1.valid && !exRedirect
      exMem1.pc     := idEx1.pc
      exMem1.inst   := idEx1.inst
      exMem1.rdWen  := idEx1.rdWen
      exMem1.rdAddr := idEx1.rdAddr
      exMem1.aluOut := alu1.io.out
    }
  }

  // ============================================================
  // Stage 4: MEM (Pipe 0 LSU/MUL/FENCE + Pipe 1 ALU passthrough)
  // ============================================================
  val lsu = Module(new LsuAligner)
  lsu.io.addrOffset := exMem0.aluOut(1, 0)
  lsu.io.memWidth   := exMem0.ctrl.memWidth
  lsu.io.isUnsigned := exMem0.ctrl.memUnsig
  lsu.io.storeData  := exMem0.storeData
  lsu.io.busRdata   := io.dmem.respRdata

  val memNeedAccess = exMem0.valid && (exMem0.ctrl.memRead || exMem0.ctrl.memWrite)
  val memIsFence    = exMem0.valid && exMem0.ctrl.isFence
  val dmemPending   = RegInit(false.B)

  io.dmem.reqValid := memNeedAccess && !dmemPending
  io.dmem.reqWrite := exMem0.ctrl.memWrite
  io.dmem.reqAddr  := Cat(exMem0.aluOut(31, 2), 0.U(2.W))
  io.dmem.reqWdata := lsu.io.busWdata
  io.dmem.reqWmask := Mux(exMem0.ctrl.memWrite, lsu.io.busWmask, 0.U)

  io.dcacheFlushReq := memIsFence

  when(io.dmem.reqValid && io.dmem.reqReady && !io.dmem.respValid) {
    dmemPending := true.B
  }.elsewhen(dmemPending && io.dmem.respValid) {
    dmemPending := false.B
  }

  memStall := (memNeedAccess && !io.dmem.respValid) || (memIsFence && !io.dcacheFlushDone)

  val mem0WbData = Mux(
    mem0IsMul,
    mulPipe.io.memOut,
    MuxLookup(exMem0.ctrl.wbSrc, exMem0.aluOut)(
      Seq(
        WbSrc.ALU -> exMem0.aluOut,
        WbSrc.MEM -> lsu.io.loadData,
        WbSrc.PC4 -> exMem0.pc4
      )
    )
  )

  when(memStall) {
    memWb0.valid := false.B
    memWb1.valid := false.B
  }.otherwise {
    memWb0.valid  := exMem0.valid
    memWb0.pc     := exMem0.pc
    memWb0.inst   := exMem0.inst
    memWb0.rdWen  := exMem0.ctrl.rdWen
    memWb0.rdAddr := exMem0.rdAddr
    memWb0.wbData := mem0WbData

    memWb1.valid  := exMem1.valid
    memWb1.pc     := exMem1.pc
    memWb1.inst   := exMem1.inst
    memWb1.rdWen  := exMem1.rdWen
    memWb1.rdAddr := exMem1.rdAddr
    memWb1.wbData := exMem1.aluOut
  }

  // ============================================================
  // Stage 5: WB (Dual Writeback & Dual Commit Debug Trace)
  // ============================================================
  io.dbg.foreach { d =>
    d.valid   := memWb0.valid
    d.pc      := memWb0.pc
    d.inst    := memWb0.inst
    d.rdWen   := memWb0.rdWen && (memWb0.rdAddr =/= 0.U)
    d.rdAddr  := memWb0.rdAddr
    d.rdData  := memWb0.wbData

    d.valid1  := memWb1.valid
    d.pc1     := memWb1.pc
    d.inst1   := memWb1.inst
    d.rdWen1  := memWb1.rdWen && (memWb1.rdAddr =/= 0.U)
    d.rdAddr1 := memWb1.rdAddr
    d.rdData1 := memWb1.wbData
  }
}
