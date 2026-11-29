package myrv.core

import chisel3._
import chisel3.util._

/**
  * 32-bit RV32I Arithmetic Logic Unit.
  */
class Alu extends Module {
  val io = IO(new Bundle {
    val op  = Input(AluOp())
    val a   = Input(UInt(32.W))
    val b   = Input(UInt(32.W))
    val out = Output(UInt(32.W))
  })

  val shamt = io.b(4, 0)

  io.out := MuxLookup(io.op, 0.U)(
    Seq(
      AluOp.ADD    -> (io.a + io.b),
      AluOp.SUB    -> (io.a - io.b),
      AluOp.SLL    -> (io.a << shamt)(31, 0),
      AluOp.SLT    -> (io.a.asSInt < io.b.asSInt).asUInt,
      AluOp.SLTU   -> (io.a < io.b).asUInt,
      AluOp.XOR    -> (io.a ^ io.b),
      AluOp.SRL    -> (io.a >> shamt),
      AluOp.SRA    -> (io.a.asSInt >> shamt).asUInt,
      AluOp.OR     -> (io.a | io.b),
      AluOp.AND    -> (io.a & io.b),
      AluOp.COPY_B -> io.b
    )
  )
}
