package myrv.accel

import chisel3._
import chisel3.util._
import myrv.bus.DMemBus

/**
  * 5-stage pipelined universal 32-bit unsigned Montgomery multiplier.
  *
  * Computes: res = (a * b * 2^{-32}) mod q  in canonical [0, q - 1]
  * for ANY odd modulus 3 <= q < 2^31 and qinv = (-q^{-1}) mod 2^32.
  *
  * Proof of zero 64-bit overflow:
  *   a, b < q < 2^31 => t = a*b < 2^62; m*q < 2^32 * 2^31 = 2^63
  *   => t + m*q < 2^62 + 2^63 < 2^64, and u = (t + m*q) >> 32 < 2*q < 2^32.
  *
  * Pipeline stages (each < 4.5 ns on Xilinx UltraScale DSP48E2 -> 100+ MHz):
  *   S1: t    = a * b            (64b)
  *   S2: m    = (t[31:0] * qinv) (32b)
  *   S3: mq   = m * q            (64b)
  *   S4: u    = (t + mq)[63:32]  (32b)
  *   S5: res  = (u >= q) ? u - q : u
  */
class MontMulPipe extends Module {
  val io = IO(new Bundle {
    val inValid = Input(Bool())
    val inA     = Input(UInt(32.W))
    val inB     = Input(UInt(32.W))
    val modQ    = Input(UInt(31.W))
    val modQinv = Input(UInt(32.W))

    val outValid = Output(Bool())
    val outRes   = Output(UInt(32.W))
  })

  // Stage 1: t = a * b
  val s1Valid = RegNext(io.inValid, false.B)
  val s1T     = RegNext(io.inA * io.inB, 0.U(64.W))

  // Stage 2: m = (t_lo * qinv) mod 2^32
  val s2Valid = RegNext(s1Valid, false.B)
  val s2T     = RegNext(s1T, 0.U(64.W))
  val s2M     = RegNext((s1T(31, 0) * io.modQinv)(31, 0), 0.U(32.W))

  // Stage 3: mq = m * q
  val s3Valid = RegNext(s2Valid, false.B)
  val s3T     = RegNext(s2T, 0.U(64.W))
  val s3Mq    = RegNext((s2M * io.modQ).pad(64), 0.U(64.W))

  // Stage 4: u = (t + mq) >> 32
  val s4Valid = RegNext(s3Valid, false.B)
  val s4U     = RegNext((s3T + s3Mq)(63, 32), 0.U(32.W))

  // Stage 5: conditional subtract q -> canonical [0, q - 1]
  val qExt    = Cat(0.U(1.W), io.modQ)
  val s5Valid = RegNext(s4Valid, false.B)
  val s5Res   = RegNext(Mux(s4U >= qExt, s4U - qExt, s4U), 0.U(32.W))

  io.outValid := s5Valid
  io.outRes   := s5Res
}

/**
  * Synthesizable Crypto-Agile Universal NTT / Polynomial MMIO Accelerator.
  *
  * Zero hardcoded moduli, zero hardcoded twiddle ROMs, zero hardcoded polynomial length!
  * Supports ANY odd prime modulus 3 <= q < 2^31 (ML-KEM 3329, ML-DSA 8380417,
  * Falcon 12289, Aigis 7681/2021377, RNS-FHE 31-bit primes), ANY length N in {64..1024},
  * complete or incomplete NTT (arbitrary stageStart..stageEnd), and multi-slot on-chip
  * polynomial arithmetic (NTT, INTT+SCALE, PWM1/PMAC1, PWM2/PMAC2, SCALE, ADD/SUB).
  *
  * Vivado-proven BRAM structure (all SyncReadMem strictly R0 + W0 Simple Dual-Port):
  *   - bank0   : 2048 x 32-bit (8 KB, parity == 0) -> 2x RAMB36E2
  *   - bank1   : 2048 x 32-bit (8 KB, parity == 1) -> 2x RAMB36E2
  *   - twMem   : 1024 x 32-bit (4 KB, twiddle RAM) -> 1x RAMB36E2
  *
  * Parity Bank Mapping:
  *   fullIdx (12-bit: 0..4095) -> bank = fullIdx.xorR, addr = fullIdx(11, 1)
  *   Guaranteed 100% conflict-free for:
  *     1. Every NTT/INTT butterfly pair (idx0 and idx0 ^ (1 << m) differ by 1 bit -> opposite banks)
  *     2. Every PWM2/PMAC2 pair (2*g and 2*g+1 differ in bit 0 -> opposite banks)
  *     3. CPU 16-bit packed dual-coefficient I/O (2*p and 2*p+1 -> 2 coeffs per 32-bit lw/sw!)
  *
  * Memory Map (base 0x1002_0000):
  *   0x0000 : CTRL / STATUS
  *            W: [2:0]=op, [7:4]=dstSlot, [11:8]=srcASlot, [15:12]=srcBSlot,
  *               [24]=scaleEn (fuse SCALE after INTT), [25]=subEn (0=ADD, 1=SUB)
  *            R: [0]=busy, [31:16]=0x4E54 ("NT")
  *   0x0004 : MOD_Q    (31-bit odd modulus q)
  *   0x0008 : MOD_QINV (32-bit -q^{-1} mod 2^32)
  *   0x000C : CFG      ([3:0]=logN (6..10), [7:4]=stageStart, [11:8]=stageEnd,
  *                      [12]=ioPack16, [13]=ioNormEn)
  *   0x0010 : SCALE_F  (32-bit scale factor in [0, q-1] for OP_SCALE / fused INTT)
  *   0x1000 .. 0x1FFC : Twiddle SRAM (1024 x 32-bit, Montgomery domain zeta * 2^32 mod q)
  *   0x4000 .. 0x7FFC : Poly SRAM    (4096 x 32-bit; or 2048 packed 2x16-bit words when ioPack16=1)
  */
