package myrv.cache

import chisel3._
import chisel3.util._
import myrv.bus.IMemBus
import myrv.config.CacheConfig

/**
  * FPGA-friendly Parameterized Instruction Cache using SyncReadMem (BRAM).
  *
  * Supports Direct-Mapped (ways = 1) and 2-Way Set-Associative LRU (ways = 2).
  * On a cache hit in sLookup, cpu.reqReady is asserted simultaneously with
  * cpu.respValid so streaming fetch achieves 1 instruction/cycle (0 stall).
  */
class ICache(val cfg: CacheConfig) extends Module {
  require(isPow2(cfg.sets) && cfg.sets >= 2, "sets must be power of 2 >= 2")
  require(cfg.ways == 1 || cfg.ways == 2, "ways must be 1 (direct-mapped) or 2 (2-way LRU)")
  require(isPow2(cfg.lineBytes) && cfg.lineBytes >= 4, "lineBytes must be power of 2 >= 4")

  val wordsPerLine = cfg.lineBytes / 4
  val lineBits     = cfg.lineBytes * 8
  val offsetBits   = log2Ceil(cfg.lineBytes)
  val wordOffBits  = log2Ceil(wordsPerLine)
  val indexBits    = log2Ceil(cfg.sets)
  val tagBits      = 32 - indexBits - offsetBits

  val io = IO(new Bundle {
    val cpu       = Flipped(new IMemBus)
    val mem       = new IMemBus
    val missPulse = Output(Bool())
  })

  object State extends ChiselEnum {
    val sIdle, sLookup, sRefill = Value
  }

  val state = RegInit(State.sIdle)

  // Synchronous SRAM arrays (infer FPGA BRAMs)
  val dataArrays = Seq.fill(cfg.ways)(SyncReadMem(cfg.sets, UInt(lineBits.W)))
  val tagArrays  = Seq.fill(cfg.ways)(SyncReadMem(cfg.sets, UInt(tagBits.W)))

  // Small metadata registers (1-cycle synchronous reset)
  val validRegs = RegInit(VecInit(Seq.fill(cfg.ways)(VecInit(Seq.fill(cfg.sets)(false.B)))))
  val lruRegs   = RegInit(VecInit(Seq.fill(cfg.sets)(false.B))) // points to LRU victim way

  // Latched request info
  val reqAddrReg   = RegInit(0.U(32.W))
  val victimWayReg = RegInit(0.U(1.W))
  val refillCnt    = RegInit(0.U(wordOffBits.W))
  val refillReqOut = RegInit(false.B)
  val refillBuf    = RegInit(VecInit(Seq.fill(wordsPerLine)(0.U(32.W))))

  val reqIdx     = io.cpu.reqAddr(offsetBits + indexBits - 1, offsetBits)
  val regIdx     = reqAddrReg(offsetBits + indexBits - 1, offsetBits)
  val regTag     = reqAddrReg(31, offsetBits + indexBits)
  val regWordOff = if (wordOffBits > 0) reqAddrReg(offsetBits - 1, 2) else 0.U(1.W)

  // Issue SyncReadMem read whenever accepting a new CPU request
  val lookupHit = Wire(Bool())
  val acceptReq = ((state === State.sIdle) || (state === State.sLookup && lookupHit)) && io.cpu.reqValid

  val rdTags  = tagArrays.map(_.read(reqIdx, acceptReq))
  val rdLines = dataArrays.map(_.read(reqIdx, acceptReq))

  // Hit detection in sLookup
  val wayHits = (0 until cfg.ways).map { w =>
    validRegs(w)(regIdx) && (rdTags(w) === regTag)
  }
  lookupHit := wayHits.reduce(_ || _)

  val hitWay = if (cfg.ways == 1) 0.U(1.W) else Mux(wayHits(0), 0.U(1.W), 1.U(1.W))
  val hitLine = if (cfg.ways == 1) rdLines(0) else Mux(wayHits(0), rdLines(0), rdLines(1))
  val hitWords = Wire(Vec(wordsPerLine, UInt(32.W)))
  for (w <- 0 until wordsPerLine) {
    hitWords(w) := hitLine((w + 1) * 32 - 1, w * 32)
  }

