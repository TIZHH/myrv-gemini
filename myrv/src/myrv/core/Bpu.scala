package myrv.core

import chisel3._
import chisel3.util._
import myrv.config.{BranchPredictorMode, CoreConfig}

/**
  * Phase 4 Upgraded Branch Prediction Unit (BPU).
  *
  * Supports 4 selectable microarchitectures via CoreConfig.bpMode:
  *   - AlwaysNotTaken : Baseline (predicts PC + 4 always)
  *   - Bht2Bit        : Direct-mapped BTB + PC-indexed 2-bit saturating counter PHT
  *   - GShareRas      : BTB + Speculative-GHR GShare PHT (PC ^ specGHR) + 8-entry RAS
  *   - Tournament     : BTB + Choice PHT selecting between Local 2-bit BHT & Speculative GShare + RAS
  */
class Bpu(val cfg: CoreConfig, val dualQuery: Boolean = false) extends Module {
  require(isPow2(cfg.btbEntries), "btbEntries must be a power of 2")
  require(isPow2(cfg.phtEntries), "phtEntries must be a power of 2")
  require(isPow2(cfg.rasEntries), "rasEntries must be a power of 2")

  val btbBits = log2Ceil(cfg.btbEntries)
  val tagBits = 32 - btbBits - 2
  val phtBits = log2Ceil(cfg.phtEntries)
  val rasBits = log2Ceil(cfg.rasEntries)

  val io = IO(new Bundle {
    // IF-stage combinational query (Slot 0 = queryPc, optional Slot 1 = queryPc + 4)
    val queryPc         = Input(UInt(32.W))
    val queryFire       = Input(Bool())
    val predTaken       = Output(Bool())
    val predTarget      = Output(UInt(32.W))
    val predPhtIdx      = Output(UInt(phtBits.W))
    val predGhr         = Output(UInt(phtBits.W))
    val predLocalTaken  = Output(Bool())
    val predGshareTaken = Output(Bool())
    val predRasSp       = Output(UInt(rasBits.W))

    // Optional Slot 1 (pc + 4) query outputs (used when dualQuery = true)
    val queryFire1       = if (dualQuery) Some(Input(Bool())) else None
    val predTaken1       = if (dualQuery) Some(Output(Bool())) else None
    val predTarget1      = if (dualQuery) Some(Output(UInt(32.W))) else None
    val predPhtIdx1      = if (dualQuery) Some(Output(UInt(phtBits.W))) else None
    val predGhr1         = if (dualQuery) Some(Output(UInt(phtBits.W))) else None
    val predLocalTaken1  = if (dualQuery) Some(Output(Bool())) else None
    val predGshareTaken1 = if (dualQuery) Some(Output(Bool())) else None
    val predRasSp1       = if (dualQuery) Some(Output(UInt(rasBits.W))) else None

    // EX-stage resolution & training
    val updValid        = Input(Bool())
    val updPc           = Input(UInt(32.W))
    val updPc4          = Input(UInt(32.W))
    val updIsCond       = Input(Bool())
    val updIsUncond     = Input(Bool())
    val updIsCall       = Input(Bool())
    val updIsRet        = Input(Bool())
    val updTaken        = Input(Bool())
    val updTarget       = Input(UInt(32.W))
    val updPhtIdx       = Input(UInt(phtBits.W))
    val updGhr          = Input(UInt(phtBits.W))
    val updLocalTaken   = Input(Bool())
    val updGshareTaken  = Input(Bool())
    val updMispred      = Input(Bool())
    val updRasSp        = Input(UInt(rasBits.W))
  })

