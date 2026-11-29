package myrv.soc

import chisel3._
import myrv.bus.{CommitDebugIO, DMemBus, IMemBus}
import myrv.cache.{DCache, ICache}
import myrv.config.CoreConfig
import myrv.core.MyRvCore

/**
  * Clean SoC top boundary.
  *
  * Optionally wraps MyRvCore with SyncReadMem I-Cache and Write-Back D-Cache
  * (controlled via CoreConfig.cache.enabled), while keeping external IMemBus /
  * DMemBus identical for Verilator simulation and FPGA SoC integration.
  */
class MyRvSocTop(val cfg: CoreConfig) extends Module {
  val io = IO(new Bundle {
    val imem = new IMemBus
    val dmem = new DMemBus
    val dbg  = if (cfg.enableSimDebug) Some(new CommitDebugIO) else None
  })

  val core = Module(new MyRvCore(cfg))

  if (cfg.cache.enabled) {
    val icache = Module(new ICache(cfg.cache))
    val dcache = Module(new DCache(cfg.cache))

    icache.io.cpu <> core.io.imem
    io.imem       <> icache.io.mem

    dcache.io.cpu      <> core.io.dmem
    dcache.io.flushReq := core.io.dcacheFlushReq
    core.io.dcacheFlushDone := dcache.io.flushDone
    io.dmem            <> dcache.io.mem

    core.io.icacheMiss := icache.io.missPulse
    core.io.dcacheMiss := dcache.io.missPulse
  } else {
    io.imem <> core.io.imem
    io.dmem <> core.io.dmem
    core.io.dcacheFlushDone := true.B
    core.io.icacheMiss      := false.B
    core.io.dcacheMiss      := false.B
  }

  (io.dbg, core.io.dbg) match {
    case (Some(out), Some(in)) => out <> in
    case _                     =>
  }
}
