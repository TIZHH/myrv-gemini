package myrv.core

import chisel3._
import chisel3.util._
import myrv.config.{BranchPredictorMode, CoreConfig}

/**
  * Parameterized Frontend Branch Prediction Unit (BPU).
  *
  * Supports 3 selectable microarchitectures via CoreConfig.bpMode:
  *   - AlwaysNotTaken : Baseline (predicts PC + 4 always, zero predictor hardware)
  *   - Bht2Bit        : Direct-mapped BTB + PC-indexed 2-bit saturating counter PHT
  *   - GShareRas      : Direct-mapped BTB + GShare (PC ^ GHR) 2-bit PHT + Return Address Stack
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
    val queryPc    = Input(UInt(32.W))
    val queryFire  = Input(Bool())
    val predTaken  = Output(Bool())
    val predTarget = Output(UInt(32.W))
    val predPhtIdx = Output(UInt(phtBits.W))
    val predRasSp  = Output(UInt(rasBits.W))

    // EX-stage resolution & training
    val updValid    = Input(Bool())
    val updPc       = Input(UInt(32.W))
    val updPc4      = Input(UInt(32.W))
    val updIsCond   = Input(Bool())
    val updIsUncond = Input(Bool())
    val updIsCall   = Input(Bool())
    val updIsRet    = Input(Bool())
    val updTaken    = Input(Bool())
    val updTarget   = Input(UInt(32.W))
    val updPhtIdx   = Input(UInt(phtBits.W))
    val updMispred  = Input(Bool())
    val updRasSp    = Input(UInt(rasBits.W))
  })

  if (cfg.bpMode == BranchPredictorMode.AlwaysNotTaken) {
    io.predTaken  := false.B
    io.predTarget := io.queryPc + 4.U
    io.predPhtIdx := 0.U
    io.predRasSp  := 0.U
  } else {
    val useGShare = (cfg.bpMode == BranchPredictorMode.GShareRas)
    val useRas    = (cfg.bpMode == BranchPredictorMode.GShareRas)

    class BtbEntry extends Bundle {
      val valid    = Bool()
      val tag      = UInt(tagBits.W)
      val target   = UInt(32.W)
      val isUncond = Bool()
      val isCall   = Bool()
      val isRet    = Bool()
    }

    // Branch Target Buffer (direct-mapped)
    val btb = RegInit(VecInit(Seq.fill(cfg.btbEntries)(0.U.asTypeOf(new BtbEntry))))

    // Pattern History Table (2-bit saturating counters, initialized to Weakly Not-Taken = 1)
    val pht = RegInit(VecInit(Seq.fill(cfg.phtEntries)(1.U(2.W))))

    // Global History Register (for GShare)
    val ghr = RegInit(0.U(phtBits.W))

    // Return Address Stack (for GShareRas)
    val rasStack = RegInit(VecInit(Seq.fill(cfg.rasEntries)(0.U(32.W))))
    val rasSp    = RegInit(0.U(rasBits.W))

    // ----------------
    // IF Query
    // ----------------
    val qBtbIdx = io.queryPc(btbBits + 1, 2)
    val qBtbTag = io.queryPc(31, btbBits + 2)
    val qEntry  = btb(qBtbIdx)
    val btbHit  = qEntry.valid && (qEntry.tag === qBtbTag)

    val qPcPhtBits = io.queryPc(phtBits + 1, 2)
    val qPhtIdx    = if (useGShare) (qPcPhtBits ^ ghr) else qPcPhtBits
    val phtTaken   = pht(qPhtIdx)(1) // MSB of 2-bit counter

    val rasTop = rasStack(rasSp - 1.U)

    io.predTaken  := btbHit && (qEntry.isUncond || phtTaken)
    io.predTarget := Mux(useRas.B && qEntry.isRet, rasTop, qEntry.target)
    io.predPhtIdx := qPhtIdx
    io.predRasSp  := rasSp

    // ----------------
    // EX Training & RAS Checkpoint Recovery
    // ----------------
    val uBtbIdx = io.updPc(btbBits + 1, 2)
    val uBtbTag = io.updPc(31, btbBits + 2)

    when(io.updValid) {
      // Allocate/update BTB on taken branch or jump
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

      // Train 2-bit saturating counter and GHR on conditional branches
      when(io.updIsCond) {
        val oldCnt = pht(io.updPhtIdx)
        val newCnt = Mux(
          io.updTaken,
          Mux(oldCnt === 3.U, 3.U, oldCnt + 1.U),
          Mux(oldCnt === 0.U, 0.U, oldCnt - 1.U)
        )
        pht(io.updPhtIdx) := newCnt
        if (useGShare) {
          ghr := Cat(ghr(phtBits - 2, 0), io.updTaken)
        }
      }
    }

    // Speculative RAS push/pop in IF, exact recovery on EX mispredict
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