  if (cfg.bpMode == BranchPredictorMode.AlwaysNotTaken) {
    io.predTaken       := false.B
    io.predTarget      := io.queryPc + 4.U
    io.predPhtIdx      := 0.U
    io.predGhr         := 0.U
    io.predLocalTaken  := false.B
    io.predGshareTaken := false.B
    io.predRasSp       := 0.U
    io.predTaken1.foreach(_ := false.B)
    io.predTarget1.foreach(_ := io.queryPc + 8.U)
    io.predPhtIdx1.foreach(_ := 0.U)
    io.predGhr1.foreach(_ := 0.U)
    io.predLocalTaken1.foreach(_ := false.B)
    io.predGshareTaken1.foreach(_ := false.B)
    io.predRasSp1.foreach(_ := 0.U)
  } else {
    val useGShare     = (cfg.bpMode == BranchPredictorMode.GShareRas) || (cfg.bpMode == BranchPredictorMode.Tournament)
    val useLocal      = (cfg.bpMode == BranchPredictorMode.Bht2Bit) || (cfg.bpMode == BranchPredictorMode.Tournament)
    val useTournament = (cfg.bpMode == BranchPredictorMode.Tournament)
    val useRas        = (cfg.bpMode == BranchPredictorMode.GShareRas) || (cfg.bpMode == BranchPredictorMode.Tournament)

    class BtbEntry extends Bundle {
      val valid    = Bool()
      val tag      = UInt(tagBits.W)
      val target   = UInt(32.W)
      val isUncond = Bool()
      val isCall   = Bool()
      val isRet    = Bool()
    }

    // Branch Target Buffer
    val btb = RegInit(VecInit(Seq.fill(cfg.btbEntries)(0.U.asTypeOf(new BtbEntry))))

    // Local 2-bit PHT, GShare 2-bit PHT, and Tournament Choice PHT
    val localPht  = if (useLocal) Some(RegInit(VecInit(Seq.fill(cfg.phtEntries)(1.U(2.W))))) else None
    val gsharePht = if (useGShare) Some(RegInit(VecInit(Seq.fill(cfg.phtEntries)(1.U(2.W))))) else None
    // Choice initialized to 1 (weakly prefer Local while GShare warms up!)
    val choicePht = if (useTournament) Some(RegInit(VecInit(Seq.fill(cfg.phtEntries)(1.U(2.W))))) else None

    // Speculative Global History Register (updated in IF, exact recovery on EX mispredict)
    val specGhr = RegInit(0.U(phtBits.W))

    // Return Address Stack
    val rasStack = RegInit(VecInit(Seq.fill(cfg.rasEntries)(0.U(32.W))))
    val rasSp    = RegInit(0.U(rasBits.W))

    def satUpdate(cnt: UInt, inc: Bool): UInt =
      Mux(inc, Mux(cnt === 3.U, 3.U, cnt + 1.U), Mux(cnt === 0.U, 0.U, cnt - 1.U))

    // ----------------
    // IF Query
    // ----------------
    val qBtbIdx = io.queryPc(btbBits + 1, 2)
    val qBtbTag = io.queryPc(31, btbBits + 2)
    val qEntry  = btb(qBtbIdx)
    val btbHit  = qEntry.valid && (qEntry.tag === qBtbTag)

    val qLocalIdx  = io.queryPc(phtBits + 1, 2)
    val qGshareIdx = qLocalIdx ^ specGhr

    val localTaken  = localPht.map(t => t(qLocalIdx)(1)).getOrElse(false.B)
    val gshareTaken = gsharePht.map(t => t(qGshareIdx)(1)).getOrElse(false.B)
    val useGsChoice = choicePht.map(t => t(qLocalIdx)(1)).getOrElse(false.B)

    val condPredTaken = if (useTournament) {
      Mux(useGsChoice, gshareTaken, localTaken)
    } else if (useGShare) {
      gshareTaken
    } else {
      localTaken
    }

    val rasTop = rasStack(rasSp - 1.U)

    io.predTaken       := btbHit && (qEntry.isUncond || condPredTaken)
    io.predTarget      := Mux(useRas.B && qEntry.isRet, rasTop, qEntry.target)
    io.predPhtIdx      := (if (useGShare) qGshareIdx else qLocalIdx)
    io.predGhr         := specGhr
    io.predLocalTaken  := localTaken
    io.predGshareTaken := gshareTaken
    io.predRasSp       := rasSp

    // Optional Slot 1 (pc + 4) combinational query (evaluated assuming Slot 0 was not taken)
    val qPc1        = io.queryPc + 4.U
    val qBtbIdx1    = qPc1(btbBits + 1, 2)
    val qBtbTag1    = qPc1(31, btbBits + 2)
    val qEntry1     = btb(qBtbIdx1)
    val btbHit1     = qEntry1.valid && (qEntry1.tag === qBtbTag1)
    val ghrAfter0   = Mux(btbHit && !qEntry.isUncond, Cat(specGhr(phtBits - 2, 0), condPredTaken), specGhr)
    val qLocalIdx1  = qPc1(phtBits + 1, 2)
    val qGshareIdx1 = qLocalIdx1 ^ ghrAfter0
    val localTaken1  = localPht.map(t => t(qLocalIdx1)(1)).getOrElse(false.B)
    val gshareTaken1 = gsharePht.map(t => t(qGshareIdx1)(1)).getOrElse(false.B)
    val useGsChoice1 = choicePht.map(t => t(qLocalIdx1)(1)).getOrElse(false.B)
    val condPredTaken1 = if (useTournament) {
      Mux(useGsChoice1, gshareTaken1, localTaken1)
    } else if (useGShare) {
      gshareTaken1
    } else {
      localTaken1
    }
    io.predTaken1.foreach(_ := btbHit1 && (qEntry1.isUncond || condPredTaken1))
    io.predTarget1.foreach(_ := Mux(useRas.B && qEntry1.isRet, rasTop, qEntry1.target))
    io.predPhtIdx1.foreach(_ := (if (useGShare) qGshareIdx1 else qLocalIdx1))
    io.predGhr1.foreach(_ := ghrAfter0)
    io.predLocalTaken1.foreach(_ := localTaken1)
    io.predGshareTaken1.foreach(_ := gshareTaken1)
    io.predRasSp1.foreach(_ := rasSp)

    // ----------------
    // EX Training & Speculative GHR / RAS Checkpoint Recovery
    // ----------------
    val uBtbIdx   = io.updPc(btbBits + 1, 2)
    val uBtbTag   = io.updPc(31, btbBits + 2)
    val uLocalIdx = io.updPc(phtBits + 1, 2)

    when(io.updValid) {
      when(io.updTaken) {
        val nextEntry = Wire(new BtbEntry)
        nextEntry.valid    := true.B
        nextEntry.tag      := uBtbTag
        nextEntry.target   := io.updTarget
        nextEntry.isUncond := io.updIsUncond
        nextEntry.isCall   := io.updIsCall
        nextEntry.isRet    := io.updIsRet
        btb(uBtbIdx)       := nextEntry
      }

      when(io.updIsCond) {
        localPht.foreach { t =>
          t(uLocalIdx) := satUpdate(t(uLocalIdx), io.updTaken)
        }
        gsharePht.foreach { t =>
          t(io.updPhtIdx) := satUpdate(t(io.updPhtIdx), io.updTaken)
        }
        choicePht.foreach { t =>
          val localRight  = io.updLocalTaken === io.updTaken
          val gshareRight = io.updGshareTaken === io.updTaken
          when(localRight =/= gshareRight) {
            t(uLocalIdx) := satUpdate(t(uLocalIdx), gshareRight)
          }
        }
      }
    }

    // Speculative GHR update in IF, exact rollback in EX on misprediction
    val fire1 = io.queryFire1.getOrElse(false.B)
    if (useGShare) {
      when(io.updValid && io.updMispred) {
        when(io.updIsCond) {
          specGhr := Cat(io.updGhr(phtBits - 2, 0), io.updTaken)
        }.otherwise {
          specGhr := io.updGhr
        }
      }.elsewhen(io.queryFire) {
        val g1 = Mux(btbHit && !qEntry.isUncond, Cat(specGhr(phtBits - 2, 0), condPredTaken), specGhr)
        val g2 = Mux(fire1 && btbHit1 && !qEntry1.isUncond, Cat(g1(phtBits - 2, 0), condPredTaken1), g1)
        specGhr := g2
      }
    }

    // Speculative RAS push/pop in IF, exact rollback in EX on misprediction
    if (useRas) {
      when(io.updValid && io.updMispred) {
        when(io.updIsCall) {
          rasStack(io.updRasSp) := io.updPc4
          rasSp                 := io.updRasSp + 1.U
        }.elsewhen(io.updIsRet) {
          rasSp := io.updRasSp - 1.U
        }.otherwise {
          rasSp := io.updRasSp
        }
      }.elsewhen(io.queryFire && btbHit && (qEntry.isCall || qEntry.isRet)) {
        when(qEntry.isCall) {
          rasStack(rasSp) := io.queryPc + 4.U
          rasSp           := rasSp + 1.U
        }.elsewhen(qEntry.isRet) {
          rasSp := rasSp - 1.U
        }
      }.elsewhen(fire1 && btbHit1 && (qEntry1.isCall || qEntry1.isRet)) {
        when(qEntry1.isCall) {
          rasStack(rasSp) := qPc1 + 4.U
          rasSp           := rasSp + 1.U
        }.elsewhen(qEntry1.isRet) {
          rasSp := rasSp - 1.U
        }
      }
    }
  }
}
