package myrv.accel

import chisel3._
import chisel3.util._
import myrv.bus.DMemBus

/**
  * Synthesizable Keccak-f[1600] (FIPS 202) + Crypto-Agile Streaming Hardware Sampler.
  *
  * Architecture:
  *   - 1 round/cycle iterative Keccak-f[1600] datapath (24 cycles/permutation)
  *   - Tightly-coupled 128-bit streaming bit-buffer sampler fed directly from Keccak state lanes:
  *       * Zero intermediate RAM state[] or buf[] copies
  *       * Zero branch mispredictions (combinational compare -> write-enable)
  *       * Automatic multi-block re-permutation across SHAKE128 (168B) / SHAKE256 (136B) boundaries
  *       * Supports up to N = 1024 sampled coefficients in two R0+W0 Simple Dual-Port BRAM banks
  *         (outEven/outOdd), enabling 1-cycle 2x16-bit packed CPU reads for ML-KEM/Falcon!
  *   - Crypto-agile sampling modes:
  *       * 0 = SAMP_UNIFORM : universal bit-width (1..24b) + mask + boundQ rejection
  *                            (ML-KEM 12b/<3329, ML-DSA 24b&0x7FFFFF/<8380417, Falcon 14b/<12289, Aigis 13b/<7681)
  *       * 1 = SAMP_CBD2    : ML-KEM eta=2 centered binomial distribution (4b -> [-2, 2])
  *       * 2 = SAMP_CBD3    : ML-KEM eta=3 centered binomial distribution (6b -> [-3, 3])
  *       * 3 = SAMP_ETA2    : ML-DSA eta=2 rejection (4b < 15 -> 2 - (t % 5))
  *       * 4 = SAMP_ETA4    : ML-DSA eta=4 rejection (4b < 9  -> 4 - t)
  *       * 5 = SAMP_GAMMA1  : ML-DSA gamma1 unpacking (18b/20b -> bound - raw)
  *
  * Memory Map (base 0x1001_0000):
  *   0x0000 .. 0x00C4 : STATE[0..49]      (R/W 50 x 32-bit LE words = 25 x 64-bit lanes)
  *   0x00D0           : CTRL / STATUS
  *       * W bit 0 = 1 : start 24-round Keccak-f[1600] permutation
  *       * W bit 1 = 1 : clear all 1600 state bits & stop sampler in 1 cycle
  *       * R bit 0     : anyBusy (1 = permute or sampler running)
  *       * R bit 1     : sampActive
  *   0x0100 .. 0x01C4 : STATE_XOR[0..49]  (W XORs masked wdata into STATE[i]; R returns STATE[i])
  *   0x0200           : SAMP_CTRL
  *       * W [2:0]   = sampMode (0..5)
  *       * W [3]     = rateMode (0 = SHAKE128 / 21 lanes; 1 = SHAKE256 / 17 lanes)
  *       * W [4]     = outPack16 (0 = 32-bit reads; 1 = 2x16-bit packed reads from SAMP_OUT)
  *       * W [12:8]  = sampBits (1..24, used by SAMP_UNIFORM & SAMP_GAMMA1)
  *       * W [26:16] = targetN (1..1024, e.g. 256)
  *   0x0204           : SAMP_BOUND        (R/W 32-bit Q or GAMMA1)
  *   0x0208           : SAMP_MASK         (R/W 24-bit mask)
  *   0x1000 .. 0x1FFC : SAMP_OUT[0..1023] (R sampled coefficients; auto-stalls while busy)
  */
class KeccakAccel extends Module {
  val io = IO(new Bundle {
    val bus = Flipped(new DMemBus)
  })

  private val SAMP_UNIFORM = 0.U(3.W)
  private val SAMP_CBD2    = 1.U(3.W)
  private val SAMP_CBD3    = 2.U(3.W)
  private val SAMP_ETA2    = 3.U(3.W)
  private val SAMP_ETA4    = 4.U(3.W)
  private val SAMP_GAMMA1  = 5.U(3.W)

  // FIPS 202 round constants (RC[0..23])
  private val rcTable = VecInit(
    Seq(
      "h0000000000000001", "h0000000000008082",
      "h800000000000808a", "h8000000080008000",
      "h000000000000808b", "h0000000080000001",
      "h8000000080008081", "h8000000000008009",
      "h000000000000008a", "h0000000000000088",
      "h0000000080008009", "h000000008000000a",
      "h000000008000808b", "h800000000000008b",
      "h8000000000008089", "h8000000000008003",
      "h8000000000008002", "h8000000000000080",
      "h000000000000800a", "h800000008000000a",
      "h8000000080008081", "h8000000000008080",
      "h0000000080000001", "h8000000080008008"
    ).map(_.U(64.W))
  )

