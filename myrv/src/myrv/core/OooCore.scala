package myrv.core

import chisel3._
import chisel3.util._
import myrv.bus.{CommitDebugIO, DMemBus, IMemBus}
import myrv.config.CoreConfig

/**
  * Phase 8b: 2-Wide Out-of-Order Execution RV32IM Core (Data-in-ROB Tomasulo).
  *
  * Microarchitecture:
  *   - Front-End : 2-wide fetch + Tournament BPU + 8-entry Instruction Fetch Queue (IFQ)
  *   - Rename    : 32-entry Register Alias Table (RAT) + 16-entry Reorder Buffer (ROB)
  *   - Dispatch  : Up to 2 instructions/cycle with intra-pair RAW/WAW rename bypass
  *   - Out-of-Order Execution (4 parallel backends, 3-port CDB wakeup & writeback):
  *       * 6-entry ALU/Branch Reservation Station -> Alu0+Branch (CDB0) & Alu1 (CDB1)
  *       * 2-entry MDU Reservation Station        -> 2-cyc Mul / 32-cyc Div (CDB2)
  *       * 4-entry Load/Store Queue (LSQ)         -> Out-of-order loads with Store-to-Load
  *                                                   Forwarding; stores commit at ROB head
  *   - Commit    : Up to 2 in-order commits/cycle to ArchRegFile + dual CommitDebugIO
  *   - Recovery  : 1-cycle exact ROB-head rollback for branch mispredict, traps, MRET & IRQ
  */
class OooCore(val cfg: CoreConfig) extends Module {
  val io = IO(new Bundle {
    val imem            = new IMemBus
    val imemFault       = Input(Bool())
    val dmem            = new DMemBus
    val dmemFault       = Input(Bool())
    val dcacheFlushReq  = Output(Bool())
    val dcacheFlushDone = Input(Bool())
    val icacheMiss      = Input(Bool())
    val dcacheMiss      = Input(Bool())
    val timerIrq        = Input(Bool())
    val satp            = Output(UInt(32.W))
    val privMode        = Output(UInt(2.W))
    val statusSum       = Output(Bool())
    val statusMxr       = Output(Bool())
    val tlbFlush        = Output(Bool())
    val dbg             = if (cfg.enableSimDebug) Some(new CommitDebugIO) else None
  })

  private val IfqEntries   = 8
  private val IfqPtrBits   = log2Ceil(IfqEntries)
  private val RobEntries   = 16
  private val RobTagBits   = log2Ceil(RobEntries)
  private val AluRsEntries = 6
  private val MduRsEntries = 2
  private val LsqEntries   = 4
  private val LsqPtrBits   = log2Ceil(LsqEntries)

  private def isMulOp(op: MduOp.Type): Bool =
    (op === MduOp.MUL) || (op === MduOp.MULH) || (op === MduOp.MULHSU) || (op === MduOp.MULHU)

  private def isDivOp(op: MduOp.Type): Bool =
    (op === MduOp.DIV) || (op === MduOp.DIVU) || (op === MduOp.REM) || (op === MduOp.REMU)

  private def usesRs1(c: CtrlSignals): Bool = {
    val isCondBr = (c.brType =/= BrType.NONE) && (c.brType =/= BrType.JAL) && (c.brType =/= BrType.JALR)
    (c.op1Sel === Op1Sel.RS1) || isCondBr || (c.brType === BrType.JALR)
  }

  private def usesRs2(c: CtrlSignals): Bool = {
    val isCondBr = (c.brType =/= BrType.NONE) && (c.brType =/= BrType.JAL) && (c.brType =/= BrType.JALR)
    val amoUsesRs2 = (c.amoOp =/= AmoOp.NONE) && (c.amoOp =/= AmoOp.LR)
    (c.op2Sel === Op2Sel.RS2) || c.memWrite || isCondBr || amoUsesRs2
  }

  val bpu = Module(new Bpu(cfg, dualQuery = true))

  // ============================================================
  // Data Structures (IFQ, ROB, RAT, ArchRegFile, RS, LSQ)
  // ============================================================
  class IfqEntry extends Bundle {
    val pc              = UInt(32.W)
    val pc4             = UInt(32.W)
    val inst            = UInt(32.W)
    val fetchFault      = Bool()
    val predTaken       = Bool()
    val predTarget      = UInt(32.W)
    val predPhtIdx      = UInt(bpu.phtBits.W)
    val predGhr         = UInt(bpu.phtBits.W)
    val predLocalTaken  = Bool()
    val predGshareTaken = Bool()
    val predRasSp       = UInt(bpu.rasBits.W)
  }

  class RobEntry extends Bundle {
    val valid           = Bool()
    val done            = Bool()
    val pc              = UInt(32.W)
    val pc4             = UInt(32.W)
    val inst            = UInt(32.W)
    val rdWen           = Bool()
    val rdAddr          = UInt(5.W)
    val value           = UInt(32.W)

    // Memory flags
    val isLoad          = Bool()
    val isStore         = Bool()

    // Branch / BPU metadata
    val isBranch        = Bool()
    val isCond          = Bool()
    val isUncond        = Bool()
    val isCall          = Bool()
    val isRet           = Bool()
    val predTaken       = Bool()
    val predTarget      = UInt(32.W)
    val predPhtIdx      = UInt(bpu.phtBits.W)
    val predGhr         = UInt(bpu.phtBits.W)
    val predLocalTaken  = Bool()
    val predGshareTaken = Bool()
    val predRasSp       = UInt(bpu.rasBits.W)
    val actualTaken     = Bool()
    val actualTarget    = UInt(32.W)
    val mispred         = Bool()
    val redirectPc      = UInt(32.W)

    // Serializing / System flags
    val isCsr           = Bool()
    val csrOp           = CsrOp()
    val csrImm          = Bool()
    val csrAddr         = UInt(12.W)
    val csrRs1Addr      = UInt(5.W)
    val isAmo           = Bool()
    val amoOp           = AmoOp()
    val isFence         = Bool()
    val isSfenceVma     = Bool()
    val isEcall         = Bool()
    val isTrap          = Bool()
    val trapCause       = UInt(32.W)
    val trapVal         = UInt(32.W)
    val isMret          = Bool()
    val isSret          = Bool()
  }

  class AluRsEntry extends Bundle {
    val valid      = Bool()
    val robTag     = UInt(RobTagBits.W)
    val pc         = UInt(32.W)
    val pc4        = UInt(32.W)
    val aluOp      = AluOp()
    val op1Sel     = Op1Sel()
    val op2Sel     = Op2Sel()
    val wbSrc      = WbSrc()
    val brType     = BrType()
    val predTaken  = Bool()
    val predTarget = UInt(32.W)
    val imm        = UInt(32.W)
    val s1Ready    = Bool()
    val s1Tag      = UInt(RobTagBits.W)
    val s1Val      = UInt(32.W)
    val s2Ready    = Bool()
    val s2Tag      = UInt(RobTagBits.W)
    val s2Val      = UInt(32.W)
  }

  class MduRsEntry extends Bundle {
    val valid   = Bool()
    val robTag  = UInt(RobTagBits.W)
    val mduOp   = MduOp()
    val s1Ready = Bool()
    val s1Tag   = UInt(RobTagBits.W)
    val s1Val   = UInt(32.W)
    val s2Ready = Bool()
    val s2Tag   = UInt(RobTagBits.W)
    val s2Val   = UInt(32.W)
  }

  class LsqEntry extends Bundle {
    val valid    = Bool()
    val robTag   = UInt(RobTagBits.W)
    val isStore  = Bool()
    val memWidth = MemWidth()
    val memUnsig = Bool()
    val imm      = UInt(32.W)
    val s1Ready  = Bool()
    val s1Tag    = UInt(RobTagBits.W)
    val s1Val    = UInt(32.W)
    val s2Ready  = Bool()
    val s2Tag    = UInt(RobTagBits.W)
    val s2Val    = UInt(32.W)
    val issued   = Bool()
    val done     = Bool()
  }

  // Front-end & Core State Registers
  val pc       = RegInit(cfg.resetPC.U(32.W))
  val ifq      = RegInit(VecInit(Seq.fill(IfqEntries)(0.U.asTypeOf(new IfqEntry))))
  val ifqHead  = RegInit(0.U(IfqPtrBits.W))
  val ifqTail  = RegInit(0.U(IfqPtrBits.W))
  val ifqCount = RegInit(0.U((IfqPtrBits + 1).W))

  val rob      = RegInit(VecInit(Seq.fill(RobEntries)(0.U.asTypeOf(new RobEntry))))
  val robHead  = RegInit(0.U(RobTagBits.W))
  val robTail  = RegInit(0.U(RobTagBits.W))
  val robCount = RegInit(0.U((RobTagBits + 1).W))

  val ratValid = RegInit(VecInit(Seq.fill(32)(false.B)))
  val ratTag   = RegInit(VecInit(Seq.fill(32)(0.U(RobTagBits.W))))

  val archRegs = Module(new DualRegFile)

  val aluRs = RegInit(VecInit(Seq.fill(AluRsEntries)(0.U.asTypeOf(new AluRsEntry))))
  val mduRs = RegInit(VecInit(Seq.fill(MduRsEntries)(0.U.asTypeOf(new MduRsEntry))))

  val lsq      = RegInit(VecInit(Seq.fill(LsqEntries)(0.U.asTypeOf(new LsqEntry))))
  val lsqHead  = RegInit(0.U(LsqPtrBits.W))
  val lsqTail  = RegInit(0.U(LsqPtrBits.W))
  val lsqCount = RegInit(0.U((LsqPtrBits + 1).W))