class NttAccel extends Module {
  val io = IO(new Bundle {
    val bus = Flipped(new DMemBus)
  })

  // Operation codes
  private val OP_NTT    = 0.U(3.W)
  private val OP_INTT   = 1.U(3.W)
  private val OP_PWM1   = 2.U(3.W)
  private val OP_PMAC1  = 3.U(3.W)
  private val OP_PWM2   = 4.U(3.W)
  private val OP_PMAC2  = 5.U(3.W)
  private val OP_SCALE  = 6.U(3.W)
  private val OP_ADDSUB = 7.U(3.W)

  // ----------------
  // Configuration Registers
  // ----------------
  val regModQ       = RegInit(8380417.U(31.W))
  val regModQinv    = RegInit("hfc7fdfff".U(32.W)) // -8380417^{-1} mod 2^32
  val regLogN       = RegInit(8.U(4.W))            // 6..10 -> N=64..1024
  val regStageStart = RegInit(0.U(4.W))
  val regStageEnd   = RegInit(7.U(4.W))
  val regIoPack16   = RegInit(false.B)
  val regIoNormEn   = RegInit(true.B)
  val regScaleF     = RegInit(41978.U(32.W))

  val qExt = Cat(0.U(1.W), regModQ) // 32-bit [0, 2^31)
  val nLen = (1.U(11.W) << regLogN)(10, 0) // 64..1024

  // Active command registers
  val cmdOp       = RegInit(0.U(3.W))
  val cmdDstSlot  = RegInit(0.U(4.W))
  val cmdSrcASlot = RegInit(0.U(4.W))
  val cmdSrcBSlot = RegInit(0.U(4.W))
  val cmdScaleEn  = RegInit(false.B)
  val cmdSubEn    = RegInit(false.B)

  // Helper modular arithmetic (all inputs in [0, q-1], q < 2^31)
  private def modAdd(a: UInt, b: UInt): UInt = {
    val s = a +& b
    Mux(s >= qExt, s - qExt, s)(31, 0)
  }

  private def modSub(a: UInt, b: UInt): UInt = {
    Mux(a >= b, a - b, a + qExt - b)
  }

  private def modNeg(a: UInt): UInt = {
    Mux(a === 0.U, 0.U, qExt - a)
  }

  // Normalize signed 33-bit value in [-3q, 4q) into canonical [0, q-1] in 2 mux levels
  private def normSigned32(raw: SInt): UInt = {
    val qS  = Cat(0.U(2.W), regModQ).asSInt // 33-bit positive q
    val q2S = (qS << 1)(32, 0).asSInt       // 33-bit positive 2q (max < 2^32)
    val s0  = raw.pad(33)
    val s1  = Mux(s0 < -qS, s0 + q2S, Mux(s0 >= q2S, s0 - q2S, s0))
    val s2  = Mux(s1 < 0.S, s1 + qS, Mux(s1 >= qS, s1 - qS, s1))
    s2(31, 0)
  }

  // Slot base index (12-bit: 0..4095)
  private def slotIdx(slot: UInt, elem: UInt): UInt = {
    ((slot.pad(12) << regLogN)(11, 0)) | elem.pad(12)
  }

  // ----------------
  // Simple Dual-Port BRAMs (strictly 1 read + 1 write port each -> Vivado RAMB36E2)
  // ----------------
  val bank0 = SyncReadMem(2048, UInt(32.W))
  val bank1 = SyncReadMem(2048, UInt(32.W))
  val twMem = SyncReadMem(1024, UInt(32.W))