  private val rhoOffsets: Array[Int] = Array(
     0,  1, 62, 28, 27,
    36, 44,  6, 55, 20,
     3, 10, 43, 25, 39,
    41, 45, 15, 21,  8,
    18,  2, 61, 56, 14
  )

  private def rol64(v: UInt, shift: Int): UInt = {
    val s = shift & 63
    if (s == 0) v else Cat(v(63 - s, 0), v(63, 64 - s))
  }

  private def mergeBytes(oldW: UInt, newW: UInt, mask: UInt): UInt = {
    val bs = (0 until 4).map(b => Mux(mask(b), newW((b + 1) * 8 - 1, b * 8), oldW((b + 1) * 8 - 1, b * 8)))
    Cat(bs.reverse)
  }

  private def maskBytes(w: UInt, mask: UInt): UInt = {
    val bs = (0 until 4).map(b => Mux(mask(b), w((b + 1) * 8 - 1, b * 8), 0.U(8.W)))
    Cat(bs.reverse)
  }

  // ----------------
  // Keccak-f[1600] State & Round Datapath
  // ----------------
  val state = RegInit(VecInit(Seq.fill(25)(0.U(64.W))))
  val busy  = RegInit(false.B)
  val round = RegInit(0.U(5.W))

  val c = VecInit((0 until 5).map { x =>
    state(x) ^ state(x + 5) ^ state(x + 10) ^ state(x + 15) ^ state(x + 20)
  })
  val d = VecInit((0 until 5).map { x =>
    c((x + 4) % 5) ^ rol64(c((x + 1) % 5), 1)
  })

  val b = Array.ofDim[UInt](25)
  for (y <- 0 until 5; x <- 0 until 5) {
    val idx  = x + 5 * y
    val t    = state(idx) ^ d(x)
    val rot  = rol64(t, rhoOffsets(idx))
    val newX = y
    val newY = (2 * x + 3 * y) % 5
    b(newX + 5 * newY) = rot
  }

  val nextState = Wire(Vec(25, UInt(64.W)))
  for (y <- 0 until 5; x <- 0 until 5) {
    val idx = x + 5 * y
    val b0  = b(idx)
    val b1  = b(((x + 1) % 5) + 5 * y)
    val b2  = b(((x + 2) % 5) + 5 * y)
    val chi = b0 ^ ((~b1) & b2)
    nextState(idx) := (if (idx == 0) chi ^ rcTable(round) else chi)
  }

  // ----------------
  // Tightly-Coupled Streaming Hardware Sampler
  // ----------------
  val sampActive    = RegInit(false.B)
  val sampMode      = RegInit(0.U(3.W))
  val sampRateMode  = RegInit(false.B) // 0=SHAKE128 (21 lanes), 1=SHAKE256 (17 lanes)
  val sampOutPack16 = RegInit(false.B)
  val sampBits      = RegInit(12.U(5.W))
  val sampTargetN   = RegInit(256.U(11.W))
  val sampBound     = RegInit(3329.U(32.W))
  val sampMask      = RegInit("hfff".U(24.W))

  val sampBitBuf    = RegInit(0.U(128.W))
  val sampBitCnt    = RegInit(0.U(8.W))
  val sampLaneIdx   = RegInit(0.U(5.W))
  val sampOutCnt    = RegInit(0.U(11.W))

  // Two Simple Dual-Port BRAM banks (strictly R0 + W0 -> Vivado friendly)
  // outEven holds coeffs 0, 2, 4, ... ; outOdd holds coeffs 1, 3, 5, ...
  val outEven = SyncReadMem(512, UInt(32.W))
  val outOdd  = SyncReadMem(512, UInt(32.W))

  val outEvenWrEn   = WireDefault(false.B)
  val outEvenWrAddr = WireDefault(0.U(9.W))
  val outEvenWrData = WireDefault(0.U(32.W))
  val outOddWrEn    = WireDefault(false.B)
  val outOddWrAddr  = WireDefault(0.U(9.W))
  val outOddWrData  = WireDefault(0.U(32.W))

  when(outEvenWrEn) { outEven.write(outEvenWrAddr, outEvenWrData) }
  when(outOddWrEn)  { outOdd.write(outOddWrAddr, outOddWrData) }

  // ----------------
  // MMIO Bus Decode
  // ----------------
  val reqAddr       = io.bus.reqAddr
  val isSampOutZone = reqAddr(15, 12) === "h1".U  // 0x1000..0x1FFC
  val isSampRegZone = reqAddr(15, 8) === "h02".U  // 0x0200..0x0208
  val isLegacyZone  = reqAddr(15, 9) === 0.U      // 0x0000..0x01FC

