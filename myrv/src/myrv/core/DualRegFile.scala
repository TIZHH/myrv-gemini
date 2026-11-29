package myrv.core

import chisel3._

/**
  * 4-Read, 2-Write RV32 Register File for the 2-Wide Superscalar Core.
  *   - x0 hardwired to 0
  *   - Slot 1 write port (younger) takes priority over Slot 0 (older) if rd0 == rd1
  *   - Internal WB -> ID write-first bypass checking Slot 1 before Slot 0
  */
class DualRegFile extends Module {
  val io = IO(new Bundle {
    // Pipe 0 read ports
    val rs1Addr0 = Input(UInt(5.W))
    val rs2Addr0 = Input(UInt(5.W))
    val rs1Data0 = Output(UInt(32.W))
    val rs2Data0 = Output(UInt(32.W))

    // Pipe 1 read ports
    val rs1Addr1 = Input(UInt(5.W))
    val rs2Addr1 = Input(UInt(5.W))
    val rs1Data1 = Output(UInt(32.W))
    val rs2Data1 = Output(UInt(32.W))

    // Dual WB write ports (slot 0 older, slot 1 younger)
    val wen0    = Input(Bool())
    val rdAddr0 = Input(UInt(5.W))
    val rdData0 = Input(UInt(32.W))

    val wen1    = Input(Bool())
    val rdAddr1 = Input(UInt(5.W))
    val rdData1 = Input(UInt(32.W))
  })

  val regs = RegInit(VecInit(Seq.fill(32)(0.U(32.W))))

  when(io.wen0 && io.rdAddr0 =/= 0.U) {
    regs(io.rdAddr0) := io.rdData0
  }
  when(io.wen1 && io.rdAddr1 =/= 0.U) {
    regs(io.rdAddr1) := io.rdData1
  }

  private def readPort(addr: UInt): UInt = {
    val raw = Mux(addr === 0.U, 0.U, regs(addr))
    val hit1 = io.wen1 && (io.rdAddr1 =/= 0.U) && (io.rdAddr1 === addr)
    val hit0 = io.wen0 && (io.rdAddr0 =/= 0.U) && (io.rdAddr0 === addr)
    Mux(hit1, io.rdData1, Mux(hit0, io.rdData0, raw))
  }

  io.rs1Data0 := readPort(io.rs1Addr0)
  io.rs2Data0 := readPort(io.rs2Addr0)
  io.rs1Data1 := readPort(io.rs1Addr1)
  io.rs2Data1 := readPort(io.rs2Addr1)
}
