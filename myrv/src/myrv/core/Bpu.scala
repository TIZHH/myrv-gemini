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
class Bpu(val cfg: CoreConfig) extends Module {
  require(isPow2(cfg.btbEntries), "btbEntries must be a power of 2")
  require(isPow2(cfg.phtEntries), "phtEntries must be a power of 2")
  require(isPow2(cfg.rasEntries), "rasEntries must be a power of 2")

  val btbBits = log2Ceil(cfg.btbEntries)
  val tagBits = 32 - btbBits - 2
  val phtBits = log2Ceil(cfg.phtEntries)
  val rasBits = log2Ceil(cfg.rasEntries)

  val io = IO(new Bundle {
    // IF-stage combinational query
    val queryPc         = Input(UInt(32.W))
    val queryFire       = Input(Bool())
    val predTaken       = Output(Bool())
    val predTarget      = Output(UInt(32.W))
    val predPhtIdx      = Output(UInt(phtBits.W))
    val predGhr         = Output(UInt(phtBits.W))
    val predLocalTaken  = Output(Bool())
    val predGshareTaken = Output(Bool())
    val predRasSp       = Output(UInt(rasBits.W))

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
    if (useGShare) {
      when(io.updValid && io.updMispred) {
        when(io.updIsCond) {
          specGhr := Cat(io.updGhr(phtBits - 2, 0), io.updTaken)
        }.otherwise {
          specGhr := io.updGhr
        }
      }.elsewhen(io.queryFire && btbHit && !qEntry.isUncond) {
        specGhr := Cat(specGhr(phtBits - 2, 0), condPredTaken)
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
      }.elsewhen(io.queryFire && btbHit) {
        when(qEntry.isCall) {
          rasStack(rasSp) := io.queryPc + 4.U
          rasSp           := rasSp + 1.U
        }.elsewhen(qEntry.isRet) {
          rasSp := rasSp - 1.U
        }
      }
    }
  }
}