  // Dedicated 1-entry CSR operand tracker (CSRs serialize at dispatch)
  val csrPendValid = RegInit(false.B)
  val csrPendReady = RegInit(false.B)
  val csrPendTag   = RegInit(0.U(RobTagBits.W))
  val csrPendVal   = RegInit(0.U(32.W))

  // Dedicated 1-entry RV32A Atomic operand tracker & LR/SC reservation register
  val amoPendValid = RegInit(false.B)
  val amoS1Rdy     = RegInit(false.B)
  val amoS1Tag     = RegInit(0.U(RobTagBits.W))
  val amoS1Val     = RegInit(0.U(32.W))
  val amoS2Rdy     = RegInit(false.B)
  val amoS2Tag     = RegInit(0.U(RobTagBits.W))
  val amoS2Val     = RegInit(0.U(32.W))
  val lrValid      = RegInit(false.B)
  val lrAddr       = RegInit(0.U(30.W))

  // Global ROB-head rollback signals (forward declarations)
  val robFlush        = Wire(Bool())
  val robFlushPreDmem = Wire(Bool()) // excludes dmem.respValid-dependent faults (prevents SB comb loop)
  val robFlushPc      = Wire(UInt(32.W))
  val sv32Active      = Wire(Bool())

  // 3-Port Common Data Bus (CDB0 = Alu0/Br, CDB1 = Alu1, CDB2 = Lsu/Mdu)
  val cdb0Valid = Wire(Bool())
  val cdb0Tag   = Wire(UInt(RobTagBits.W))
  val cdb0Val   = Wire(UInt(32.W))

  val cdb1Valid = Wire(Bool())
  val cdb1Tag   = Wire(UInt(RobTagBits.W))
  val cdb1Val   = Wire(UInt(32.W))

  val cdb2Valid = Wire(Bool())
  val cdb2Tag   = Wire(UInt(RobTagBits.W))
  val cdb2Val   = Wire(UInt(32.W))

  // Forward declarations for serializing ROB-head commit wakeups (CSR & RV32A AMO/LR/SC)
  val commit0Csr = Wire(Bool())
  val commit0Amo = Wire(Bool())
  val commit0Val = Wire(UInt(32.W))

  // ============================================================
  // Stage 1: IF (2-Wide Streaming Fetch -> 8-Entry IFQ)
  // ============================================================
  val imemPending  = RegInit(false.B)
  val imemDiscard  = RegInit(false.B)
  val imemBufValid = RegInit(false.B)
  val imemBufData0 = RegInit(0.U(32.W))
  val imemBufData1 = RegInit(0.U(32.W))
  val imemBufS1V   = RegInit(false.B)
  val imemBufFault = RegInit(false.B)

  // Need at least 2 free slots in IFQ to accept a dual fetch packet
  val ifqCanPush = ifqCount <= (IfqEntries - 2).U
  val ifStall    = !ifqCanPush

  val pc4 = pc + 4.U
  val pc8 = pc + 8.U
  bpu.io.queryPc := pc

  val imemNormalReq = !imemPending && !imemBufValid && !ifStall && !robFlush
  val imemStreamReq = imemPending && io.imem.respValid && !imemDiscard && !ifStall && !robFlush

  val imemSameCycleResp = imemNormalReq && io.imem.reqReady && io.imem.respValid
  val imemLateResp      = imemPending && io.imem.respValid && !imemDiscard
  val ifInstValid       = imemBufValid || imemSameCycleResp || imemLateResp

  val ifInst0      = Mux(imemBufValid, imemBufData0, io.imem.respData)
  val ifInst1      = Mux(imemBufValid, imemBufData1, io.imem.respData1)
  val ifFetchFault = Mux(imemBufValid, imemBufFault, io.imemFault)
  val ifSlot1Avail = Mux(imemBufValid, imemBufS1V, io.imem.respSlot1Valid) && !ifFetchFault &&
    (!sv32Active || (pc(11, 2) =/= "h3ff".U))

  val fetchDual   = ifSlot1Avail && !bpu.io.predTaken
  val slot1Taken  = fetchDual && bpu.io.predTaken1.get
  val nextPcPred  = Mux(
    ifFetchFault,
    pc4,
    Mux(bpu.io.predTaken, bpu.io.predTarget, Mux(slot1Taken, bpu.io.predTarget1.get, Mux(fetchDual, pc8, pc4)))
  )

  io.imem.reqValid := imemNormalReq || imemStreamReq
  io.imem.reqAddr  := Mux(imemStreamReq, nextPcPred, pc)

  val ifAdvance = ifInstValid && !ifStall && !robFlush
  bpu.io.queryFire := ifAdvance
  bpu.io.queryFire1.get := ifAdvance && fetchDual