  val isXorWindow = reqAddr(8)
  val wordIdx     = reqAddr(7, 2) // 0..63
  val isStateIdx  = isLegacyZone && (wordIdx < 50.U)
  val isCtrlAddr  = isLegacyZone && !isXorWindow && (wordIdx === 52.U) // 0x0D0
  val sampRegOff  = reqAddr(5, 2)

  val anyBusy      = busy || sampActive
  val isStatusRead = io.bus.reqValid && !io.bus.reqWrite && isCtrlAddr
  io.bus.reqReady := !anyBusy || isStatusRead

  val cpuFire = io.bus.reqValid && io.bus.reqReady

  // CPU Read ports on outEven/outOdd (active when !anyBusy)
  val outWordOff   = reqAddr(11, 2) // 0..1023
  val outPackIdx   = reqAddr(10, 2) // 0..511
  val cpuReadSamp  = cpuFire && !io.bus.reqWrite && isSampOutZone
  val outEvenRdEn  = cpuReadSamp && (sampOutPack16 || !outWordOff(0))
  val outOddRdEn   = cpuReadSamp && (sampOutPack16 || outWordOff(0))
  val outEvenRdAdr = Mux(sampOutPack16, outPackIdx, outWordOff(9, 1))
  val outOddRdAdr  = Mux(sampOutPack16, outPackIdx, outWordOff(9, 1))

  val outEvenRdData = outEven.read(outEvenRdAdr, outEvenRdEn)
  val outOddRdData  = outOdd.read(outOddRdAdr, outOddRdEn)

  val respValidReg     = RegInit(false.B)
  val respDataReg      = RegInit(0.U(32.W))
  val respFromSampOut  = RegInit(false.B)
  val respSampPack16   = RegInit(false.B)
  val respSampOddSel   = RegInit(false.B)

  val sampRdOut = Mux(
    respSampPack16,
    Cat(outOddRdData(15, 0), outEvenRdData(15, 0)),
    Mux(respSampOddSel, outOddRdData, outEvenRdData)
  )

  io.bus.respValid := respValidReg
  io.bus.respRdata := Mux(respFromSampOut, sampRdOut, respDataReg)

  val laneIdx  = wordIdx(5, 1) // 0..24
  val isHiWord = wordIdx(0)
  val curLane  = state(Mux(isStateIdx, laneIdx, 0.U))
  val curWord  = Mux(isHiWord, curLane(63, 32), curLane(31, 0))

  // ----------------
  // Keccak Permutation Engine
  // ----------------
  when(busy) {
    state := nextState
    when(round === 23.U) {
      busy  := false.B
      round := 0.U
    }.otherwise {
      round := round + 1.U
    }
  }

  // ----------------
  // Streaming Sampler Engine (runs whenever sampActive && !busy)
  // ----------------
  val rateLanes = Mux(sampRateMode, 17.U(5.W), 21.U(5.W))
  val consumeBits = MuxLookup(sampMode, sampBits)(
    Seq(
      SAMP_UNIFORM -> sampBits,
      SAMP_CBD2    -> 4.U(5.W),
      SAMP_CBD3    -> 6.U(5.W),
      SAMP_ETA2    -> 4.U(5.W),
      SAMP_ETA4    -> 4.U(5.W),
      SAMP_GAMMA1  -> sampBits
    )
  )