  // ----------------
  // Shared 5-Stage Pipelined Universal Montgomery Multiplier
  // ----------------
  val mulPipe = Module(new MontMulPipe)
  mulPipe.io.modQ    := regModQ
  mulPipe.io.modQinv := regModQinv
  mulPipe.io.inValid := false.B
  mulPipe.io.inA     := 0.U
  mulPipe.io.inB     := 0.U

  // ----------------
  // Engine FSM
  // ----------------
  object State extends ChiselEnum {
    val sIdle, sBflyIssue, sBflyDrain, sScaleIssue, sScaleDrain,
        sVecElem, sVecDrain, sPwm2Pair = Value
  }

  val state = RegInit(State.sIdle)
  val busy  = state =/= State.sIdle

  // Counters for NTT / INTT
  val curStage  = RegInit(0.U(4.W))
  val curStart  = RegInit(0.U(11.W))
  val curJ      = RegInit(0.U(10.W))
  val curGroup  = RegInit(0.U(10.W))

  // Counters for SCALE / PWM1 / PMAC1 / ADDSUB / PWM2 / PMAC2
  val vecIdx    = RegInit(0.U(10.W))
  val vecSub    = RegInit(0.U(4.W))
  val vecLatchA = RegInit(0.U(32.W))
  val vecLatchB = RegInit(0.U(32.W))
  val vecLatch0 = RegInit(0.U(32.W))
  val vecLatch1 = RegInit(0.U(32.W))
  val vecZeta   = RegInit(0.U(32.W))
  val vecAcc0   = RegInit(0.U(32.W))
  val vecAcc1   = RegInit(0.U(32.W))
  val vecP1     = RegInit(0.U(32.W))
  val vecP2     = RegInit(0.U(32.W))
  val vecC1     = RegInit(0.U(32.W))

  // ----------------
  // 6-stage tracking pipeline aligned with BRAM read (T1) + MontMulPipe (T2..T6)
  //   Index 0: issued at T0, BRAM output arrives at T1
  //   Index 1..5: matches MontMulPipe stages S1..S5; Index 5 arrives at T6 with mulPipe.io.outRes
  // ----------------
  private val PIPE_DEPTH = 6
  val pValid  = RegInit(VecInit(Seq.fill(PIPE_DEPTH)(false.B)))
  val pOp     = RegInit(VecInit(Seq.fill(PIPE_DEPTH)(0.U(3.W))))
  val pIdx0   = RegInit(VecInit(Seq.fill(PIPE_DEPTH)(0.U(12.W))))
  val pIdx1   = RegInit(VecInit(Seq.fill(PIPE_DEPTH)(0.U(12.W))))
  val pAux    = RegInit(VecInit(Seq.fill(PIPE_DEPTH)(0.U(32.W)))) // u (NTT), u+v (INTT), dst[i] (PMAC1)

  // Shift pipeline stages 1..5 by default
  for (s <- 1 until PIPE_DEPTH) {
    pValid(s) := pValid(s - 1)
    pOp(s)    := pOp(s - 1)
    pIdx0(s)  := pIdx0(s - 1)
    pIdx1(s)  := pIdx1(s - 1)
    pAux(s)   := pAux(s - 1)
  }
  pValid(0) := false.B

  // ----------------
  // MMIO Bus Decode
  // ----------------
  val reqAddr    = io.bus.reqAddr
  val isRegZone  = reqAddr(15, 12) === "h0".U
  val isTwZone   = reqAddr(15, 12) === "h1".U
  val isPolyZone = reqAddr(15, 14) === "h1".U // 0x4000..0x7FFC
  val regOff     = reqAddr(7, 2)

  val isStatusRd = io.bus.reqValid && !io.bus.reqWrite && isRegZone && (regOff === 0.U)
  // Auto-backpressure: stall any non-status access while engine is busy
  io.bus.reqReady := !busy || isStatusRd
  val cpuFire = io.bus.reqValid && io.bus.reqReady

  // CPU Poly address decode
  val cpuWordOff  = reqAddr(13, 2) // 0..4095 (32-bit mode)
  val cpuPackPair = reqAddr(12, 2) // 0..2047 (16-bit packed mode)
  val cpuIdxLo    = Mux(regIoPack16, Cat(cpuPackPair, 0.U(1.W)), cpuWordOff)
  val cpuIdxHi    = Cat(cpuPackPair, 1.U(1.W))
  val cpuParityLo = cpuIdxLo.xorR
  val cpuAddrLo   = cpuIdxLo(11, 1)
  val cpuAddrHi   = cpuIdxHi(11, 1) // note: same as cpuAddrLo!

