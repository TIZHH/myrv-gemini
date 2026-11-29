package myrv.core

import chisel3._
import chisel3.util._

/**
  * FPGA-friendly Multi-Cycle RV32M Multiply / Divide Unit.
  *
  * - Multiply (MUL/MULH/MULHSU/MULHU):
  *     Unified 33x33 signed multiplier registered across 2 cycles so FPGA
  *     synthesis maps cleanly to DSP48 slices without hurting Fmax.
  * - Divide / Remainder (DIV/DIVU/REM/REMU):
  *     32-cycle restoring binary unsigned divider with sign pre/post-fixup
  *     and 1-cycle fast-path for RISC-V corner cases (div-by-0, INT_MIN / -1).
  */
class MulDivUnit extends Module {
  val io = IO(new Bundle {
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
    val sIdle, sMulPipe, sDivRun, sDone = Value
  }

  val state     = RegInit(State.sIdle)
  val opReg     = RegInit(MduOp.NONE)
  val resultReg = RegInit(0.U(32.W))

  // Multiply registers (2-cycle registered 33x33 signed product)
  val mulA    = RegInit(0.S(33.W))
  val mulB    = RegInit(0.S(33.W))
  val mulHigh = RegInit(false.B)

  // Divide registers (32-cycle restoring binary divider)
  val divCnt     = RegInit(0.U(6.W))
  val divRem     = RegInit(0.U(33.W))
  val divQuot    = RegInit(0.U(32.W))
  val divDivisor = RegInit(0.U(32.W))
  val divQuotNeg = RegInit(false.B)
  val divRemNeg  = RegInit(false.B)
  val divIsRem   = RegInit(false.B)

  val isMulOp = (io.op === MduOp.MUL) || (io.op === MduOp.MULH) ||
    (io.op === MduOp.MULHSU) || (io.op === MduOp.MULHU)

  io.respValid := (state === State.sDone)
  io.respData  := resultReg
  io.busy      := (state =/= State.sIdle)

  switch(state) {
    is(State.sIdle) {
      when(io.reqValid) {
        opReg := io.op
        when(isMulOp) {
          val aSigned = (io.op === MduOp.MULH) || (io.op === MduOp.MULHSU)
          val bSigned = (io.op === MduOp.MULH)
          mulA    := Cat(Mux(aSigned, io.a(31), 0.U(1.W)), io.a).asSInt
          mulB    := Cat(Mux(bSigned, io.b(31), 0.U(1.W)), io.b).asSInt
          mulHigh := (io.op =/= MduOp.MUL)
          state   := State.sMulPipe
        }.otherwise {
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
    }

    is(State.sMulPipe) {
      val prod = (mulA * mulB).asUInt
      resultReg := Mux(mulHigh, prod(63, 32), prod(31, 0))
      state     := State.sDone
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
}
