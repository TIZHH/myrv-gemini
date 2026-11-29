package myrv.core

import chisel3._
import chisel3.util._

/**
  * RV32I immediate generator: extracts and sign-extends I/S/B/U/J immediates.
  */
class ImmGen extends Module {
  val io = IO(new Bundle {
    val inst    = Input(UInt(32.W))
    val immType = Input(ImmType())
    val imm     = Output(UInt(32.W))
  })

  val i = io.inst
  val immI = Cat(Fill(20, i(31)), i(31, 20))
  val immS = Cat(Fill(20, i(31)), i(31, 25), i(11, 7))
  val immB = Cat(Fill(19, i(31)), i(31), i(7), i(30, 25), i(11, 8), 0.U(1.W))
  val immU = Cat(i(31, 12), 0.U(12.W))
  val immJ = Cat(Fill(11, i(31)), i(31), i(19, 12), i(20), i(30, 21), 0.U(1.W))

  io.imm := MuxLookup(io.immType, 0.U)(
    Seq(
      ImmType.I -> immI,
      ImmType.S -> immS,
      ImmType.B -> immB,
      ImmType.U -> immU,
      ImmType.J -> immJ
    )
  )
}
