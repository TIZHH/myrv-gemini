package myrv.soc

import chisel3._
import myrv.bus.{CommitDebugIO, DMemBus, IMemBus}
import myrv.config.CoreConfig
import myrv.core.MyRvCore

/**
  * Clean SoC top boundary.
  *
  * Simulation connects IMemBus/DMemBus to Verilator C++ memory + MMIO peripherals.
  * FPGA synthesis disables enableSimDebug and wraps this module with BRAM + UART IP.
  */
class MyRvSocTop(val cfg: CoreConfig) extends Module {
  val io = IO(new Bundle {
    val imem = new IMemBus
    val dmem = new DMemBus
    val dbg  = if (cfg.enableSimDebug) Some(new CommitDebugIO) else None
  })

  val core = Module(new MyRvCore(cfg))
  io.imem <> core.io.imem
  io.dmem <> core.io.dmem
  (io.dbg, core.io.dbg) match {
    case (Some(out), Some(in)) => out <> in
    case _                     =>
  }
}
