package myrv.core

import chisel3._
import chisel3.util._

/**
  * Phase 4: Pipelined 2-Stage Multiplier + Iterative 32-Cycle Divider.
  *
  * Key microarchitecture upgrade over Phase 2b:
  *   - MUL/MULH/MULHSU/MULHU are fully pipelined across EX -> MEM (zero exStall!).
  *     EX registers the extended 33-bit operands (FPGA DSP48-friendly), and MEM
  *     produces the 32-bit result cleanly. Only a back-to-back dependent instruction
  *     incurs a 1-cycle Mul-Use stall (identical to Load-Use).
  *   - DIV/DIVU/REM/REMU remain in the 32-cycle iterative restoring divider with
  *     1-cycle fast-paths for divide-by-0 and INT_MIN / -1.
  */
class MulPipe extends Module {
  val io = IO(new Bundle {
    val stall   = Input(Bool())
    val op      = Input(MduOp())
    val a       = Input(UInt(32.W))
    val b       = Input(UInt(32.W))
    val memOut  = Output(UInt(32.W))
  })

  val aSigned = (io.op === MduOp.MULH) || (io.op === MduOp.MULHSU)
  val bSigned = (io.op === MduOp.MULH)

  val aReg    = RegInit(0.S(33.W))
  val bReg    = RegInit(0.S(33.W))
  val highReg = RegInit(false.B)

  when(!io.stall) {
    aReg    := Cat(Mux(aSigned, io.a(31), 0.U(1.W)), io.a).asSInt
    bReg    := Cat(Mux(bSigned, io.b(31), 0.U(1.W)), io.b).asSInt
    highReg := (io.op =/= MduOp.MUL)
  }

  val prod = (aReg * bReg).asUInt
  io.memOut := Mux(highReg, prod(63, 32), prod(31, 0))
}

class DivUnit extends Module {
  val io = IO(new Bundle {
    val flush     = Input(Bool())
    val reqValid  = Input(Bool())
    val op        = Input(MduOp())
    val a         = Input(UInt(32.W))
    val b         = Input(UInt(32.W))
    val respReady = Input(Bool())
    val respValid = Output(Bool())
    val respData  = Output(UInt(32.W))
    val busy      = Output(Bool())
  })

  object State extends ChiselEnum {
    val sIdle, sDivRun, sDone = Value
  }

  val state      = RegInit(State.sIdle)
  val resultReg  = RegInit(0.U(32.W))
  val divCnt     = RegInit(0.U(6.W))
  val divRem     = RegInit(0.U(33.W))
  val divQuot    = RegInit(0.U(32.W))
  val divDivisor = RegInit(0.U(32.W))
  val divQuotNeg = RegInit(false.B)
  val divRemNeg  = RegInit(false.B)
  val divIsRem   = RegInit(false.B)

  io.respValid := (state === State.sDone)
  io.respData  := resultReg
  io.busy      := (state =/= State.sIdle)

  switch(state) {
    is(State.sIdle) {
      when(io.reqValid) {
        val signedOp = (io.op === MduOp.DIV) || (io.op === MduOp.REM)
        val wantRem  = (io.op === MduOp.REM) || (io.op === MduOp.REMU)
        val divBy0   = (io.b === 0.U)
        val overflow = signedOp && (io.a === "h80000000".U(32.W)) && (io.b === "hffffffff".U(32.W))

        when(divBy0) {
          resultReg := Mux(wantRem, io.a, "hffffffff".U(32.W))
          state     := State.sDone
        }.elsewhen(overflow) {
          resultReg := Mux(wantRem, 0.U(32.W), "h80000000".U(32.W))
          state     := State.sDone
        }.otherwise {
          val aNeg = signedOp && io.a(31)
          val bNeg = signedOp && io.b(31)
          val aAbs = Mux(aNeg, (~io.a) + 1.U, io.a)
          val bAbs = Mux(bNeg, (~io.b) + 1.U, io.b)

          divRem     := 0.U(33.W)
          divQuot    := aAbs
          divDivisor := bAbs
          divQuotNeg := aNeg ^ bNeg
          divRemNeg  := aNeg
          divIsRem   := wantRem
          divCnt     := 32.U
          state      := State.sDivRun
        }
      }
    }

    is(State.sDivRun) {
      val shiftedRem = Cat(divRem(31, 0), divQuot(31))
      val divExt     = Cat(0.U(1.W), divDivisor)
      val subRes     = shiftedRem - divExt
      val ge         = shiftedRem >= divExt

      val nextRem  = Mux(ge, subRes, shiftedRem)
      val nextQuot = Cat(divQuot(30, 0), ge.asUInt)

      divRem  := nextRem
      divQuot := nextQuot
      divCnt  := divCnt - 1.U

      when(divCnt === 1.U) {
        val finalQuot = Mux(divQuotNeg, (~nextQuot) + 1.U, nextQuot)
        val finalRem  = Mux(divRemNeg, (~nextRem(31, 0)) + 1.U, nextRem(31, 0))
        resultReg := Mux(divIsRem, finalRem, finalQuot)
        state     := State.sDone
      }
    }

    is(State.sDone) {
      when(io.respReady) {
        state := State.sIdle
      }
    }
  }

  when(io.flush) {
    state := State.sIdle
  }
}
