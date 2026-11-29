package myrv.core

import chisel3._
import myrv.bus.{CommitDebugIO, DMemBus, IMemBus}
import myrv.config.CoreConfig

/**
  * Phase 0 Skeleton Core.
  *
  * Simply increments PC by 4 each cycle and fetches instructions to verify
  * the entire Chisel -> SystemVerilog -> Verilator -> Yosys toolchain end-to-end.
  * Replaced in Phase 1 with a full RV32I single-cycle processor.
  */
class MyRvCore(val cfg: CoreConfig) extends Module {
  val io = IO(new Bundle {
    val imem = new IMemBus
    val dmem = new DMemBus
    val dbg  = if (cfg.enableSimDebug) Some(new CommitDebugIO) else None
  })

  val pc = RegInit(cfg.resetPC.U(32.W))

  // Fetch one word per cycle when memory responds
  io.imem.reqValid := true.B
  io.imem.reqAddr  := pc

  when(io.imem.reqReady && io.imem.respValid) {
    pc := pc + 4.U
  }

  // Idle data bus in Phase 0 skeleton
  io.dmem.reqValid := false.B
  io.dmem.reqWrite := false.B
  io.dmem.reqAddr  := 0.U
  io.dmem.reqWdata := 0.U
  io.dmem.reqWmask := 0.U

  io.dbg.foreach { d =>
    d.valid  := io.imem.reqReady && io.imem.respValid
    d.pc     := pc
    d.inst   := io.imem.respData
    d.rdWen  := false.B
    d.rdAddr := 0.U
    d.rdData := 0.U
  }
}