  // Defaults
  val hasNextWord  = regWordOff =/= (wordsPerLine - 1).U
  val nextWordOff  = regWordOff + 1.U
  io.cpu.reqReady       := (state === State.sIdle) || (state === State.sLookup && lookupHit)
  io.cpu.respValid      := false.B
  io.cpu.respData       := 0.U
  io.cpu.respData1      := 0.U
  io.cpu.respSlot1Valid := false.B
  io.mem.reqValid       := false.B
  io.mem.reqAddr        := 0.U
  io.missPulse          := false.B

  switch(state) {
    is(State.sIdle) {
      when(io.cpu.reqValid) {
        reqAddrReg := io.cpu.reqAddr
        state      := State.sLookup
      }
    }

    is(State.sLookup) {
      when(lookupHit) {
        io.cpu.respValid      := true.B
        io.cpu.respData       := hitWords(regWordOff)
        io.cpu.respData1      := hitWords(nextWordOff)
        io.cpu.respSlot1Valid := hasNextWord
        if (cfg.ways == 2) {
          lruRegs(regIdx) := !hitWay(0)
        }
        when(io.cpu.reqValid) {
          // Streaming back-to-back hit: SyncReadMem already reading next reqIdx!
          reqAddrReg := io.cpu.reqAddr
          state      := State.sLookup
        }.otherwise {
          state := State.sIdle
        }
      }.otherwise {
        // Cache Miss: select victim way and begin line refill
        io.missPulse := true.B
        val victim = if (cfg.ways == 1) {
          0.U(1.W)
        } else {
          Mux(!validRegs(0)(regIdx), 0.U(1.W), Mux(!validRegs(1)(regIdx), 1.U(1.W), lruRegs(regIdx).asUInt))
        }
        victimWayReg := victim
        refillCnt    := 0.U
        refillReqOut := false.B
        state        := State.sRefill
      }
    }

    is(State.sRefill) {
      val lineBaseAddr = Cat(regTag, regIdx, 0.U(offsetBits.W))
      val wordAddr     = lineBaseAddr | Cat(refillCnt, 0.U(2.W))

      io.mem.reqValid := !refillReqOut
      io.mem.reqAddr  := wordAddr

      when(io.mem.reqValid && io.mem.reqReady && !io.mem.respValid) {
        refillReqOut := true.B
      }

      val gotWord = (io.mem.reqValid && io.mem.reqReady && io.mem.respValid) ||
        (refillReqOut && io.mem.respValid)

      when(gotWord) {
        refillReqOut         := false.B
        refillBuf(refillCnt) := io.mem.respData

        when(refillCnt === (wordsPerLine - 1).U) {
          // Assemble full line (last word comes directly from io.mem.respData)
          val finalWords = Wire(Vec(wordsPerLine, UInt(32.W)))
          for (w <- 0 until wordsPerLine) {
            finalWords(w) := Mux(refillCnt === w.U, io.mem.respData, refillBuf(w))
          }
          val packedLine = Cat(finalWords.reverse)

          for (w <- 0 until cfg.ways) {
            when(victimWayReg === w.U) {
              dataArrays(w).write(regIdx, packedLine)
              tagArrays(w).write(regIdx, regTag)
              validRegs(w)(regIdx) := true.B
            }
          }
          if (cfg.ways == 2) {
            lruRegs(regIdx) := !victimWayReg(0)
          }

          io.cpu.respValid      := true.B
          io.cpu.respData       := finalWords(regWordOff)
          io.cpu.respData1      := finalWords(nextWordOff)
          io.cpu.respSlot1Valid := hasNextWord
          state                 := State.sIdle
        }.otherwise {
          refillCnt := refillCnt + 1.U
        }
      }
    }
  }
}