  when(robFlush) {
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
      }.elsewhen(ifStall) {
        imemPending  := false.B
        imemBufValid := true.B
        imemBufData0 := io.imem.respData
        imemBufData1 := io.imem.respData1
        imemBufS1V   := io.imem.respSlot1Valid
        imemBufFault := io.imemFault
      }.otherwise {
        imemPending := imemStreamReq && io.imem.reqReady
      }
    }
    when(imemBufValid && !ifStall) {
      imemBufValid := false.B
    }
  }

  val ifPushCnt = Mux(ifAdvance, Mux(fetchDual, 2.U(2.W), 1.U(2.W)), 0.U(2.W))

  // ============================================================
  // Stage 2: Decode, Register Rename (RAT) & 2-Wide Dispatch
  // ============================================================
  val ifqEntry0 = ifq(ifqHead)
  val ifqEntry1 = ifq(ifqHead + 1.U)

  val dec0 = Module(new Decoder)
  dec0.io.inst := ifqEntry0.inst
  val ctrl0 = dec0.io.ctrl

  val dec1 = Module(new Decoder)
  dec1.io.inst := ifqEntry1.inst
  val ctrl1 = dec1.io.ctrl

  val immGen0 = Module(new ImmGen)
  immGen0.io.inst    := ifqEntry0.inst
  immGen0.io.immType := ctrl0.immType

  val immGen1 = Module(new ImmGen)
  immGen1.io.inst    := ifqEntry1.inst
  immGen1.io.immType := ctrl1.immType

  val rs1_0 = ifqEntry0.inst(19, 15)
  val rs2_0 = ifqEntry0.inst(24, 20)
  val rd_0  = ifqEntry0.inst(11, 7)

  val rs1_1 = ifqEntry1.inst(19, 15)
  val rs2_1 = ifqEntry1.inst(24, 20)
  val rd_1  = ifqEntry1.inst(11, 7)

  archRegs.io.rs1Addr0 := rs1_0
  archRegs.io.rs2Addr0 := rs2_0
  archRegs.io.rs1Addr1 := rs1_1
  archRegs.io.rs2Addr1 := rs2_1

  // Classify dispatch destinations
  def isSerial(c: CtrlSignals): Bool =
    !c.valid || (c.csrOp =/= CsrOp.NONE) || (c.amoOp =/= AmoOp.NONE) ||
      c.isFence || c.isSfenceVma || c.isEcall || c.isEbreak || c.isMret || c.isSret

  def isMem(c: CtrlSignals): Bool = c.valid && (c.memRead || c.memWrite)
  def isMdu(c: CtrlSignals): Bool = c.valid && (c.mduOp =/= MduOp.NONE)
  def isAlu(c: CtrlSignals): Bool = c.valid && !isSerial(c) && !isMem(c) && !isMdu(c)

  val d0Serial = isSerial(ctrl0) || ifqEntry0.fetchFault
  val d0Mem    = isMem(ctrl0) && !ifqEntry0.fetchFault
  val d0Mdu    = isMdu(ctrl0) && !ifqEntry0.fetchFault
  val d0Alu    = isAlu(ctrl0) && !ifqEntry0.fetchFault

  val d1Serial = isSerial(ctrl1) || ifqEntry1.fetchFault
  val d1Mem    = isMem(ctrl1) && !ifqEntry1.fetchFault
  val d1Mdu    = isMdu(ctrl1) && !ifqEntry1.fetchFault
  val d1Alu    = isAlu(ctrl1) && !ifqEntry1.fetchFault

  // Find up to 2 free slots in AluRs and MduRs
  val aluFreeMask  = VecInit(aluRs.map(!_.valid)).asUInt
  val aluHasFree0  = aluFreeMask.orR
  val aluFreeIdx0  = PriorityEncoder(aluFreeMask)
  val aluFreeMask1 = aluFreeMask & (~UIntToOH(aluFreeIdx0, AluRsEntries))
  val aluHasFree1  = aluFreeMask1.orR
  val aluFreeIdx1  = PriorityEncoder(aluFreeMask1)

  val mduFreeMask  = VecInit(mduRs.map(!_.valid)).asUInt
  val mduHasFree0  = mduFreeMask.orR
  val mduFreeIdx0  = PriorityEncoder(mduFreeMask)
  val mduFreeMask1 = mduFreeMask & (~UIntToOH(mduFreeIdx0, MduRsEntries))
  val mduHasFree1  = mduFreeMask1.orR
  val mduFreeIdx1  = PriorityEncoder(mduFreeMask1)

  val robFree = RobEntries.U - robCount
  val lsqFree = LsqEntries.U - lsqCount

  val d0HasRs = Mux(
    d0Alu,
    aluHasFree0,
    Mux(d0Mdu, mduHasFree0, Mux(d0Mem, lsqFree >= 1.U, !csrPendValid && !amoPendValid))
  )

  val d0Valid = !robFlush && (ifqCount >= 1.U) && (robFree >= 1.U) && d0HasRs

  // d1 co-dispatches when non-serializing (neither d0 nor d1) and RS/LSQ/ROB resources allow both!
  val d1AluOk = Mux(d0Alu, aluHasFree1, aluHasFree0)
  val d1MduOk = Mux(d0Mdu, mduHasFree1, mduHasFree0)
  val d1MemOk = Mux(d0Mem, lsqFree >= 2.U, lsqFree >= 1.U)
  val d1HasRs = Mux(d1Alu, d1AluOk, Mux(d1Mdu, d1MduOk, Mux(d1Mem, d1MemOk, false.B)))

  val d1Valid = d0Valid && (ifqCount >= 2.U) && (robFree >= 2.U) && !d0Serial && !d1Serial && d1HasRs

  val dispCnt = Mux(d1Valid, 2.U(2.W), Mux(d0Valid, 1.U(2.W), 0.U(2.W)))

  val dispTag0 = robTail
  val dispTag1 = robTail + 1.U

  // Helper: Resolve operand (ready, tag, value) checking ArchRegFile, RAT, ROB, CDBs & CSR commit!
  def resolveOp(rs: UInt, archVal: UInt, needed: Bool): (Bool, UInt, UInt) = {
    val isZero   = (rs === 0.U) || !needed
    val renamed  = ratValid(rs)
    val tag      = ratTag(rs)
    val hitCdb0  = cdb0Valid && (cdb0Tag === tag)
    val hitCdb1  = cdb1Valid && (cdb1Tag === tag)
    val hitCdb2  = cdb2Valid && (cdb2Tag === tag)
    val hitSer   = (commit0Csr || commit0Amo) && (robHead === tag)
    val robDone  = rob(tag).done

    val ready = isZero || !renamed || hitCdb0 || hitCdb1 || hitCdb2 || hitSer || robDone
    val value = Mux(
      isZero,
      0.U(32.W),
      Mux(
        !renamed,
        archVal,
        Mux(
          hitCdb0,
          cdb0Val,
          Mux(hitCdb1, cdb1Val, Mux(hitCdb2, cdb2Val, Mux(hitSer, commit0Val, rob(tag).value)))
        )
      )
    )
    (ready, tag, value)
  }

  val (d0S1Rdy, d0S1Tag, d0S1Val) = resolveOp(rs1_0, archRegs.io.rs1Data0, usesRs1(ctrl0) || (ctrl0.csrOp =/= CsrOp.NONE && !ctrl0.csrImm))
  val (d0S2Rdy, d0S2Tag, d0S2Val) = resolveOp(rs2_0, archRegs.io.rs2Data0, usesRs2(ctrl0))

  val (rawD1S1Rdy, rawD1S1Tag, rawD1S1Val) = resolveOp(rs1_1, archRegs.io.rs1Data1, usesRs1(ctrl1))
  val (rawD1S2Rdy, rawD1S2Tag, rawD1S2Val) = resolveOp(rs2_1, archRegs.io.rs2Data1, usesRs2(ctrl1))

  // Intra-pair RAW rename bypass from disp0 -> disp1
  val d0WritesRd = ctrl0.valid && ctrl0.rdWen && (rd_0 =/= 0.U)
  val d1S1Dep0   = d0WritesRd && usesRs1(ctrl1) && (rs1_1 === rd_0)
  val d1S2Dep0   = d0WritesRd && usesRs2(ctrl1) && (rs2_1 === rd_0)

  val d1S1Rdy = Mux(d1S1Dep0, false.B, rawD1S1Rdy)
  val d1S1Tag = Mux(d1S1Dep0, dispTag0, rawD1S1Tag)
  val d1S1Val = rawD1S1Val

  val d1S2Rdy = Mux(d1S2Dep0, false.B, rawD1S2Rdy)
  val d1S2Tag = Mux(d1S2Dep0, dispTag0, rawD1S2Tag)
  val d1S2Val = rawD1S2Val

  // ============================================================
  // Stage 3A: Out-of-Order ALU / Branch Execution (2 Parallel Pipes!)
  // ============================================================
  val aluReadyMask = VecInit(aluRs.map(e => e.valid && e.s1Ready && e.s2Ready)).asUInt
  val aluIssue0    = aluReadyMask.orR && !robFlush
  val aluSel0      = PriorityEncoder(aluReadyMask)

  val aluOnlyReadyMask = VecInit(
    aluRs.zipWithIndex.map { case (e, idx) =>
      e.valid && e.s1Ready && e.s2Ready && (e.brType === BrType.NONE) && (idx.U =/= aluSel0)
    }
  ).asUInt
  val aluIssue1 = aluIssue0 && aluOnlyReadyMask.orR
  val aluSel1   = PriorityEncoder(aluOnlyReadyMask)

  val issueE0 = aluRs(aluSel0)
  val issueE1 = aluRs(aluSel1)

  val alu0 = Module(new Alu)
  alu0.io.op := issueE0.aluOp
  alu0.io.a  := MuxLookup(issueE0.op1Sel, issueE0.s1Val)(
    Seq(Op1Sel.RS1 -> issueE0.s1Val, Op1Sel.PC -> issueE0.pc, Op1Sel.ZERO -> 0.U)
  )
  alu0.io.b := MuxLookup(issueE0.op2Sel, issueE0.s2Val)(
    Seq(Op2Sel.RS2 -> issueE0.s2Val, Op2Sel.IMM -> issueE0.imm)
  )

  val brUnit = Module(new BranchUnit)
  brUnit.io.brType := issueE0.brType
  brUnit.io.rs1    := issueE0.s1Val
  brUnit.io.rs2    := issueE0.s2Val

  val e0IsBr       = issueE0.brType =/= BrType.NONE
  val e0Taken      = e0IsBr && brUnit.io.taken
  val e0Target     = Mux(issueE0.brType === BrType.JALR, Cat(alu0.io.out(31, 1), 0.U(1.W)), alu0.io.out)
  val e0NextPc     = Mux(e0Taken, e0Target, issueE0.pc4)
  val e0Mispred    = (e0IsBr && ((e0Taken =/= issueE0.predTaken) || (e0Taken && (e0Target =/= issueE0.predTarget)))) ||
    (!e0IsBr && issueE0.predTaken)

  val alu1 = Module(new Alu)
  alu1.io.op := issueE1.aluOp
  alu1.io.a  := MuxLookup(issueE1.op1Sel, issueE1.s1Val)(
    Seq(Op1Sel.RS1 -> issueE1.s1Val, Op1Sel.PC -> issueE1.pc, Op1Sel.ZERO -> 0.U)
  )
  alu1.io.b := MuxLookup(issueE1.op2Sel, issueE1.s2Val)(
    Seq(Op2Sel.RS2 -> issueE1.s2Val, Op2Sel.IMM -> issueE1.imm)
  )

  cdb0Valid := aluIssue0
  cdb0Tag   := issueE0.robTag
  cdb0Val   := Mux(issueE0.wbSrc === WbSrc.PC4, issueE0.pc4, alu0.io.out)

  cdb1Valid := aluIssue1
  cdb1Tag   := issueE1.robTag
  cdb1Val   := alu1.io.out

  // ============================================================
  // Stage 3B: Out-of-Order MDU Execution (2-Cycle MUL + 32-Cycle DIV)
  // ============================================================
  object MduState extends ChiselEnum {
    val sIdle, sMulPipe, sDivWait, sDone = Value
  }
  val mduState   = RegInit(MduState.sIdle)
  val mduTagReg  = RegInit(0.U(RobTagBits.W))
  val mduResReg  = RegInit(0.U(32.W))
  val mulAReg    = RegInit(0.S(33.W))
  val mulBReg    = RegInit(0.S(33.W))
  val mulHighReg = RegInit(false.B)

  val divUnit = Module(new DivUnit)
  divUnit.io.flush     := robFlush
  divUnit.io.reqValid  := false.B
  divUnit.io.op        := MduOp.NONE
  divUnit.io.a         := 0.U
  divUnit.io.b         := 0.U
  divUnit.io.respReady := (mduState === MduState.sDivWait) || robFlush

  val mduReadyMask = VecInit(mduRs.map(e => e.valid && e.s1Ready && e.s2Ready)).asUInt
  val mduCanIssue  = (mduState === MduState.sIdle) && mduReadyMask.orR && !robFlush
  val mduSel       = PriorityEncoder(mduReadyMask)
  val mduIssueE    = mduRs(mduSel)

  val mduCdbValid  = (mduState === MduState.sDone) && !robFlush
  val lsuCdbValid  = Wire(Bool())
  val lsuCdbTag    = Wire(UInt(RobTagBits.W))
  val lsuCdbVal    = Wire(UInt(32.W))
  val mduCdbGrant  = mduCdbValid && !lsuCdbValid

  when(robFlush) {
    mduState := MduState.sIdle
  }.otherwise {
    switch(mduState) {
      is(MduState.sIdle) {
        when(mduCanIssue) {
          mduTagReg := mduIssueE.robTag
          when(isMulOp(mduIssueE.mduOp)) {
            val aSig = (mduIssueE.mduOp === MduOp.MULH) || (mduIssueE.mduOp === MduOp.MULHSU)
            val bSig = (mduIssueE.mduOp === MduOp.MULH)
            mulAReg    := Cat(Mux(aSig, mduIssueE.s1Val(31), 0.U(1.W)), mduIssueE.s1Val).asSInt
            mulBReg    := Cat(Mux(bSig, mduIssueE.s2Val(31), 0.U(1.W)), mduIssueE.s2Val).asSInt
            mulHighReg := (mduIssueE.mduOp =/= MduOp.MUL)
            mduState   := MduState.sMulPipe
          }.otherwise {
            divUnit.io.reqValid := true.B
            divUnit.io.op       := mduIssueE.mduOp
            divUnit.io.a        := mduIssueE.s1Val
            divUnit.io.b        := mduIssueE.s2Val
            mduState            := MduState.sDivWait
          }
        }
      }
      is(MduState.sMulPipe) {
        val prod = (mulAReg * mulBReg).asUInt
        mduResReg := Mux(mulHighReg, prod(63, 32), prod(31, 0))
        mduState  := MduState.sDone
      }
      is(MduState.sDivWait) {
        when(divUnit.io.respValid) {
          mduResReg := divUnit.io.respData
          mduState  := MduState.sDone
        }
      }
      is(MduState.sDone) {
        when(mduCdbGrant) {
          mduState := MduState.sIdle
        }
      }
    }
  }

  // ============================================================
  // Stage 3C: Out-of-Order Load/Store Queue (LSQ) + DMem Interface
  // ============================================================
  val lsuStoreAligner = Module(new LsuAligner)
  val lsuLoadAligner  = Module(new LsuAligner)

  // Track in-flight DMem operation (either ROB-head committing store or speculative load)
  object DmemState extends ChiselEnum {
    val dIdle, dLoadWait, dStoreCommitWait = Value
  }
  val dmemState       = RegInit(DmemState.dIdle)
  val dmemLoadLsqIdx  = RegInit(0.U(LsqPtrBits.W))
  val dmemLoadRobTag  = RegInit(0.U(RobTagBits.W))
  val dmemLoadVa      = RegInit(0.U(32.W))
  val dmemLoadOff     = RegInit(0.U(2.W))
  val dmemLoadWidth   = RegInit(MemWidth.WORD)
  val dmemLoadUnsig   = RegInit(false.B)
  val dmemLoadDiscard = RegInit(false.B)

  // 1. Store address/data resolution (marks ROB store entry done as soon as s1 & s2 ready)
  val storeResolveMask = VecInit(lsq.map(e => e.valid && e.isStore && !e.done && e.s1Ready && e.s2Ready)).asUInt
  val storeResolveFire = storeResolveMask.orR && !robFlush
  val storeResolveIdx  = PriorityEncoder(storeResolveMask)
  val storeResolveTag  = lsq(storeResolveIdx).robTag

  // 2. ROB-head committing Store (highest priority on DMem!)
  val headRob         = rob(robHead)
  val headLsq         = lsq(lsqHead)
  val commitStoreWant = !robFlushPreDmem && headRob.valid && headRob.done && headRob.isStore &&
    (dmemState === DmemState.dIdle)

  val headStoreAddr = headLsq.s1Val + headLsq.imm
  lsuStoreAligner.io.addrOffset := headStoreAddr(1, 0)
  lsuStoreAligner.io.memWidth   := headLsq.memWidth
  lsuStoreAligner.io.isUnsigned := false.B
  lsuStoreAligner.io.storeData  := headLsq.s2Val
  lsuStoreAligner.io.busRdata   := 0.U

  // 3. Out-of-Order Load Selection (oldest unissued load with no unresolved older store)
  // Scan LSQ entries in age order: slot(k) = lsqHead + k
  val lsqAgeValid   = (0 until LsqEntries).map(k => lsq(lsqHead + k.U(LsqPtrBits.W)).valid)
  val lsqAgeIsStore = (0 until LsqEntries).map(k => lsq(lsqHead + k.U(LsqPtrBits.W)).isStore)
  val lsqAgeStReady = (0 until LsqEntries).map { k =>
    val e = lsq(lsqHead + k.U(LsqPtrBits.W))
    e.s1Ready && e.s2Ready
  }
  val lsqAgeAddr = (0 until LsqEntries).map { k =>
    val e = lsq(lsqHead + k.U(LsqPtrBits.W))
    e.s1Val + e.imm
  }

  // Determine eligibility for each age position k = 0..LsqEntries-1
  val loadCandCanFwd = Wire(Vec(LsqEntries, Bool()))
  val loadCandCanMem = Wire(Vec(LsqEntries, Bool()))
  val loadCandFwdVal = Wire(Vec(LsqEntries, UInt(32.W)))

  for (k <- 0 until LsqEntries) {
    val idx      = lsqHead + k.U(LsqPtrBits.W)
    val e        = lsq(idx)
    val loadAddr = lsqAgeAddr(k)
    val loadWord = Cat(loadAddr(31, 2), 0.U(2.W))
    val isMmio   = !loadAddr(31) && !sv32Active

    // Check all strictly older entries j < k
    var olderStoreUnresolved = false.B
    var fwdMask: UInt        = 0.U(4.W)
    var fwdBytes: Seq[UInt]  = Seq.fill(4)(0.U(8.W))

    for (j <- 0 until k) {
      val oIdx = lsqHead + j.U(LsqPtrBits.W)
      val oE   = lsq(oIdx)
      val oSt  = oE.valid && oE.isStore
      olderStoreUnresolved = olderStoreUnresolved || (oSt && !(oE.s1Ready && oE.s2Ready))

      val oAddr = lsqAgeAddr(j)
      val oWord = Cat(oAddr(31, 2), 0.U(2.W))
      val oOff  = oAddr(1, 0)
      val oByteM = (1.U(4.W) << oOff)(3, 0)
      val oHalfM = Mux(oOff(1), "b1100".U(4.W), "b0011".U(4.W))
      val oWmask = MuxLookup(oE.memWidth, "b1111".U(4.W))(
        Seq(MemWidth.BYTE -> oByteM, MemWidth.HALF -> oHalfM, MemWidth.WORD -> "b1111".U(4.W))
      )
      val oShift = Cat(oOff, 0.U(3.W))
      val oWdata = MuxLookup(oE.memWidth, oE.s2Val)(
        Seq(
          MemWidth.BYTE -> (oE.s2Val(7, 0) << oShift)(31, 0),
          MemWidth.HALF -> Mux(oOff(1), Cat(oE.s2Val(15, 0), 0.U(16.W)), oE.s2Val),
          MemWidth.WORD -> oE.s2Val
        )
      )
      val hit = oSt && (oE.s1Ready && oE.s2Ready) && (oWord === loadWord)
      fwdMask = fwdMask | Mux(hit, oWmask, 0.U(4.W))
      fwdBytes = (0 until 4).map { b =>
        Mux(hit && oWmask(b), oWdata((b + 1) * 8 - 1, b * 8), fwdBytes(b))
      }
    }

    val baseReady  = e.valid && !e.isStore && !e.issued && !e.done && e.s1Ready
    val mmioSafe   = !isMmio || (e.robTag === robHead)
    val fullFwd    = (fwdMask === "b1111".U) && !isMmio
    val noConflict = (fwdMask === 0.U)

    loadCandCanFwd(k) := baseReady && !olderStoreUnresolved && fullFwd
    loadCandCanMem(k) := baseReady && !olderStoreUnresolved && noConflict && mmioSafe
    loadCandFwdVal(k) := Cat(fwdBytes.reverse)
  }

  val anyLoadFwd  = loadCandCanFwd.asUInt.orR && !robFlushPreDmem
  val loadFwdAge  = PriorityEncoder(loadCandCanFwd.asUInt)
  val loadFwdIdx  = lsqHead + loadFwdAge
  val loadFwdE    = lsq(loadFwdIdx)
  val loadFwdAddr = loadFwdE.s1Val + loadFwdE.imm

  // 4. ROB-Head RV32A Atomic Execution FSM (LR.W / SC.W / AMO*.W)
  object AmoState extends ChiselEnum {
    val aIdle, aReadWait, aWriteReq, aWriteWait = Value
  }
  val amoState  = RegInit(AmoState.aIdle)
  val amoOldVal = RegInit(0.U(32.W))
  val amoAlu    = Module(new AmoAlu)
  amoAlu.io.op     := headRob.amoOp
  amoAlu.io.oldVal := amoOldVal
  amoAlu.io.rs2Val := amoS2Val

  val headIsAmo = !robFlushPreDmem && headRob.valid && headRob.isAmo && amoPendValid && amoS1Rdy && amoS2Rdy
  val amoWordAddr = Cat(amoS1Val(31, 2), 0.U(2.W))
  val amoDone       = WireDefault(false.B)
  val amoRes        = WireDefault(0.U(32.W))
  val amoPageFault  = WireDefault(false.B)
  val amoFaultCause = WireDefault(15.U(32.W))

  val anyLoadMem  = !commitStoreWant && !headIsAmo && (amoState === AmoState.aIdle) &&
    (dmemState === DmemState.dIdle) && !anyLoadFwd && loadCandCanMem.asUInt.orR && !robFlushPreDmem
  val loadMemAge  = PriorityEncoder(loadCandCanMem.asUInt)
  val loadMemIdx  = lsqHead + loadMemAge
  val loadMemE    = lsq(loadMemIdx)
  val loadMemAddr = loadMemE.s1Val + loadMemE.imm

  // Drive DMem bus
  val storeCommitDone = WireDefault(false.B)
  val storePageFault  = WireDefault(false.B)
  val loadDmemDone    = WireDefault(false.B)
  val loadPageFault   = WireDefault(false.B)

  io.dmem.reqValid := false.B
  io.dmem.reqWrite := false.B
  io.dmem.reqAddr  := 0.U
  io.dmem.reqWdata := 0.U
  io.dmem.reqWmask := 0.U

  when(dmemState === DmemState.dIdle) {
    when(amoState =/= AmoState.aIdle) {
      switch(amoState) {
        is(AmoState.aReadWait) {
          when(io.dmem.respValid) {
            when(io.dmemFault) {
              amoPageFault  := true.B
              amoFaultCause := Mux(headRob.amoOp === AmoOp.LR, 13.U(32.W), 15.U(32.W))
              amoState      := AmoState.aIdle
            }.elsewhen(headRob.amoOp === AmoOp.LR) {
              amoDone  := true.B
              amoRes   := io.dmem.respRdata
              lrValid  := true.B
              lrAddr   := amoS1Val(31, 2)
              amoState := AmoState.aIdle
            }.otherwise {
              amoOldVal := io.dmem.respRdata
              amoState  := AmoState.aWriteReq
            }
          }
        }
        is(AmoState.aWriteReq) {
          io.dmem.reqValid := true.B
          io.dmem.reqWrite := true.B
          io.dmem.reqAddr  := amoWordAddr
          io.dmem.reqWdata := amoAlu.io.newVal
          io.dmem.reqWmask := "b1111".U(4.W)
          when(io.dmem.reqReady) {
            when(lrValid && (lrAddr === amoS1Val(31, 2))) {
              lrValid := false.B
            }
            when(io.dmem.respValid) {
              amoDone  := true.B
              amoRes   := amoOldVal
              amoState := AmoState.aIdle
            }.otherwise {
              amoState := AmoState.aWriteWait
            }
          }
        }
        is(AmoState.aWriteWait) {
          when(io.dmem.respValid) {
            when(io.dmemFault) {
              amoPageFault  := true.B
              amoFaultCause := 15.U(32.W)
              amoState      := AmoState.aIdle
            }.otherwise {
              amoDone  := true.B
              amoRes   := amoOldVal
              amoState := AmoState.aIdle
            }
          }
        }
      }
    }.elsewhen(headIsAmo) {
      when(headRob.amoOp === AmoOp.SC) {
        val scOk = lrValid && (lrAddr === amoS1Val(31, 2))
        when(!scOk) {
          amoDone := true.B
          amoRes  := 1.U(32.W)
          lrValid := false.B
        }.otherwise {
          io.dmem.reqValid := true.B
          io.dmem.reqWrite := true.B
          io.dmem.reqAddr  := amoWordAddr
          io.dmem.reqWdata := amoS2Val
          io.dmem.reqWmask := "b1111".U(4.W)
          when(io.dmem.reqReady) {
            lrValid := false.B
            when(io.dmem.respValid) {
              amoDone := true.B
              amoRes  := 0.U(32.W)
            }.otherwise {
              amoOldVal := 0.U(32.W)
              amoState  := AmoState.aWriteWait
            }
          }
        }
      }.otherwise {
        // LR.W or AMO*.W phase 1: read word
        io.dmem.reqValid := true.B
        io.dmem.reqWrite := false.B
        io.dmem.reqAddr  := amoWordAddr
        when(io.dmem.reqReady && io.dmem.respValid) {
          when(headRob.amoOp === AmoOp.LR) {
            amoDone := true.B
            amoRes  := io.dmem.respRdata
            lrValid := true.B
            lrAddr  := amoS1Val(31, 2)
          }.otherwise {
            amoOldVal := io.dmem.respRdata
            amoState  := AmoState.aWriteReq
          }
        }.elsewhen(io.dmem.reqReady) {
          amoState := AmoState.aReadWait
        }
      }
    }.elsewhen(commitStoreWant) {
      io.dmem.reqValid := true.B
      io.dmem.reqWrite := true.B
      io.dmem.reqAddr  := Cat(headStoreAddr(31, 2), 0.U(2.W))
      io.dmem.reqWdata := lsuStoreAligner.io.busWdata
      io.dmem.reqWmask := lsuStoreAligner.io.busWmask
      when(io.dmem.reqReady && io.dmem.respValid) {
        storeCommitDone := true.B
      }.elsewhen(io.dmem.reqReady) {
        dmemState := DmemState.dStoreCommitWait
      }
    }.elsewhen(anyLoadMem) {
      io.dmem.reqValid := true.B
      io.dmem.reqWrite := false.B
      io.dmem.reqAddr  := Cat(loadMemAddr(31, 2), 0.U(2.W))
      when(io.dmem.reqReady && io.dmem.respValid) {
        loadDmemDone := true.B
      }.elsewhen(io.dmem.reqReady) {
        dmemLoadLsqIdx  := loadMemIdx
        dmemLoadRobTag  := loadMemE.robTag
        dmemLoadVa      := loadMemAddr
        dmemLoadOff     := loadMemAddr(1, 0)
        dmemLoadWidth   := loadMemE.memWidth
        dmemLoadUnsig   := loadMemE.memUnsig
        dmemLoadDiscard := false.B
        dmemState       := DmemState.dLoadWait
      }
    }
  }.elsewhen(dmemState === DmemState.dStoreCommitWait) {
    when(io.dmem.respValid) {
      when(io.dmemFault) {
        storePageFault := true.B
      }.otherwise {
        storeCommitDone := true.B
      }
      dmemState := DmemState.dIdle
    }
  }.elsewhen(dmemState === DmemState.dLoadWait) {
    when(robFlush && !io.dmem.respValid) {
      dmemLoadDiscard := true.B
    }
    when(io.dmem.respValid) {
      when(!dmemLoadDiscard && !robFlush) {
        when(io.dmemFault) {
          loadPageFault := true.B
        }.otherwise {
          loadDmemDone := true.B
        }
      }
      dmemLoadDiscard := false.B
      dmemState       := DmemState.dIdle
    }
  }

  // Align Load data (either LSQ store-to-load forward, 0-cycle DMem load, or multi-cycle DMem load)
  val loadFromWait  = (dmemState === DmemState.dLoadWait) && loadDmemDone
  val loadFromImm   = (dmemState === DmemState.dIdle) && loadDmemDone
  val loadFromFwd   = anyLoadFwd && !loadFromWait && !loadFromImm

  lsuLoadAligner.io.addrOffset := Mux(loadFromWait, dmemLoadOff, Mux(loadFromImm, loadMemAddr(1, 0), loadFwdAddr(1, 0)))
  lsuLoadAligner.io.memWidth   := Mux(loadFromWait, dmemLoadWidth, Mux(loadFromImm, loadMemE.memWidth, loadFwdE.memWidth))
  lsuLoadAligner.io.isUnsigned := Mux(loadFromWait, dmemLoadUnsig, Mux(loadFromImm, loadMemE.memUnsig, loadFwdE.memUnsig))
  lsuLoadAligner.io.storeData  := 0.U
  lsuLoadAligner.io.busRdata   := Mux(loadFromFwd, loadCandFwdVal(loadFwdAge), io.dmem.respRdata)

  lsuCdbValid := loadFromWait || loadFromImm || loadFromFwd
  lsuCdbTag   := Mux(loadFromWait, dmemLoadRobTag, Mux(loadFromImm, loadMemE.robTag, loadFwdE.robTag))
  lsuCdbVal   := lsuLoadAligner.io.loadData

  val lsuDoneIdx = Mux(loadFromWait, dmemLoadLsqIdx, Mux(loadFromImm, loadMemIdx, loadFwdIdx))

  // CDB2 = LSU load (priority) or MDU completion
  cdb2Valid := lsuCdbValid || mduCdbGrant
  cdb2Tag   := Mux(lsuCdbValid, lsuCdbTag, mduTagReg)
  cdb2Val   := Mux(lsuCdbValid, lsuCdbVal, mduResReg)

  // ============================================================
  // Stage 4: In-Order ROB Commit (2-Wide) + CSR / Traps / IRQ / BPU Training
  // ============================================================
  val csrFile = Module(new CsrFile)
  csrFile.io.timerIrq := io.timerIrq

  val robHead1 = robHead + 1.U
  val headRob1 = rob(robHead1)

  // Asynchronous CLINT Timer Interrupt taken precisely at ROB head when DMem & AMO are idle
  val curPriv = csrFile.io.privMode
  sv32Active := csrFile.io.satp(31) && (curPriv <= 1.U)
  io.satp      := csrFile.io.satp
  io.privMode  := curPriv
  io.statusSum := csrFile.io.statusSum
  io.statusMxr := csrFile.io.statusMxr

  val takeTimerIrq = headRob.valid && csrFile.io.timerIrqPending &&
    !headRob.isTrap && !headRob.isMret && !headRob.isSret &&
    (dmemState === DmemState.dIdle) && (amoState === AmoState.aIdle)

  // Runtime privilege enforcement at ROB head (exact non-speculative curPriv)
  val csrPrivIllegal    = headRob.valid && headRob.isCsr && (curPriv < headRob.csrAddr(9, 8))
  val mretPrivIllegal   = headRob.valid && headRob.isMret && (curPriv =/= 3.U)
  val sretPrivIllegal   = headRob.valid && headRob.isSret && (curPriv === 0.U)
  val sfencePrivIllegal = headRob.valid && headRob.isSfenceVma && (curPriv === 0.U)
  val privIllegalTrap   = csrPrivIllegal || mretPrivIllegal || sretPrivIllegal || sfencePrivIllegal

  val headIsStaticTrap = headRob.valid && (headRob.done || csrPrivIllegal) && (headRob.isTrap || privIllegalTrap) && !takeTimerIrq
  val headIsSyncTrap   = headIsStaticTrap || storePageFault || amoPageFault
  val headIsMret     = headRob.valid && headRob.done && headRob.isMret && !mretPrivIllegal && !takeTimerIrq
  val headIsSret     = headRob.valid && headRob.done && headRob.isSret && !sretPrivIllegal && !takeTimerIrq
  val headIsFence    = headRob.valid && headRob.done && headRob.isFence && !takeTimerIrq
  val headIsSfence   = headRob.valid && headRob.done && headRob.isSfenceVma && !sfencePrivIllegal && !takeTimerIrq
  val headIsCsr      = headRob.valid && headRob.isCsr && !csrPrivIllegal && (!csrPendValid || csrPendReady) && !takeTimerIrq
  val headIsMispred  = headRob.valid && headRob.done && headRob.mispred && !headIsSyncTrap && !headIsMret && !headIsSret && !takeTimerIrq

  io.dcacheFlushReq := headIsFence && (dmemState === DmemState.dIdle)

  // Slot 0 commit conditions
  val commit0Normal = headRob.valid && headRob.done && !headRob.isStore && !headRob.isCsr && !headRob.isAmo &&
    !headRob.isFence && !headRob.isSfenceVma && !headRob.isTrap && !headRob.isMret && !headRob.isSret && !takeTimerIrq
  val commit0Store  = headRob.valid && headRob.done && headRob.isStore && storeCommitDone && !takeTimerIrq
  val commit0Fence  = headIsFence && (dmemState === DmemState.dIdle) && io.dcacheFlushDone
  val commit0Sfence = headIsSfence && (dmemState === DmemState.dIdle)
  commit0Csr       := headIsCsr && (dmemState === DmemState.dIdle)
  commit0Amo       := headIsAmo && amoDone && (dmemState === DmemState.dIdle)
  val commit0Mret   = headIsMret && (dmemState === DmemState.dIdle)
  val commit0Sret   = headIsSret && (dmemState === DmemState.dIdle)
  val commit0Trap   = (headIsSyncTrap && ((dmemState === DmemState.dIdle) || storePageFault || amoPageFault)) ||
    (takeTimerIrq && (dmemState === DmemState.dIdle))

  io.tlbFlush := commit0Sfence

  val commit0Retire = commit0Normal || commit0Store || commit0Fence || commit0Sfence || commit0Csr || commit0Amo || commit0Mret || commit0Sret
  val commit0Any    = commit0Retire || commit0Trap

  // Invalidate LR/SC reservation on trap, MRET/SRET, or matching store commit
  when(commit0Trap || commit0Mret || commit0Sret) {
    lrValid := false.B
  }.elsewhen(commit0Store && lrValid && (headStoreAddr(31, 2) === lrAddr)) {
    lrValid := false.B
  }

  // Slot 1 co-commits in the same cycle if Slot 0 was a clean non-redirecting commit
  val slot0BlocksDual = headRob.isStore || headRob.isCsr || headRob.isAmo || headRob.isFence ||
    headRob.isSfenceVma || headRob.isTrap || headRob.isMret || headRob.isSret || headRob.mispred || takeTimerIrq
  val slot1Clean = headRob1.valid && headRob1.done && !headRob1.isStore &&
    !(headRob.isLoad && headRob1.isLoad) &&
    !headRob1.isCsr && !headRob1.isAmo && !headRob1.isFence && !headRob1.isSfenceVma &&
    !headRob1.isTrap && !headRob1.isMret && !headRob1.isSret &&
    !headRob1.mispred && !headRob1.isBranch
  val commit1Retire = commit0Normal && !slot0BlocksDual && slot1Clean

  val commitCnt = Mux(commit1Retire, 2.U(2.W), Mux(commit0Any, 1.U(2.W), 0.U(2.W)))

  // CSR execution & dynamic ECALL/privilege/page-fault trap causes at ROB head
  val ecallCause    = Mux(curPriv === 3.U, 11.U(32.W), Mux(curPriv === 1.U, 9.U(32.W), 8.U(32.W)))
  val syncTrapCause = Mux(
    storePageFault,
    15.U(32.W),
    Mux(
      amoPageFault,
      amoFaultCause,
      Mux(privIllegalTrap, 2.U(32.W), Mux(headRob.isEcall, ecallCause, headRob.trapCause))
    )
  )
  val syncTrapVal = Mux(
    storePageFault,
    headStoreAddr,
    Mux(amoPageFault, amoS1Val, Mux(privIllegalTrap, headRob.inst, headRob.trapVal))
  )

  csrFile.io.valid     := commit0Csr
  csrFile.io.op        := headRob.csrOp
  csrFile.io.addr      := headRob.csrAddr
  csrFile.io.wdata     := Mux(headRob.csrImm, Cat(0.U(27.W), headRob.csrRs1Addr), csrPendVal)
  csrFile.io.wen       := (headRob.csrOp === CsrOp.RW) || (headRob.csrRs1Addr =/= 0.U)
  csrFile.io.trapTaken := commit0Trap
  csrFile.io.trapPc    := headRob.pc
  csrFile.io.trapCause := Mux(takeTimerIrq, csrFile.io.irqCause, syncTrapCause)
  csrFile.io.trapVal   := Mux(takeTimerIrq, 0.U(32.W), syncTrapVal)
  csrFile.io.mretTaken := commit0Mret
  csrFile.io.sretTaken := commit0Sret

  // Global ROB-head rollback signal (also flushes speculative fetch after satp write / SFENCE.VMA)
  val satpWriteFlush = commit0Csr && (headRob.csrAddr === "h180".U) &&
    ((headRob.csrOp === CsrOp.RW) || (headRob.csrRs1Addr =/= 0.U))
  robFlushPreDmem := (commit0Normal && headRob.mispred) || headIsStaticTrap || takeTimerIrq ||
    commit0Mret || commit0Sret || commit0Sfence || satpWriteFlush
  robFlush := (commit0Normal && headRob.mispred) || commit0Trap || commit0Mret || commit0Sret || commit0Sfence || satpWriteFlush
  robFlushPc := Mux(
    commit0Trap,
    csrFile.io.trapTarget,
    Mux(
      commit0Mret,
      csrFile.io.mretTarget,
      Mux(commit0Sret, csrFile.io.sretTarget, Mux(commit0Sfence || satpWriteFlush, headRob.pc4, headRob.redirectPc))
    )
  )

  // Train BPU cleanly in-order at ROB head (zero wrong-path pollution!)
  bpu.io.updValid       := commit0Normal && headRob.isBranch
  bpu.io.updPc          := headRob.pc
  bpu.io.updPc4         := headRob.pc4
  bpu.io.updIsCond      := headRob.isCond
  bpu.io.updIsUncond    := headRob.isUncond
  bpu.io.updIsCall      := headRob.isCall
  bpu.io.updIsRet       := headRob.isRet
  bpu.io.updTaken       := headRob.actualTaken
  bpu.io.updTarget      := headRob.actualTarget
  bpu.io.updPhtIdx      := headRob.predPhtIdx
  bpu.io.updGhr         := headRob.predGhr
  bpu.io.updLocalTaken  := headRob.predLocalTaken
  bpu.io.updGshareTaken := headRob.predGshareTaken
  bpu.io.updMispred     := headRob.mispred
  bpu.io.updRasSp       := headRob.predRasSp

  // Architectural Register File dual writeback
  commit0Val          := Mux(commit0Csr, csrFile.io.rdata, Mux(commit0Amo, amoRes, headRob.value))
  archRegs.io.wen0    := commit0Retire && headRob.rdWen
  archRegs.io.rdAddr0 := headRob.rdAddr
  archRegs.io.rdData0 := commit0Val

  archRegs.io.wen1    := commit1Retire && headRob1.rdWen
  archRegs.io.rdAddr1 := headRob1.rdAddr
  archRegs.io.rdData1 := headRob1.value

  // PMU Events
  csrFile.io.pmu.instRetire    := commit0Retire
  csrFile.io.pmu.instRetire2   := commit1Retire
  csrFile.io.pmu.branchExec    := commit0Normal && headRob.isBranch
  csrFile.io.pmu.branchMispred := commit0Normal && headRob.mispred
  csrFile.io.pmu.loadUseStall  := false.B
  csrFile.io.pmu.mduStall      := (mduState === MduState.sDivWait)
  csrFile.io.pmu.memStall      := (dmemState =/= DmemState.dIdle) || (imemPending && !io.imem.respValid)
  csrFile.io.pmu.icacheMiss    := io.icacheMiss
  csrFile.io.pmu.dcacheMiss    := io.dcacheMiss

  // ============================================================
  // State Updates (PC, IFQ, ROB, RAT, AluRs, MduRs, LSQ, CSR slot)
  // ============================================================

  // 1. PC & IFQ update
  when(robFlush) {
    pc       := robFlushPc
    ifqHead  := 0.U
    ifqTail  := 0.U
    ifqCount := 0.U
  }.otherwise {
    when(ifAdvance) {
      pc := nextPcPred
      val e0 = Wire(new IfqEntry)
      e0.pc              := pc
      e0.pc4             := pc4
      e0.inst            := ifInst0
      e0.fetchFault      := ifFetchFault
      e0.predTaken       := Mux(ifFetchFault, false.B, bpu.io.predTaken)
      e0.predTarget      := bpu.io.predTarget
      e0.predPhtIdx      := bpu.io.predPhtIdx
      e0.predGhr         := bpu.io.predGhr
      e0.predLocalTaken  := bpu.io.predLocalTaken
      e0.predGshareTaken := bpu.io.predGshareTaken
      e0.predRasSp       := bpu.io.predRasSp
      ifq(ifqTail)       := e0

      when(fetchDual) {
        val e1 = Wire(new IfqEntry)
        e1.pc              := pc4
        e1.pc4             := pc8
        e1.inst            := ifInst1
        e1.fetchFault      := false.B
        e1.predTaken       := bpu.io.predTaken1.get
        e1.predTarget      := bpu.io.predTarget1.get
        e1.predPhtIdx      := bpu.io.predPhtIdx1.get
        e1.predGhr         := bpu.io.predGhr1.get
        e1.predLocalTaken  := bpu.io.predLocalTaken1.get
        e1.predGshareTaken := bpu.io.predGshareTaken1.get
        e1.predRasSp       := bpu.io.predRasSp1.get
        ifq(ifqTail + 1.U) := e1
      }
      ifqTail := ifqTail + ifPushCnt
    }
    ifqHead  := ifqHead + dispCnt
    ifqCount := ifqCount + ifPushCnt - dispCnt
  }

  // 2. CDB & Serial Commit Writeback into ROB, AluRs, MduRs, LSQ, CSR/AMO slots
  def snoopCdb(ready: Bool, tag: UInt, value: UInt): (Bool, UInt) = {
    val h0   = !ready && cdb0Valid && (cdb0Tag === tag)
    val h1   = !ready && cdb1Valid && (cdb1Tag === tag)
    val h2   = !ready && cdb2Valid && (cdb2Tag === tag)
    val hSer = !ready && (commit0Csr || commit0Amo) && (robHead === tag)
    val newRdy = ready || h0 || h1 || h2 || hSer
    val newVal = Mux(h0, cdb0Val, Mux(h1, cdb1Val, Mux(h2, cdb2Val, Mux(hSer, commit0Val, value))))
    (newRdy, newVal)
  }

  // Update ROB on CDB writebacks & store resolution
  when(cdb0Valid) {
    rob(cdb0Tag).done         := true.B
    rob(cdb0Tag).value        := cdb0Val
    rob(cdb0Tag).actualTaken  := e0Taken
    rob(cdb0Tag).actualTarget := e0Target
    rob(cdb0Tag).mispred      := e0Mispred
    rob(cdb0Tag).redirectPc   := e0NextPc
  }
  when(cdb1Valid) {
    rob(cdb1Tag).done  := true.B
    rob(cdb1Tag).value := cdb1Val
  }
  when(cdb2Valid) {
    rob(cdb2Tag).done  := true.B
    rob(cdb2Tag).value := cdb2Val
  }
  when(storeResolveFire) {
    rob(storeResolveTag).done := true.B
  }
  when(loadPageFault) {
    rob(dmemLoadRobTag).done      := true.B
    rob(dmemLoadRobTag).isTrap    := true.B
    rob(dmemLoadRobTag).trapCause := 13.U(32.W)
    rob(dmemLoadRobTag).trapVal   := dmemLoadVa
    lsq(dmemLoadLsqIdx).done      := true.B
    lsq(dmemLoadLsqIdx).issued    := true.B
  }

  // Helper to populate a ROB entry at dispatch
  def makeRobEntry(ifqE: IfqEntry, ctrl: CtrlSignals, rd: UInt, rs1: UInt): RobEntry = {
    val r            = Wire(new RobEntry)
    val isFetchFault = ifqE.fetchFault
    val isBr         = !isFetchFault && ctrl.valid && (ctrl.brType =/= BrType.NONE)
    val isUncond     = (ctrl.brType === BrType.JAL) || (ctrl.brType === BrType.JALR)
    val rdIsLink     = (rd === 1.U) || (rd === 5.U)
    val rs1IsLink    = (rs1 === 1.U) || (rs1 === 5.U)
    val isIllegal    = !isFetchFault && !ctrl.valid
    val isTrapInst   = isFetchFault || isIllegal || ctrl.isEcall || ctrl.isEbreak

    r.valid           := true.B
    r.done            := isTrapInst || ctrl.isMret || ctrl.isSret || ctrl.isFence || ctrl.isSfenceVma
    r.pc              := ifqE.pc
    r.pc4             := ifqE.pc4
    r.inst            := ifqE.inst
    r.rdWen           := ctrl.valid && ctrl.rdWen
    r.rdAddr          := rd
    r.value           := 0.U
    r.isLoad          := ctrl.valid && ctrl.memRead
    r.isStore         := ctrl.valid && ctrl.memWrite
    r.isBranch        := isBr
    r.isCond          := isBr && !isUncond
    r.isUncond        := isUncond
    r.isCall          := isUncond && rdIsLink
    r.isRet           := (ctrl.brType === BrType.JALR) && !rdIsLink && rs1IsLink
    r.predTaken       := ifqE.predTaken
    r.predTarget      := ifqE.predTarget
    r.predPhtIdx      := ifqE.predPhtIdx
    r.predGhr         := ifqE.predGhr
    r.predLocalTaken  := ifqE.predLocalTaken
    r.predGshareTaken := ifqE.predGshareTaken
    r.predRasSp       := ifqE.predRasSp
    r.actualTaken     := false.B
    r.actualTarget    := ifqE.pc4
    r.mispred         := !isBr && ifqE.predTaken
    r.redirectPc      := ifqE.pc4
    r.isCsr           := ctrl.valid && (ctrl.csrOp =/= CsrOp.NONE)
    r.csrOp           := ctrl.csrOp
    r.csrImm          := ctrl.csrImm
    r.csrAddr         := ifqE.inst(31, 20)
    r.csrRs1Addr      := rs1
    r.isAmo           := ctrl.valid && (ctrl.amoOp =/= AmoOp.NONE)
    r.amoOp           := ctrl.amoOp
    r.isFence         := ctrl.valid && ctrl.isFence
    r.isSfenceVma     := ctrl.valid && ctrl.isSfenceVma
    r.isEcall         := !isFetchFault && ctrl.valid && ctrl.isEcall
    r.isTrap          := isTrapInst
    r.trapCause       := Mux(isFetchFault, 12.U(32.W), Mux(isIllegal, 2.U(32.W), Mux(ctrl.isEbreak, 3.U(32.W), 11.U(32.W))))
    r.trapVal         := Mux(isFetchFault, ifqE.pc, Mux(isIllegal, ifqE.inst, Mux(ctrl.isEbreak, ifqE.pc, 0.U(32.W))))
    r.isMret          := !isFetchFault && ctrl.valid && ctrl.isMret
    r.isSret          := !isFetchFault && ctrl.valid && ctrl.isSret
    r
  }

  // 3. ROB Dispatch / Commit / Flush
  when(robFlush) {
    for (i <- 0 until RobEntries) {
      rob(i).valid := false.B
      rob(i).done  := false.B
    }
    robHead  := 0.U
    robTail  := 0.U
    robCount := 0.U
  }.otherwise {
    when(commit0Any) {
      rob(robHead).valid := false.B
      rob(robHead).done  := false.B
    }
    when(commit1Retire) {
      rob(robHead1).valid := false.B
      rob(robHead1).done  := false.B
    }
    when(d0Valid) {
      rob(dispTag0) := makeRobEntry(ifqEntry0, ctrl0, rd_0, rs1_0)
    }
    when(d1Valid) {
      rob(dispTag1) := makeRobEntry(ifqEntry1, ctrl1, rd_1, rs1_1)
    }
    robHead  := robHead + commitCnt
    robTail  := robTail + dispCnt
    robCount := robCount + dispCnt - commitCnt
  }

  // 4. RAT update: Commit clears first -> Dispatch renames second -> Flush clears all last
  when(commit0Retire && headRob.rdWen && (headRob.rdAddr =/= 0.U)) {
    when(ratValid(headRob.rdAddr) && (ratTag(headRob.rdAddr) === robHead)) {
      ratValid(headRob.rdAddr) := false.B
    }
  }
  when(commit1Retire && headRob1.rdWen && (headRob1.rdAddr =/= 0.U)) {
    when(ratValid(headRob1.rdAddr) && (ratTag(headRob1.rdAddr) === robHead1)) {
      ratValid(headRob1.rdAddr) := false.B
    }
  }
  when(d0Valid && d0WritesRd) {
    ratValid(rd_0) := true.B
    ratTag(rd_0)   := dispTag0
  }
  when(d1Valid && ctrl1.valid && ctrl1.rdWen && (rd_1 =/= 0.U)) {
    ratValid(rd_1) := true.B
    ratTag(rd_1)   := dispTag1
  }
  when(robFlush) {
    for (r <- 0 until 32) {
      ratValid(r) := false.B
    }
  }

  // 5. AluRs update: Wakeup -> Clear issued -> Allocate dispatched -> Flush
  for (i <- 0 until AluRsEntries) {
    when(aluRs(i).valid) {
      val (r1, v1) = snoopCdb(aluRs(i).s1Ready, aluRs(i).s1Tag, aluRs(i).s1Val)
      val (r2, v2) = snoopCdb(aluRs(i).s2Ready, aluRs(i).s2Tag, aluRs(i).s2Val)
      aluRs(i).s1Ready := r1
      aluRs(i).s1Val   := v1
      aluRs(i).s2Ready := r2
      aluRs(i).s2Val   := v2
    }
  }
  when(aluIssue0) { aluRs(aluSel0).valid := false.B }
  when(aluIssue1) { aluRs(aluSel1).valid := false.B }

  def fillAluRs(
    tag: UInt, ifqE: IfqEntry, ctrl: CtrlSignals, imm: UInt,
    s1R: Bool, s1T: UInt, s1V: UInt, s2R: Bool, s2T: UInt, s2V: UInt
  ): AluRsEntry = {
    val e = Wire(new AluRsEntry)
    e.valid      := true.B
    e.robTag     := tag
    e.pc         := ifqE.pc
    e.pc4        := ifqE.pc4
    e.aluOp      := ctrl.aluOp
    e.op1Sel     := ctrl.op1Sel
    e.op2Sel     := ctrl.op2Sel
    e.wbSrc      := ctrl.wbSrc
    e.brType     := ctrl.brType
    e.predTaken  := ifqE.predTaken
    e.predTarget := ifqE.predTarget
    e.imm        := imm
    e.s1Ready    := s1R
    e.s1Tag      := s1T
    e.s1Val      := s1V
    e.s2Ready    := s2R
    e.s2Tag      := s2T
    e.s2Val      := s2V
    e
  }

  when(d0Valid && d0Alu) {
    aluRs(aluFreeIdx0) := fillAluRs(dispTag0, ifqEntry0, ctrl0, immGen0.io.imm, d0S1Rdy, d0S1Tag, d0S1Val, d0S2Rdy, d0S2Tag, d0S2Val)
  }
  when(d1Valid && d1Alu) {
    val dstIdx = Mux(d0Alu, aluFreeIdx1, aluFreeIdx0)
    aluRs(dstIdx) := fillAluRs(dispTag1, ifqEntry1, ctrl1, immGen1.io.imm, d1S1Rdy, d1S1Tag, d1S1Val, d1S2Rdy, d1S2Tag, d1S2Val)
  }
  when(robFlush) {
    for (i <- 0 until AluRsEntries) { aluRs(i).valid := false.B }
  }

  // 6. MduRs update
  for (i <- 0 until MduRsEntries) {
    when(mduRs(i).valid) {
      val (r1, v1) = snoopCdb(mduRs(i).s1Ready, mduRs(i).s1Tag, mduRs(i).s1Val)
      val (r2, v2) = snoopCdb(mduRs(i).s2Ready, mduRs(i).s2Tag, mduRs(i).s2Val)
      mduRs(i).s1Ready := r1
      mduRs(i).s1Val   := v1
      mduRs(i).s2Ready := r2
      mduRs(i).s2Val   := v2
    }
  }
  when(mduCanIssue) { mduRs(mduSel).valid := false.B }

  def fillMduRs(tag: UInt, op: MduOp.Type, s1R: Bool, s1T: UInt, s1V: UInt, s2R: Bool, s2T: UInt, s2V: UInt): MduRsEntry = {
    val e = Wire(new MduRsEntry)
    e.valid   := true.B
    e.robTag  := tag
    e.mduOp   := op
    e.s1Ready := s1R
    e.s1Tag   := s1T
    e.s1Val   := s1V
    e.s2Ready := s2R
    e.s2Tag   := s2T
    e.s2Val   := s2V
    e
  }
  when(d0Valid && d0Mdu) {
    mduRs(mduFreeIdx0) := fillMduRs(dispTag0, ctrl0.mduOp, d0S1Rdy, d0S1Tag, d0S1Val, d0S2Rdy, d0S2Tag, d0S2Val)
  }
  when(d1Valid && d1Mdu) {
    val dstIdx = Mux(d0Mdu, mduFreeIdx1, mduFreeIdx0)
    mduRs(dstIdx) := fillMduRs(dispTag1, ctrl1.mduOp, d1S1Rdy, d1S1Tag, d1S1Val, d1S2Rdy, d1S2Tag, d1S2Val)
  }
  when(robFlush) {
    for (i <- 0 until MduRsEntries) { mduRs(i).valid := false.B }
  }

  // 7. LSQ update
  val lsqPushCnt = (d0Valid && d0Mem).asUInt +& (d1Valid && d1Mem).asUInt
  val lsqPop     = (commit0Normal && headRob.isLoad) || commit0Store || (commit1Retire && headRob1.isLoad)

  for (i <- 0 until LsqEntries) {
    when(lsq(i).valid) {
      val (r1, v1) = snoopCdb(lsq(i).s1Ready, lsq(i).s1Tag, lsq(i).s1Val)
      val (r2, v2) = snoopCdb(lsq(i).s2Ready, lsq(i).s2Tag, lsq(i).s2Val)
      lsq(i).s1Ready := r1
      lsq(i).s1Val   := v1
      lsq(i).s2Ready := r2
      lsq(i).s2Val   := v2
    }
  }
  when(storeResolveFire) { lsq(storeResolveIdx).done := true.B }
  when(anyLoadMem && io.dmem.reqReady && !io.dmem.respValid) { lsq(loadMemIdx).issued := true.B }
  when(lsuCdbValid) { lsq(lsuDoneIdx).done := true.B; lsq(lsuDoneIdx).issued := true.B }

  def fillLsq(tag: UInt, ctrl: CtrlSignals, imm: UInt, s1R: Bool, s1T: UInt, s1V: UInt, s2R: Bool, s2T: UInt, s2V: UInt): LsqEntry = {
    val e = Wire(new LsqEntry)
    e.valid    := true.B
    e.robTag   := tag
    e.isStore  := ctrl.memWrite
    e.memWidth := ctrl.memWidth
    e.memUnsig := ctrl.memUnsig
    e.imm      := imm
    e.s1Ready  := s1R
    e.s1Tag    := s1T
    e.s1Val    := s1V
    e.s2Ready  := s2R
    e.s2Tag    := s2T
    e.s2Val    := s2V
    e.issued   := false.B
    e.done     := false.B
    e
  }

  when(robFlush) {
    for (i <- 0 until LsqEntries) { lsq(i).valid := false.B }
    lsqHead  := 0.U
    lsqTail  := 0.U
    lsqCount := 0.U
  }.otherwise {
    when(lsqPop) { lsq(lsqHead).valid := false.B }
    when(d0Valid && d0Mem) {
      lsq(lsqTail) := fillLsq(dispTag0, ctrl0, immGen0.io.imm, d0S1Rdy, d0S1Tag, d0S1Val, d0S2Rdy, d0S2Tag, d0S2Val)
    }
    when(d1Valid && d1Mem) {
      val dstIdx = Mux(d0Mem, lsqTail + 1.U, lsqTail)
      lsq(dstIdx) := fillLsq(dispTag1, ctrl1, immGen1.io.imm, d1S1Rdy, d1S1Tag, d1S1Val, d1S2Rdy, d1S2Tag, d1S2Val)
    }
    lsqHead  := lsqHead + lsqPop.asUInt
    lsqTail  := lsqTail + lsqPushCnt
    lsqCount := lsqCount + lsqPushCnt - lsqPop.asUInt
  }

  // 8. Dedicated CSR operand slot update
  when(robFlush || commit0Csr) {
    csrPendValid := false.B
  }.elsewhen(d0Valid && ctrl0.valid && (ctrl0.csrOp =/= CsrOp.NONE)) {
    csrPendValid := true.B
    csrPendReady := ctrl0.csrImm || d0S1Rdy
    csrPendTag   := d0S1Tag
    csrPendVal   := d0S1Val
  }.elsewhen(csrPendValid && !csrPendReady) {
    val (r1, v1) = snoopCdb(csrPendReady, csrPendTag, csrPendVal)
    csrPendReady := r1
    csrPendVal   := v1
  }

  // 9. Dedicated RV32A Atomic operand slot update
  when(robFlush || commit0Amo) {
    amoPendValid := false.B
  }.elsewhen(d0Valid && ctrl0.valid && (ctrl0.amoOp =/= AmoOp.NONE)) {
    amoPendValid := true.B
    amoS1Rdy     := d0S1Rdy
    amoS1Tag     := d0S1Tag
    amoS1Val     := d0S1Val
    amoS2Rdy     := (ctrl0.amoOp === AmoOp.LR) || d0S2Rdy
    amoS2Tag     := d0S2Tag
    amoS2Val     := d0S2Val
  }.elsewhen(amoPendValid) {
    val (r1, v1) = snoopCdb(amoS1Rdy, amoS1Tag, amoS1Val)
    val (r2, v2) = snoopCdb(amoS2Rdy, amoS2Tag, amoS2Val)
    amoS1Rdy := r1
    amoS1Val := v1
    amoS2Rdy := r2
    amoS2Val := v2
  }

  // ============================================================
  // Dual Commit Debug Trace (for Spike DiffTest)
  // ============================================================
  io.dbg.foreach { d =>
    d.valid   := commit0Retire
    d.pc      := headRob.pc
    d.inst    := headRob.inst
    d.rdWen   := headRob.rdWen && (headRob.rdAddr =/= 0.U)
    d.rdAddr  := headRob.rdAddr
    d.rdData  := commit0Val

    d.valid1  := commit1Retire
    d.pc1     := headRob1.pc
    d.inst1   := headRob1.inst
    d.rdWen1  := headRob1.rdWen && (headRob1.rdAddr =/= 0.U)
    d.rdAddr1 := headRob1.rdAddr
    d.rdData1 := headRob1.value
  }
}