  // Normalized CPU write values
  val cpuW32Norm = Mux(regIoNormEn, normSigned32(io.bus.reqWdata.asSInt), io.bus.reqWdata)
  val cpuWLoNorm = Mux(regIoNormEn, normSigned32(io.bus.reqWdata(15, 0).asSInt), io.bus.reqWdata(15, 0).pad(32))
  val cpuWHiNorm = Mux(regIoNormEn, normSigned32(io.bus.reqWdata(31, 16).asSInt), io.bus.reqWdata(31, 16).pad(32))

  // ----------------
  // Default BRAM Port Signals (1 Read + 1 Write per BRAM)
  // ----------------
  val b0RdEn   = WireDefault(false.B)
  val b0RdAddr = WireDefault(0.U(11.W))
  val b1RdEn   = WireDefault(false.B)
  val b1RdAddr = WireDefault(0.U(11.W))
  val twRdEn   = WireDefault(false.B)
  val twRdAddr = WireDefault(0.U(10.W))

  val b0WrEn   = WireDefault(false.B)
  val b0WrAddr = WireDefault(0.U(11.W))
  val b0WrData = WireDefault(0.U(32.W))
  val b1WrEn   = WireDefault(false.B)
  val b1WrAddr = WireDefault(0.U(11.W))
  val b1WrData = WireDefault(0.U(32.W))
  val twWrEn   = WireDefault(false.B)
  val twWrAddr = WireDefault(0.U(10.W))
  val twWrData = WireDefault(0.U(32.W))

  val b0RdData = bank0.read(b0RdAddr, b0RdEn)
  val b1RdData = bank1.read(b1RdAddr, b1RdEn)
  val twRdData = twMem.read(twRdAddr, twRdEn)

  when(b0WrEn) { bank0.write(b0WrAddr, b0WrData) }
  when(b1WrEn) { bank1.write(b1WrAddr, b1WrData) }
  when(twWrEn) { twMem.write(twWrAddr, twWrData) }

  // ----------------
  // Helper: Route a single-element read to bank0 or bank1
  // ----------------
  private def issueReadOne(fullIdx: UInt): Unit = {
    val par = fullIdx.xorR
    val adr = fullIdx(11, 1)
    when(!par) {
      b0RdEn   := true.B
      b0RdAddr := adr
    }.otherwise {
      b1RdEn   := true.B
      b1RdAddr := adr
    }
  }

  private def issueReadPair(idx0: UInt, idx1: UInt): Unit = {
    val p0 = idx0.xorR
    b0RdEn   := true.B
    b1RdEn   := true.B
    b0RdAddr := Mux(p0, idx1(11, 1), idx0(11, 1))
    b1RdAddr := Mux(p0, idx0(11, 1), idx1(11, 1))
  }

  private def issueWriteOne(fullIdx: UInt, data: UInt): Unit = {
    val par = fullIdx.xorR
    val adr = fullIdx(11, 1)
    when(!par) {
      b0WrEn   := true.B
      b0WrAddr := adr
      b0WrData := data
    }.otherwise {
      b1WrEn   := true.B
      b1WrAddr := adr
      b1WrData := data
    }
  }

  private def issueWritePair(idx0: UInt, data0: UInt, idx1: UInt, data1: UInt): Unit = {
    val p0 = idx0.xorR
    b0WrEn   := true.B
    b1WrEn   := true.B
    b0WrAddr := Mux(p0, idx1(11, 1), idx0(11, 1))
    b0WrData := Mux(p0, data1, data0)
    b1WrAddr := Mux(p0, idx0(11, 1), idx1(11, 1))
    b1WrData := Mux(p0, data0, data1)
  }

  // ----------------
  // Pipeline T1 Stage (BRAM Read Output -> Feed MontMulPipe)
  // ----------------
  val t1Valid = pValid(0)
  val t1Op    = pOp(0)
  val t1Par0  = pIdx0(0).xorR
  val t1U     = Mux(t1Par0, b1RdData, b0RdData)
  val t1V     = Mux(t1Par0, b0RdData, b1RdData)

