package myrv.core

import chisel3._
import chisel3.util._

/**
  * Phase 10a: 32-bit Atomic Memory Operation (AMO) ALU for RV32A.
  * Computes the new memory word from (oldMemVal, rs2Val).
  */
class AmoAlu extends Module {
  val io = IO(new Bundle {
    val op     = Input(AmoOp())
    val oldVal = Input(UInt(32.W))
    val rs2Val = Input(UInt(32.W))
    val newVal = Output(UInt(32.W))
  })

  val oldS = io.oldVal.asSInt
  val rs2S = io.rs2Val.asSInt

  io.newVal := MuxLookup(io.op, io.rs2Val)(
    Seq(
      AmoOp.SWAP -> io.rs2Val,
      AmoOp.ADD  -> (io.oldVal + io.rs2Val),
      AmoOp.XOR  -> (io.oldVal ^ io.rs2Val),
      AmoOp.AND  -> (io.oldVal & io.rs2Val),
      AmoOp.OR   -> (io.oldVal | io.rs2Val),
      AmoOp.MIN  -> Mux(oldS < rs2S, io.oldVal, io.rs2Val),
      AmoOp.MAX  -> Mux(oldS > rs2S, io.oldVal, io.rs2Val),
      AmoOp.MINU -> Mux(io.oldVal < io.rs2Val, io.oldVal, io.rs2Val),
      AmoOp.MAXU -> Mux(io.oldVal > io.rs2Val, io.oldVal, io.rs2Val)
    )
  )
}
