package myrv.cache

import chisel3._
import chisel3.util._
import myrv.bus.IMemBus
import myrv.config.CacheConfig

/**
  * FPGA-friendly Parameterized Instruction Cache using SyncReadMem (BRAM).
  *
  * Features:
  *   - Direct-Mapped (ways = 1) or 2-Way Set-Associative LRU (ways = 2)
  *   - Streaming back-to-back hit (up to 2 instructions/cycle via respData + respData1)
  *   - Optional Phase 9 Next-Line Hardware Stream Buffer Prefetcher (cfg.enablePrefetch):
  *       * Automatically prefetches line (L + 1) in the background after any refill or
  *         stream-buffer promotion while the CPU executes out of SyncReadMem.
  *       * Stream-buffer hit promotes the prefetched line into I-Cache in 1 cycle with
  *         zero backing-memory miss stall.
  *       * In-flight prefetch hit seamlessly merges into the refill FSM without restarting.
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
  val lineAddrBits = 32 - offsetBits

  val io = IO(new Bundle {
    val cpu        = Flipped(new IMemBus)
    val mem        = new IMemBus
    val invalidate = Input(Bool())
    val missPulse  = Output(Bool())
  })

  object State extends ChiselEnum {
    val sIdle, sLookup, sDrainPf, sRefill = Value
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

  // Next-Line Stream Buffer Prefetcher registers (only active when cfg.enablePrefetch == true)
  val pfValid    = RegInit(false.B)
  val pfActive   = RegInit(false.B)
  val pfLineAddr = RegInit(0.U(lineAddrBits.W))
  val pfCnt      = RegInit(0.U(wordOffBits.W))
  val pfReqOut   = RegInit(false.B)
  val pfDrop     = RegInit(false.B)
  val pfBuf      = RegInit(VecInit(Seq.fill(wordsPerLine)(0.U(32.W))))

  val reqIdx      = io.cpu.reqAddr(offsetBits + indexBits - 1, offsetBits)
  val regIdx      = reqAddrReg(offsetBits + indexBits - 1, offsetBits)
  val regTag      = reqAddrReg(31, offsetBits + indexBits)
  val regLineAddr = reqAddrReg(31, offsetBits)
  val regWordOff  = if (wordOffBits > 0) reqAddrReg(offsetBits - 1, 2) else 0.U(1.W)

  // Issue SyncReadMem read whenever accepting a new CPU request
  val lookupHit = Wire(Bool())
  val acceptReq = ((state === State.sIdle) || (state === State.sLookup && lookupHit)) && io.cpu.reqValid

  val rdTags  = tagArrays.map(_.read(reqIdx, acceptReq))
  val rdLines = dataArrays.map(_.read(reqIdx, acceptReq))

  // Mux all cache line fills into a single write port per way (Vivado BRAM inference friendly)
  val lineWriteEn   = WireInit(VecInit(Seq.fill(cfg.ways)(false.B)))
  val lineWriteData = WireDefault(0.U(lineBits.W))
  for (w <- 0 until cfg.ways) {
    when(lineWriteEn(w)) {
      dataArrays(w).write(regIdx, lineWriteData)
      tagArrays(w).write(regIdx, regTag)
      validRegs(w)(regIdx) := true.B
    }
  }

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

  // Background Next-Line Prefetcher (runs ONLY during sIdle or sLookup-hit, never collides with miss)
  val pfCanRun = if (cfg.enablePrefetch) {
    pfActive && ((state === State.sIdle) || (state === State.sLookup && lookupHit))
  } else {
    false.B
  }

  if (cfg.enablePrefetch) {
    when(pfCanRun) {
      io.mem.reqValid := !pfReqOut && !pfDrop
      io.mem.reqAddr  := Cat(pfLineAddr, pfCnt, 0.U(2.W))

      when(!pfReqOut && !pfDrop && io.mem.reqReady && !io.mem.respValid) {
        pfReqOut := true.B
      }

      val pfGotWord = (!pfReqOut && !pfDrop && io.mem.reqReady && io.mem.respValid) ||
        (pfReqOut && io.mem.respValid)

      when(pfGotWord) {
        pfReqOut := false.B
        when(pfDrop) {
          pfDrop   := false.B
          pfActive := false.B
          pfValid  := false.B
        }.otherwise {
          pfBuf(pfCnt) := io.mem.respData
          when(pfCnt === (wordsPerLine - 1).U) {
            pfActive := false.B
            pfValid  := true.B
          }.otherwise {
            pfCnt := pfCnt + 1.U
          }
        }
      }
    }
  }

  def writeCacheLine(waySel: UInt, words: Vec[UInt]): Unit = {
    lineWriteData := Cat(words.reverse)
    for (w <- 0 until cfg.ways) {
      when(waySel === w.U) {
        lineWriteEn(w) := true.B
      }
    }
    if (cfg.ways == 2) {
      lruRegs(regIdx) := !waySel(0)
    }
  }

  def startNextLinePrefetch(curLine: UInt): Unit = {
    if (cfg.enablePrefetch) {
      pfValid    := false.B
      pfActive   := true.B
      pfLineAddr := curLine + 1.U
      pfCnt      := 0.U
      pfReqOut   := false.B
    }
  }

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
        val victim = if (cfg.ways == 1) {
          0.U(1.W)
        } else {
          Mux(!validRegs(0)(regIdx), 0.U(1.W), Mux(!validRegs(1)(regIdx), 1.U(1.W), lruRegs(regIdx).asUInt))
        }
        victimWayReg := victim

        if (cfg.enablePrefetch) {
          val pfBufHit      = pfValid && !pfDrop && (pfLineAddr === regLineAddr)
          val pfInFlightHit = pfActive && !pfDrop && (pfLineAddr === regLineAddr)

          when(pfBufHit) {
            // Stream Buffer HIT! Promote prefetched line into I-Cache with 0 backing-RAM miss!
            writeCacheLine(victim, pfBuf)
            io.cpu.respValid      := true.B
            io.cpu.respData       := pfBuf(regWordOff)
            io.cpu.respData1      := pfBuf(nextWordOff)
            io.cpu.respSlot1Valid := hasNextWord
            startNextLinePrefetch(regLineAddr)
            state := State.sIdle
          }.elsewhen(pfInFlightHit) {
            // In-flight prefetch already fetching our target line -> seamlessly merge!
            when(pfReqOut && io.mem.respValid) {
              when(pfCnt === (wordsPerLine - 1).U) {
                // Final word arrived on this very cycle! Complete immediately!
                val finalWords = Wire(Vec(wordsPerLine, UInt(32.W)))
                for (w <- 0 until wordsPerLine) {
                  finalWords(w) := Mux(pfCnt === w.U, io.mem.respData, pfBuf(w))
                }
                writeCacheLine(victim, finalWords)
                io.cpu.respValid      := true.B
                io.cpu.respData       := finalWords(regWordOff)
                io.cpu.respData1      := finalWords(nextWordOff)
                io.cpu.respSlot1Valid := hasNextWord
                startNextLinePrefetch(regLineAddr)
                state := State.sIdle
              }.otherwise {
                io.missPulse := true.B
                for (w <- 0 until wordsPerLine) {
                  refillBuf(w) := Mux(pfCnt === w.U, io.mem.respData, pfBuf(w))
                }
                refillCnt    := pfCnt + 1.U
                refillReqOut := false.B
                pfActive     := false.B
                pfReqOut     := false.B
                state        := State.sRefill
              }
            }.otherwise {
              io.missPulse := true.B
              refillBuf    := pfBuf
              refillCnt    := pfCnt
              refillReqOut := pfReqOut
              pfActive     := false.B
              pfReqOut     := false.B
              state        := State.sRefill
            }
          }.otherwise {
            // True I-Cache Miss: cancel any unrelated prefetch
            io.missPulse := true.B
            pfValid      := false.B
            pfActive     := false.B
            refillCnt    := 0.U
            refillReqOut := false.B
            when(pfActive && pfReqOut && !io.mem.respValid) {
              // Wait for the 1 in-flight prefetch word response before starting refill
              pfReqOut := false.B
              state    := State.sDrainPf
            }.otherwise {
              pfReqOut := false.B
              state    := State.sRefill
            }
          }
        } else {
          io.missPulse := true.B
          refillCnt    := 0.U
          refillReqOut := false.B
          state        := State.sRefill
        }
      }
    }

    is(State.sDrainPf) {
      when(io.mem.respValid) {
        pfDrop   := false.B
        pfActive := false.B
        state    := State.sRefill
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
          writeCacheLine(victimWayReg, finalWords)

          io.cpu.respValid      := true.B
          io.cpu.respData       := finalWords(regWordOff)
          io.cpu.respData1      := finalWords(nextWordOff)
          io.cpu.respSlot1Valid := hasNextWord
          startNextLinePrefetch(regLineAddr)
          state                 := State.sIdle
        }.otherwise {
          refillCnt := refillCnt + 1.U
        }
      }
    }
  }

  // Invalidate all I-Cache entries & prefetch buffer on FENCE completion (enables UART bootloader / self-modifying code)
  when(io.invalidate) {
    for (w <- 0 until cfg.ways; s <- 0 until cfg.sets) {
      validRegs(w)(s) := false.B
    }
    pfValid := false.B
    when(pfActive && pfReqOut && !io.mem.respValid) {
      pfDrop := true.B
    }.otherwise {
      pfActive := false.B
      pfReqOut := false.B
      pfDrop   := false.B
    }
  }
}