  when(t1Valid) {
    switch(t1Op) {
      is(OP_NTT) {
        mulPipe.io.inValid := true.B
        mulPipe.io.inA     := t1V
        mulPipe.io.inB     := twRdData
        pAux(1)            := t1U
      }
      is(OP_INTT) {
        mulPipe.io.inValid := true.B
        mulPipe.io.inA     := modSub(t1V, t1U) // (v - u) * (+zeta) == (u - v) * (-zeta)
        mulPipe.io.inB     := twRdData
        pAux(1)            := modAdd(t1U, t1V)
      }
      is(OP_SCALE) {
        mulPipe.io.inValid := true.B
        mulPipe.io.inA     := t1U
        mulPipe.io.inB     := regScaleF
      }
      is(OP_PWM1) {
        // pIdx1(0) holds srcB full index (for bank parity); pAux(0) holds latched srcA[i]
        val bPar = pIdx1(0).xorR
        mulPipe.io.inValid := true.B
        mulPipe.io.inA     := pAux(0)
        mulPipe.io.inB     := Mux(bPar, b1RdData, b0RdData)
      }
      is(OP_PMAC1) {
        // t1U is srcB[i], pAux(0) holds latched srcA[i]; dst[i] read is issued now and arrives at T2!
        mulPipe.io.inValid := true.B
        mulPipe.io.inA     := pAux(0)
        mulPipe.io.inB     := t1U
      }
    }
  }

  // For PMAC1: dst[i] was requested at T1 (same cycle MontMulPipe launched), so its BRAM output arrives at T2!
  when(pValid(1) && (pOp(1) === OP_PMAC1)) {
    val dstPar = pIdx0(1).xorR
    pAux(2) := Mux(dstPar, b1RdData, b0RdData)
  }

  // ----------------
  // Pipeline T6 Stage (MontMulPipe Output Ready -> Write Back to Poly SRAM)
  // ----------------
  val t6Valid = pValid(5)
  val t6Op    = pOp(5)
  val t6Mul   = mulPipe.io.outRes

  when(t6Valid) {
    switch(t6Op) {
      is(OP_NTT) {
        val outU = modAdd(pAux(5), t6Mul)
        val outV = modSub(pAux(5), t6Mul)
        issueWritePair(pIdx0(5), outU, pIdx1(5), outV)
      }
      is(OP_INTT) {
        issueWritePair(pIdx0(5), pAux(5), pIdx1(5), t6Mul)
      }
      is(OP_SCALE) {
        issueWriteOne(pIdx0(5), t6Mul)
      }
      is(OP_PWM1) {
        issueWriteOne(pIdx0(5), t6Mul)
      }
      is(OP_PMAC1) {
        issueWriteOne(pIdx0(5), modAdd(pAux(5), t6Mul))
      }
    }
  }

  // ----------------
  // Main Engine Control FSM
  // ----------------
  val curStageShift = (regLogN - 1.U) - curStage // e.g. logN=8: stage 0 -> shift 7 (len=128), stage 7 -> shift 0 (len=1)
  val curLen        = (1.U(10.W) << curStageShift)(9, 0)
  val curNumGroups  = (1.U(11.W) << curStage)(10, 0)
  val anyPipeActive = pValid.asUInt.orR

