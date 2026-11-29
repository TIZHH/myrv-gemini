package myrv.core

import chisel3._

/**
  * 32x32-bit RV32I Register File.
  *   - x0 is hardwired to 0.
  *   - Supports optional write-first (WB -> ID) internal bypass for pipelined cores.
  */
class RegFile(val enableWbBypass: Boolean = false) extends Module {
  val io = IO(new Bundle {
    val rs1Addr = Input(UInt(5.W))
    val rs2Addr = Input(UInt(5.W))
    val rs1Data = Output(UInt(32.W))
    val rs2Data = Output(UInt(32.W))

    val wen    = Input(Bool())
    val rdAddr = Input(UInt(5.W))
    val rdData = Input(UInt(32.W))
  })

  val regs = RegInit(VecInit(Seq.fill(32)(0.U(32.W))))

  when(io.wen && io.rdAddr =/= 0.U) {
    regs(io.rdAddr) := io.rdData
  }

  private def readPort(addr: UInt): UInt = {
    val raw = Mux(addr === 0.U, 0.U, regs(addr))
    if (enableWbBypass) {
      Mux(io.wen && io.rdAddr =/= 0.U && io.rdAddr === addr, io.rdData, raw)
    } else {
      raw
    }
  }

  io.rs1Data := readPort(io.rs1Addr)
  io.rs2Data := readPort(io.rs2Addr)
}
