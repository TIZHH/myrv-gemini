package myrv.cache

import chisel3._
import chisel3.util._
import myrv.bus.DMemBus
import myrv.config.CacheConfig

/**
  * FPGA-friendly Parameterized Write-Back / Write-Allocate Data Cache using SyncReadMem.
  *
  * Features:
  *   - Direct-Mapped (ways = 1) or 2-Way Set-Associative LRU (ways = 2)
  *   - Write-Back + Write-Allocate with dirty-bit eviction FSM
  *   - Uncached MMIO pass-through for addresses < 0x8000_0000 (e.g., UART at 0x1000_0000)
  *   - Hardware FENCE flush FSM to drain all dirty lines cleanly to backing RAM
  */
class DCache(val cfg: CacheConfig) extends Module {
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
    val cpu       = Flipped(new DMemBus)
    val flushReq  = Input(Bool())
    val flushDone = Output(Bool())
    val mem       = new DMemBus
    val missPulse = Output(Bool())
  })

  object State extends ChiselEnum {
    val sIdle, sLookup, sWriteBack, sRefill, sUncached, sFlushScan, sFlushRead = Value
  }

  val state = RegInit(State.sIdle)

  // Synchronous SRAM arrays (infer FPGA BRAMs)
  val dataArrays = Seq.fill(cfg.ways)(SyncReadMem(cfg.sets, UInt(lineBits.W)))
  val tagArrays  = Seq.fill(cfg.ways)(SyncReadMem(cfg.sets, UInt(tagBits.W)))

  // Metadata registers
  val validRegs = RegInit(VecInit(Seq.fill(cfg.ways)(VecInit(Seq.fill(cfg.sets)(false.B)))))
  val dirtyRegs = RegInit(VecInit(Seq.fill(cfg.ways)(VecInit(Seq.fill(cfg.sets)(false.B)))))
  val lruRegs   = RegInit(VecInit(Seq.fill(cfg.sets)(false.B)))

  // Latched CPU request
  val reqWriteReg = RegInit(false.B)
  val reqAddrReg  = RegInit(0.U(32.W))
  val reqWdataReg = RegInit(0.U(32.W))
  val reqWmaskReg = RegInit(0.U(4.W))

  // Eviction / Refill / Flush state
  val victimWayReg = RegInit(0.U(1.W))
  val victimTagReg = RegInit(0.U(tagBits.W))
  val wbIdxReg     = RegInit(0.U(indexBits.W))
  val wordCnt      = RegInit(0.U(wordOffBits.W))
  val memReqOut    = RegInit(false.B)
  val lineBuf      = RegInit(VecInit(Seq.fill(wordsPerLine)(0.U(32.W))))

  val inFlushReg = RegInit(false.B)
  val flushSet   = RegInit(0.U(indexBits.W))
  val flushWay   = RegInit(0.U(1.W))

  val reqIdx     = io.cpu.reqAddr(offsetBits + indexBits - 1, offsetBits)
  val regIdx     = reqAddrReg(offsetBits + indexBits - 1, offsetBits)
  val regTag     = reqAddrReg(31, offsetBits + indexBits)
  val regWordOff = if (wordOffBits > 0) reqAddrReg(offsetBits - 1, 2) else 0.U(1.W)

  val isUncachedReq = !io.cpu.reqAddr(31) // < 0x8000_0000 -> MMIO bypass

  // Helper to index valid/dirty by dynamic way without nested packed-array mux (Yosys/firtool friendly)
  val flushSlotValid = if (cfg.ways == 1) validRegs(0)(flushSet) else Mux(flushWay === 0.U, validRegs(0)(flushSet), validRegs(1)(flushSet))
  val flushSlotDirty = if (cfg.ways == 1) dirtyRegs(0)(flushSet) else Mux(flushWay === 0.U, dirtyRegs(0)(flushSet), dirtyRegs(1)(flushSet))
  val flushSlotIsDirty = flushSlotValid && flushSlotDirty

  // SRAM read address mux (normal lookup vs FENCE flush read)
  val doNormalRead = (state === State.sIdle) && !io.flushReq && io.cpu.reqValid && !isUncachedReq
  val doFlushRead  = (state === State.sFlushScan) && flushSlotIsDirty
  val sramReadEn   = doNormalRead || doFlushRead
  val sramReadIdx  = Mux(doFlushRead, flushSet, reqIdx)

  val rdTags  = tagArrays.map(_.read(sramReadIdx, sramReadEn))
  val rdLines = dataArrays.map(_.read(sramReadIdx, sramReadEn))

  // Store hits and refills are mutually exclusive. Mux them before the SRAM
  // so each way has strictly one write port (Vivado BRAM inference friendly).
  val lineWriteEn   = WireInit(VecInit(Seq.fill(cfg.ways)(false.B)))
  val lineWriteData = WireDefault(0.U(lineBits.W))
  for (w <- 0 until cfg.ways) {
    when(lineWriteEn(w)) { dataArrays(w).write(regIdx, lineWriteData) }
  }

  // Helper: merge masked store bytes into a 32-bit word
  def mergeWord(oldW: UInt, newW: UInt, wmask: UInt): UInt = {
    val bytes = (0 until 4).map { b =>
      Mux(wmask(b), newW((b + 1) * 8 - 1, b * 8), oldW((b + 1) * 8 - 1, b * 8))
    }
    Cat(bytes.reverse)
  }

  def unpackLine(line: UInt): Vec[UInt] = {
    val v = Wire(Vec(wordsPerLine, UInt(32.W)))
    for (w <- 0 until wordsPerLine) {
      v(w) := line((w + 1) * 32 - 1, w * 32)
    }
    v
  }

  // Defaults
  io.cpu.reqReady  := (state === State.sIdle) && !io.flushReq
  io.cpu.respValid := false.B
  io.cpu.respRdata := 0.U
  io.flushDone     := false.B
  io.mem.reqValid  := false.B
  io.mem.reqWrite  := false.B
  io.mem.reqAddr   := 0.U
  io.mem.reqWdata  := 0.U
  io.mem.reqWmask  := 0.U
  io.missPulse     := false.B

  switch(state) {
    is(State.sIdle) {
      when(io.flushReq) {
        inFlushReg := true.B
        flushSet   := 0.U
        flushWay   := 0.U
        state      := State.sFlushScan
      }.elsewhen(io.cpu.reqValid) {
        reqWriteReg := io.cpu.reqWrite
        reqAddrReg  := io.cpu.reqAddr
        reqWdataReg := io.cpu.reqWdata
        reqWmaskReg := io.cpu.reqWmask
        inFlushReg  := false.B
        memReqOut   := false.B

        when(isUncachedReq) {
          state := State.sUncached
        }.otherwise {
          state := State.sLookup
        }
      }
    }

    is(State.sUncached) {
      io.mem.reqValid := !memReqOut
      io.mem.reqWrite := reqWriteReg
      io.mem.reqAddr  := reqAddrReg
      io.mem.reqWdata := reqWdataReg
      io.mem.reqWmask := reqWmaskReg

      when(io.mem.reqValid && io.mem.reqReady && !io.mem.respValid) {
        memReqOut := true.B
      }

      val done = (io.mem.reqValid && io.mem.reqReady && io.mem.respValid) ||
        (memReqOut && io.mem.respValid)
      when(done) {
        memReqOut        := false.B
        io.cpu.respValid := true.B
        io.cpu.respRdata := io.mem.respRdata
        state            := State.sIdle
      }
    }

    is(State.sLookup) {
      val wayHits = (0 until cfg.ways).map { w =>
        validRegs(w)(regIdx) && (rdTags(w) === regTag)
      }
      val hit     = wayHits.reduce(_ || _)
      val hitWay  = if (cfg.ways == 1) 0.U(1.W) else Mux(wayHits(0), 0.U(1.W), 1.U(1.W))
      val hitLine = if (cfg.ways == 1) rdLines(0) else Mux(wayHits(0), rdLines(0), rdLines(1))
      val hitWords = unpackLine(hitLine)

      when(hit) {
        if (cfg.ways == 2) {
          lruRegs(regIdx) := !hitWay(0)
        }
        when(reqWriteReg) {
          val updatedWords = Wire(Vec(wordsPerLine, UInt(32.W)))
          for (w <- 0 until wordsPerLine) {
            updatedWords(w) := Mux(regWordOff === w.U, mergeWord(hitWords(w), reqWdataReg, reqWmaskReg), hitWords(w))
          }
          lineWriteData := Cat(updatedWords.reverse)
          for (w <- 0 until cfg.ways) {
            when(hitWay === w.U) {
              lineWriteEn(w) := true.B
              dirtyRegs(w)(regIdx) := true.B
            }
          }
          io.cpu.respValid := true.B
          io.cpu.respRdata := 0.U
        }.otherwise {
          io.cpu.respValid := true.B
          io.cpu.respRdata := hitWords(regWordOff)
        }
        state := State.sIdle
      }.otherwise {
        // Cache Miss
        io.missPulse := true.B
        val victim = if (cfg.ways == 1) {
          0.U(1.W)
        } else {
          Mux(!validRegs(0)(regIdx), 0.U(1.W), Mux(!validRegs(1)(regIdx), 1.U(1.W), lruRegs(regIdx).asUInt))
        }
        val victimValid = if (cfg.ways == 1) validRegs(0)(regIdx) else Mux(victim === 0.U, validRegs(0)(regIdx), validRegs(1)(regIdx))
        val victimDirty = if (cfg.ways == 1) dirtyRegs(0)(regIdx) else Mux(victim === 0.U, dirtyRegs(0)(regIdx), dirtyRegs(1)(regIdx))
        val victimTag   = if (cfg.ways == 1) rdTags(0) else Mux(victim === 0.U, rdTags(0), rdTags(1))
        val victimLine  = if (cfg.ways == 1) rdLines(0) else Mux(victim === 0.U, rdLines(0), rdLines(1))

        victimWayReg := victim
        victimTagReg := victimTag
        wbIdxReg     := regIdx
        lineBuf      := unpackLine(victimLine)
        wordCnt      := 0.U
        memReqOut    := false.B

        when(victimValid && victimDirty) {
          state := State.sWriteBack
        }.otherwise {
          state := State.sRefill
        }
      }
    }

    is(State.sWriteBack) {
      val wbBaseAddr = Cat(victimTagReg, wbIdxReg, 0.U(offsetBits.W))
      val wordAddr   = wbBaseAddr | Cat(wordCnt, 0.U(2.W))

      io.mem.reqValid := !memReqOut
      io.mem.reqWrite := true.B
      io.mem.reqAddr  := wordAddr
      io.mem.reqWdata := lineBuf(wordCnt)
      io.mem.reqWmask := "b1111".U(4.W)

      when(io.mem.reqValid && io.mem.reqReady && !io.mem.respValid) {
        memReqOut := true.B
      }

      val done = (io.mem.reqValid && io.mem.reqReady && io.mem.respValid) ||
        (memReqOut && io.mem.respValid)

      when(done) {
        memReqOut := false.B
        when(wordCnt === (wordsPerLine - 1).U) {
          when(inFlushReg) {
            for (w <- 0 until cfg.ways) {
              when(flushWay === w.U) {
                dirtyRegs(w)(flushSet) := false.B
              }
            }
            // Advance flush cursor
            val lastSet = (flushSet === (cfg.sets - 1).U)
            val lastWay = (flushWay === (cfg.ways - 1).U)
            when(lastSet && lastWay) {
              inFlushReg   := false.B
              io.flushDone := true.B
              state        := State.sIdle
            }.elsewhen(lastSet) {
              flushSet := 0.U
              flushWay := flushWay + 1.U
              state    := State.sFlushScan
            }.otherwise {
              flushSet := flushSet + 1.U
              state    := State.sFlushScan
            }
          }.otherwise {
            wordCnt := 0.U
            state   := State.sRefill
          }
        }.otherwise {
          wordCnt := wordCnt + 1.U
        }
      }
    }

    is(State.sRefill) {
      val lineBaseAddr = Cat(regTag, regIdx, 0.U(offsetBits.W))
      val wordAddr     = lineBaseAddr | Cat(wordCnt, 0.U(2.W))

      io.mem.reqValid := !memReqOut
      io.mem.reqWrite := false.B
      io.mem.reqAddr  := wordAddr
      io.mem.reqWdata := 0.U
      io.mem.reqWmask := 0.U

      when(io.mem.reqValid && io.mem.reqReady && !io.mem.respValid) {
        memReqOut := true.B
      }

      val gotWord = (io.mem.reqValid && io.mem.reqReady && io.mem.respValid) ||
        (memReqOut && io.mem.respValid)

      when(gotWord) {
        memReqOut        := false.B
        lineBuf(wordCnt) := io.mem.respRdata

        when(wordCnt === (wordsPerLine - 1).U) {
          val filledWords = Wire(Vec(wordsPerLine, UInt(32.W)))
          for (w <- 0 until wordsPerLine) {
            val rawW = Mux(wordCnt === w.U, io.mem.respRdata, lineBuf(w))
            filledWords(w) := Mux(
              reqWriteReg && (regWordOff === w.U),
              mergeWord(rawW, reqWdataReg, reqWmaskReg),
              rawW
            )
          }
          lineWriteData := Cat(filledWords.reverse)

          for (w <- 0 until cfg.ways) {
            when(victimWayReg === w.U) {
              lineWriteEn(w) := true.B
              tagArrays(w).write(regIdx, regTag)
              validRegs(w)(regIdx) := true.B
              dirtyRegs(w)(regIdx) := reqWriteReg
            }
          }
          if (cfg.ways == 2) {
            lruRegs(regIdx) := !victimWayReg(0)
          }

          io.cpu.respValid := true.B
          io.cpu.respRdata := Mux(reqWriteReg, 0.U, filledWords(regWordOff))
          state            := State.sIdle
        }.otherwise {
          wordCnt := wordCnt + 1.U
        }
      }
    }

    is(State.sFlushScan) {
      when(flushSlotIsDirty) {
        // SyncReadMem read was triggered combinationally by doFlushRead above
        state := State.sFlushRead
      }.otherwise {
        val lastSet = (flushSet === (cfg.sets - 1).U)
        val lastWay = (flushWay === (cfg.ways - 1).U)
        when(lastSet && lastWay) {
          inFlushReg   := false.B
          io.flushDone := true.B
          state        := State.sIdle
        }.elsewhen(lastSet) {
          flushSet := 0.U
          flushWay := flushWay + 1.U
        }.otherwise {
          flushSet := flushSet + 1.U
        }
      }
    }

    is(State.sFlushRead) {
      val fTag  = if (cfg.ways == 1) rdTags(0) else Mux(flushWay === 0.U, rdTags(0), rdTags(1))
      val fLine = if (cfg.ways == 1) rdLines(0) else Mux(flushWay === 0.U, rdLines(0), rdLines(1))
      victimTagReg := fTag
      wbIdxReg     := flushSet
      lineBuf      := unpackLine(fLine)
      wordCnt      := 0.U
      memReqOut    := false.B
      state        := State.sWriteBack
    }
  }
}