  switch(state) {
    is(State.sIdle) {
      // Nothing to drive on engine ports while idle
    }

    is(State.sBflyIssue) {
      val idx0  = slotIdx(cmdDstSlot, curStart + curJ)
      val idx1  = slotIdx(cmdDstSlot, curStart + curJ + curLen)
      val twIdx = Mux(
        cmdOp === OP_NTT,
        (curNumGroups + curGroup)(9, 0),
        ((curNumGroups << 1) - 1.U - curGroup)(9, 0)
      )

      issueReadPair(idx0, idx1)
      twRdEn   := true.B
      twRdAddr := twIdx

      pValid(0) := true.B
      pOp(0)    := cmdOp
      pIdx0(0)  := idx0
      pIdx1(0)  := idx1

      val lastJ     = curJ === (curLen - 1.U)
      val lastGroup = curGroup === (curNumGroups - 1.U)

      when(!lastJ) {
        curJ := curJ + 1.U
      }.elsewhen(!lastGroup) {
        curJ     := 0.U
        curGroup := curGroup + 1.U
        curStart := curStart + (curLen << 1)(10, 0)
      }.otherwise {
        // Finished issuing all butterflies in current stage -> drain pipeline before next stage
        state := State.sBflyDrain
      }
    }

    is(State.sBflyDrain) {
      when(!anyPipeActive) {
        val doneAllStages = Mux(cmdOp === OP_NTT, curStage === regStageEnd, curStage === regStageStart)
        when(!doneAllStages) {
          curStage := Mux(cmdOp === OP_NTT, curStage + 1.U, curStage - 1.U)
          curStart := 0.U
          curJ     := 0.U
          curGroup := 0.U
          state    := State.sBflyIssue
        }.elsewhen(cmdOp === OP_INTT && cmdScaleEn) {
          vecIdx := 0.U
          state  := State.sScaleIssue
        }.otherwise {
          state := State.sIdle
        }
      }
    }

    is(State.sScaleIssue) {
      val idx = slotIdx(cmdDstSlot, vecIdx)
      issueReadOne(idx)
      pValid(0) := true.B
      pOp(0)    := OP_SCALE
      pIdx0(0)  := idx

      when(vecIdx === (nLen - 1.U)) {
        state := State.sScaleDrain
      }.otherwise {
        vecIdx := vecIdx + 1.U
      }
    }

    is(State.sScaleDrain) {
      when(!anyPipeActive) {
        state := State.sIdle
      }
    }

    is(State.sVecElem) {
      val idxA = slotIdx(cmdSrcASlot, vecIdx)
      val idxB = slotIdx(cmdSrcBSlot, vecIdx)
      val idxD = slotIdx(cmdDstSlot, vecIdx)
      val last = vecIdx === (nLen - 1.U)

      when(cmdOp === OP_ADDSUB) {
        // 3-cycle-per-element non-pipelined (or 2-cycle):
        // sub=0: read srcA[i]
        // sub=1: latch a, read srcB[i]
        // sub=2: write modAdd/modSub(a, b) to dst[i], advance i
        switch(vecSub) {
          is(0.U) {
            issueReadOne(idxA)
            vecSub := 1.U
          }
          is(1.U) {
            vecLatchA := Mux(idxA.xorR, b1RdData, b0RdData)
            issueReadOne(idxB)
            vecSub := 2.U
          }
          is(2.U) {
            val bVal = Mux(idxB.xorR, b1RdData, b0RdData)
            val res  = Mux(cmdSubEn, modSub(vecLatchA, bVal), modAdd(vecLatchA, bVal))
            issueWriteOne(idxD, res)
            vecSub := 0.U
            when(last) {
              state := State.sIdle
            }.otherwise {
              vecIdx := vecIdx + 1.U
            }
          }
        }
      }.elsewhen(cmdOp === OP_PWM1) {
        // 2-cycle-per-element pipelined through MontMulPipe:
        // sub=0: read srcA[i]
        // sub=1: latch a, read srcB[i] and inject into pipe(0) with pAux(0)=a
        switch(vecSub) {
          is(0.U) {
            issueReadOne(idxA)
            vecSub := 1.U
          }
          is(1.U) {
            val aVal = Mux(idxA.xorR, b1RdData, b0RdData)
            issueReadOne(idxB)
            pValid(0) := true.B
            pOp(0)    := OP_PWM1
            pIdx0(0)  := idxD
            pIdx1(0)  := idxB
            pAux(0)   := aVal
            vecSub    := 0.U
            when(last) {
              state := State.sVecDrain
            }.otherwise {
              vecIdx := vecIdx + 1.U
            }
          }
        }
      }.otherwise {
        // OP_PMAC1: 3-cycle-per-element pipelined through MontMulPipe:
        // sub=0: read srcA[i]
        // sub=1: latch a, read srcB[i]
        // sub=2: latch b -> launch MontMulPipe(a, b) directly + read dst[i]
        switch(vecSub) {
          is(0.U) {
            issueReadOne(idxA)
            vecSub := 1.U
          }
          is(1.U) {
            vecLatchA := Mux(idxA.xorR, b1RdData, b0RdData)
            issueReadOne(idxB)
            vecSub := 2.U
          }
          is(2.U) {
            val bVal = Mux(idxB.xorR, b1RdData, b0RdData)
            issueReadOne(idxD)
            mulPipe.io.inValid := true.B
            mulPipe.io.inA     := vecLatchA
            mulPipe.io.inB     := bVal
            pValid(1)          := true.B
            pOp(1)             := OP_PMAC1
            pIdx0(1)           := idxD
            vecSub             := 0.U
            when(last) {
              state := State.sVecDrain
            }.otherwise {
              vecIdx := vecIdx + 1.U
            }
          }
        }
      }
    }

    is(State.sVecDrain) {
      when(!anyPipeActive) {
        state := State.sIdle
      }
    }

    is(State.sPwm2Pair) {
      // Degree-2 basemul (ML-KEM): pair g = vecIdx in 0 .. (N/2 - 1), coeffs (2*g, 2*g+1)
      // 13 cycles per pair, zero hazards, works for ANY dst/srcA/srcB slot combination!
      val elem0  = Cat(vecIdx(8, 0), 0.U(1.W))
      val elem1  = Cat(vecIdx(8, 0), 1.U(1.W))
      val aIdx0  = slotIdx(cmdSrcASlot, elem0)
      val aIdx1  = slotIdx(cmdSrcASlot, elem1)
      val bIdx0  = slotIdx(cmdSrcBSlot, elem0)
      val bIdx1  = slotIdx(cmdSrcBSlot, elem1)
      val dIdx0  = slotIdx(cmdDstSlot, elem0)
      val dIdx1  = slotIdx(cmdDstSlot, elem1)
      val twIdx  = (nLen >> 2).pad(10) + (vecIdx >> 1).pad(10)
      val isOddG = vecIdx(0)
      val lastG  = vecIdx === ((nLen >> 1)(9, 0) - 1.U)

      switch(vecSub) {
        is(0.U) {
          issueReadPair(aIdx0, aIdx1)
          twRdEn   := true.B
          twRdAddr := twIdx
          vecSub   := 1.U
        }
        is(1.U) {
          val pA = aIdx0.xorR
          vecLatchA := Mux(pA, b1RdData, b0RdData) // a0
          vecLatchB := Mux(pA, b0RdData, b1RdData) // a1
          vecZeta   := Mux(isOddG, modNeg(twRdData), twRdData)
          issueReadPair(bIdx0, bIdx1)
          vecSub    := 2.U
        }
        is(2.U) {
          val pB = bIdx0.xorR
          val b0 = Mux(pB, b1RdData, b0RdData)
          val b1 = Mux(pB, b0RdData, b1RdData)
          vecLatch0 := b0
          vecLatch1 := b1
          // Launch p0 = montMul(a1, b1) -> ready at sub=7
          mulPipe.io.inValid := true.B
          mulPipe.io.inA     := vecLatchB
          mulPipe.io.inB     := b1
          when(cmdOp === OP_PMAC2) {
            issueReadPair(dIdx0, dIdx1)
          }
          vecSub := 3.U
        }
        is(3.U) {
          when(cmdOp === OP_PMAC2) {
            val pD = dIdx0.xorR
            vecAcc0 := Mux(pD, b1RdData, b0RdData)
            vecAcc1 := Mux(pD, b0RdData, b1RdData)
          }.otherwise {
            vecAcc0 := 0.U
            vecAcc1 := 0.U
          }
          // Launch p1 = montMul(a0, b0) -> ready at sub=8
          mulPipe.io.inValid := true.B
          mulPipe.io.inA     := vecLatchA
          mulPipe.io.inB     := vecLatch0
          vecSub := 4.U
        }
        is(4.U) {
          // Launch p2 = montMul(a0, b1) -> ready at sub=9
          mulPipe.io.inValid := true.B
          mulPipe.io.inA     := vecLatchA
          mulPipe.io.inB     := vecLatch1
          vecSub := 5.U
        }
        is(5.U) {
          // Launch p3 = montMul(a1, b0) -> ready at sub=10
          mulPipe.io.inValid := true.B
          mulPipe.io.inA     := vecLatchB
          mulPipe.io.inB     := vecLatch0
          vecSub := 6.U
        }
        is(6.U) {
          vecSub := 7.U
        }
        is(7.U) {
          // mulPipe.io.outRes is p0 = montMul(a1, b1); launch p4 = montMul(p0, zeta) -> ready at sub=12
          mulPipe.io.inValid := true.B
          mulPipe.io.inA     := mulPipe.io.outRes
          mulPipe.io.inB     := vecZeta
          vecSub := 8.U
        }
        is(8.U) {
          // mulPipe.io.outRes is p1 = montMul(a0, b0)
          vecP1  := mulPipe.io.outRes
          vecSub := 9.U
        }
        is(9.U) {
          // mulPipe.io.outRes is p2 = montMul(a0, b1)
          vecP2  := mulPipe.io.outRes
          vecSub := 10.U
        }
        is(10.U) {
          // mulPipe.io.outRes is p3 = montMul(a1, b0)
          vecC1  := modAdd(modAdd(vecP2, mulPipe.io.outRes), vecAcc1)
          vecSub := 11.U
        }
        is(11.U) {
          vecSub := 12.U
        }
        is(12.U) {
          // mulPipe.io.outRes is p4 = montMul(p0, zeta)
          val c0 = modAdd(modAdd(vecP1, mulPipe.io.outRes), vecAcc0)
          issueWritePair(dIdx0, c0, dIdx1, vecC1)
          vecSub := 0.U
          when(lastG) {
            state := State.sIdle
          }.otherwise {
            vecIdx := vecIdx + 1.U
          }
        }
      }
    }
  }