  when(sampActive && !busy) {
    when(sampOutCnt >= sampTargetN) {
      sampActive := false.B
    }.elsewhen(sampBitCnt < 64.U && sampLaneIdx < rateLanes) {
      // Refill 64-bit lane directly from Keccak state registers
      val laneVal = state(sampLaneIdx)
      val shifted = (laneVal.pad(128) << sampBitCnt(5, 0))(127, 0)
      sampBitBuf  := sampBitBuf | shifted
      sampBitCnt  := sampBitCnt + 64.U
      sampLaneIdx := sampLaneIdx + 1.U
    }.elsewhen(sampBitCnt >= consumeBits) {
      // Consume 1 candidate from low bits of sampBitBuf
      sampBitBuf := sampBitBuf >> consumeBits
      sampBitCnt := sampBitCnt - consumeBits

      val accept = WireDefault(false.B)
      val coeff  = WireDefault(0.U(32.W))

      switch(sampMode) {
        is(SAMP_UNIFORM) {
          val raw = (sampBitBuf(23, 0) & sampMask).pad(32)
          accept := raw < sampBound
          coeff  := raw
        }
        is(SAMP_CBD2) {
          val bits = sampBitBuf(3, 0)
          val aSum = (bits(0) +& bits(1)).pad(32).asSInt
          val bSum = (bits(2) +& bits(3)).pad(32).asSInt
          accept := true.B
          coeff  := (aSum - bSum).asUInt
        }
        is(SAMP_CBD3) {
          val bits = sampBitBuf(5, 0)
          val aSum = ((bits(0) +& bits(1)) +& bits(2)).pad(32).asSInt
          val bSum = ((bits(3) +& bits(4)) +& bits(5)).pad(32).asSInt
          accept := true.B
          coeff  := (aSum - bSum).asUInt
        }
        is(SAMP_ETA2) {
          val t     = sampBitBuf(3, 0)
          val tMod5 = Mux(t >= 10.U, t - 10.U, Mux(t >= 5.U, t - 5.U, t))
          accept := t < 15.U
          coeff  := (2.S(32.W) - tMod5.pad(32).asSInt).asUInt
        }
        is(SAMP_ETA4) {
          val t = sampBitBuf(3, 0)
          accept := t < 9.U
          coeff  := (4.S(32.W) - t.pad(32).asSInt).asUInt
        }
        is(SAMP_GAMMA1) {
          val raw = (sampBitBuf(23, 0) & sampMask).pad(32).asSInt
          accept := true.B
          coeff  := (sampBound.asSInt - raw).asUInt
        }
      }

      when(accept) {
        when(!sampOutCnt(0)) {
          outEvenWrEn   := true.B
          outEvenWrAddr := sampOutCnt(9, 1)
          outEvenWrData := coeff
        }.otherwise {
          outOddWrEn   := true.B
          outOddWrAddr := sampOutCnt(9, 1)
          outOddWrData := coeff
        }
        sampOutCnt := sampOutCnt + 1.U
        when(sampOutCnt === (sampTargetN - 1.U)) {
          sampActive := false.B
        }
      }
    }.otherwise {
      // Current Keccak block exhausted -> auto-trigger next 24-round permutation
      // (preserve leftover sampBitCnt bits in sampBitBuf for seamless cross-block streaming!)
      busy        := true.B
      round       := 0.U
      sampLaneIdx := 0.U
    }
  }

  // ----------------
  // CPU Bus Read / Write Handling
  // ----------------
  respValidReg    := false.B
  respFromSampOut := false.B

  when(cpuFire) {
    respValidReg := true.B
    when(!io.bus.reqWrite) {
      when(isSampOutZone) {
        respFromSampOut := true.B
        respSampPack16  := sampOutPack16
        respSampOddSel  := outWordOff(0)
      }.elsewhen(isSampRegZone) {
        respDataReg := MuxLookup(sampRegOff, 0.U(32.W))(
          Seq(
            0.U -> Cat(0.U(5.W), sampTargetN, 0.U(3.W), sampBits, 0.U(3.W), sampOutPack16, sampRateMode, sampMode),
            1.U -> sampBound,
            2.U -> sampMask.pad(32)
          )
        )
      }.elsewhen(isCtrlAddr) {
        respDataReg := Cat(0.U(30.W), sampActive, anyBusy)
      }.elsewhen(isStateIdx) {
        respDataReg := curWord
      }.otherwise {
        respDataReg := 0.U
      }
    }.otherwise {
      respDataReg := 0.U
      when(isCtrlAddr) {
        when(io.bus.reqWdata(1)) {
          for (i <- 0 until 25) {
            state(i) := 0.U
          }
          busy       := false.B
          round      := 0.U
          sampActive := false.B
        }.elsewhen(io.bus.reqWdata(0)) {
          busy  := true.B
          round := 0.U
        }
      }.elsewhen(isStateIdx) {
        val updatedWord = Mux(
          isXorWindow,
          curWord ^ maskBytes(io.bus.reqWdata, io.bus.reqWmask),
          mergeBytes(curWord, io.bus.reqWdata, io.bus.reqWmask)
        )
        val updatedLane = Mux(isHiWord, Cat(updatedWord, curLane(31, 0)), Cat(curLane(63, 32), updatedWord))
        state(laneIdx) := updatedLane
      }.elsewhen(isSampRegZone) {
        switch(sampRegOff) {
          is(0.U) {
            // SAMP_CTRL write: configure and start Keccak + Streaming Sampler!
            sampMode      := io.bus.reqWdata(2, 0)
            sampRateMode  := io.bus.reqWdata(3)
            sampOutPack16 := io.bus.reqWdata(4)
            sampBits      := io.bus.reqWdata(12, 8)
            sampTargetN   := io.bus.reqWdata(26, 16)
            sampBitBuf    := 0.U
            sampBitCnt    := 0.U
            sampLaneIdx   := 0.U
            sampOutCnt    := 0.U
            sampActive    := true.B
            busy          := true.B
            round         := 0.U
          }
          is(1.U) { sampBound := io.bus.reqWdata }
          is(2.U) { sampMask  := io.bus.reqWdata(23, 0) }
        }
      }
    }
  }
}
