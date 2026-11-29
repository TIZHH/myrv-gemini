package myrv.core

import chisel3._
import chisel3.util._

/**
  * Evaluates conditional branch and unconditional jump decisions.
  */
class BranchUnit extends Module {
  val io = IO(new Bundle {
    val brType = Input(BrType())
    val rs1    = Input(UInt(32.W))
    val rs2    = Input(UInt(32.W))
    val taken  = Output(Bool())
  })

  io.taken := MuxLookup(io.brType, false.B)(
    Seq(
      BrType.BEQ  -> (io.rs1 === io.rs2),
      BrType.BNE  -> (io.rs1 =/= io.rs2),
      BrType.BLT  -> (io.rs1.asSInt < io.rs2.asSInt),
      BrType.BGE  -> (io.rs1.asSInt >= io.rs2.asSInt),
      BrType.BLTU -> (io.rs1 < io.rs2),
      BrType.BGEU -> (io.rs1 >= io.rs2),
      BrType.JAL  -> true.B,
      BrType.JALR -> true.B
    )
  )
}