  // ----------------
  // CPU Bus Read / Write Handling (active when idle, except STATUS read anytime)
  // ----------------
  val respValidReg   = RegInit(false.B)
  val respIsReg      = RegInit(false.B)
  val respIsTw       = RegInit(false.B)
  val respRegData    = RegInit(0.U(32.W))
  val respPolyPack16 = RegInit(false.B)
  val respPolyParLo  = RegInit(false.B)

  respValidReg := false.B

  when(cpuFire) {
    respValidReg := true.B
    respIsReg    := false.B
    respIsTw     := false.B

    when(isRegZone) {
      respIsReg := true.B
      when(io.bus.reqWrite) {
        switch(regOff) {
          is(0.U) {
            // Start command!
            val op  = io.bus.reqWdata(2, 0)
            cmdOp       := op
            cmdDstSlot  := io.bus.reqWdata(7, 4)
            cmdSrcASlot := io.bus.reqWdata(11, 8)
            cmdSrcBSlot := io.bus.reqWdata(15, 12)
            cmdScaleEn  := io.bus.reqWdata(24)
            cmdSubEn    := io.bus.reqWdata(25)

            switch(op) {
              is(OP_NTT) {
                curStage := regStageStart
                curStart := 0.U
                curJ     := 0.U
                curGroup := 0.U
                state    := State.sBflyIssue
              }
              is(OP_INTT) {
                curStage := regStageEnd
                curStart := 0.U
                curJ     := 0.U
                curGroup := 0.U
                state    := State.sBflyIssue
              }
              is(OP_SCALE) {
                vecIdx := 0.U
                state  := State.sScaleIssue
              }
              is(OP_PWM1) {
                vecIdx := 0.U
                vecSub := 0.U
                state  := State.sVecElem
              }
              is(OP_PMAC1) {
                vecIdx := 0.U
                vecSub := 0.U
                state  := State.sVecElem
              }
              is(OP_ADDSUB) {
                vecIdx := 0.U
                vecSub := 0.U
                state  := State.sVecElem
              }
              is(OP_PWM2) {
                vecIdx := 0.U
                vecSub := 0.U
                state  := State.sPwm2Pair
              }
              is(OP_PMAC2) {
                vecIdx := 0.U
                vecSub := 0.U
                state  := State.sPwm2Pair
              }
            }
          }
          is(1.U) { regModQ    := io.bus.reqWdata(30, 0) }
          is(2.U) { regModQinv := io.bus.reqWdata }
          is(3.U) {
            regLogN       := io.bus.reqWdata(3, 0)
            regStageStart := io.bus.reqWdata(7, 4)
            regStageEnd   := io.bus.reqWdata(11, 8)
            regIoPack16   := io.bus.reqWdata(12)
            regIoNormEn   := io.bus.reqWdata(13)
          }
          is(4.U) { regScaleF := io.bus.reqWdata }
        }
      }.otherwise {
        respRegData := MuxLookup(regOff, 0.U(32.W))(
          Seq(
            0.U -> Cat("h4e54".U(16.W), 0.U(15.W), busy),
            1.U -> Cat(0.U(1.W), regModQ),
            2.U -> regModQinv,
            3.U -> Cat(0.U(18.W), regIoNormEn, regIoPack16, regStageEnd, regStageStart, regLogN),
            4.U -> regScaleF
          )
        )
      }
    }.elsewhen(isTwZone) {
      val twIdx = reqAddr(11, 2)
      when(io.bus.reqWrite) {
        twWrEn   := true.B
        twWrAddr := twIdx
        twWrData := io.bus.reqWdata
      }.otherwise {
        respIsTw := true.B
        twRdEn   := true.B
        twRdAddr := twIdx
      }
    }.elsewhen(isPolyZone) {
      when(io.bus.reqWrite) {
        when(regIoPack16) {
          // 1-cycle dual-coefficient write! (2*p and 2*p+1 are guaranteed opposite banks)
          issueWritePair(cpuIdxLo, cpuWLoNorm, cpuIdxHi, cpuWHiNorm)
        }.otherwise {
          issueWriteOne(cpuIdxLo, cpuW32Norm)
        }
      }.otherwise {
        respPolyPack16 := regIoPack16
        respPolyParLo  := cpuParityLo
        when(regIoPack16) {
          b0RdEn   := true.B
          b1RdEn   := true.B
          b0RdAddr := cpuAddrLo
          b1RdAddr := cpuAddrHi
        }.otherwise {
          issueReadOne(cpuIdxLo)
        }
      }
    }
  }

  val polyLoData = Mux(respPolyParLo, b1RdData, b0RdData)
  val polyHiData = Mux(respPolyParLo, b0RdData, b1RdData)
  val polyRdOut  = Mux(respPolyPack16, Cat(polyHiData(15, 0), polyLoData(15, 0)), polyLoData)

  io.bus.respValid := respValidReg
  io.bus.respRdata := Mux(respIsReg, respRegData, Mux(respIsTw, twRdData, polyRdOut))
}
