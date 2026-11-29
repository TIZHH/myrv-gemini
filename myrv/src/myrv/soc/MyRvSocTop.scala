package myrv.soc

import chisel3._
import myrv.bus.{CommitDebugIO, DMemBus, IMemBus}
import myrv.cache.{DCache, ICache}
import myrv.config.CoreConfig
import myrv.core.MyRvCore

/**
  * Clean SoC top boundary with integrated CLINT timer (0x0200_0000) and
  * optional SyncReadMem I-Cache & Write-Back D-Cache.
  */
class MyRvSocTop(val cfg: CoreConfig) extends Module {
  val io = IO(new Bundle {
    val imem = new IMemBus
    val dmem = new DMemBus
    val dbg  = if (cfg.enableSimDebug) Some(new CommitDebugIO) else None
  })

  val core  = Module(new MyRvCore(cfg))
  val clint = Module(new Clint)
  core.io.timerIrq := clint.io.timerIrq

  // Backing data bus from either DCache or Core directly
  val backDmem = Wire(new DMemBus)

  if (cfg.cache.enabled) {
    val icache = Module(new ICache(cfg.cache))
    val dcache = Module(new DCache(cfg.cache))

    icache.io.cpu           <> core.io.imem
    io.imem                 <> icache.io.mem
    dcache.io.cpu           <> core.io.dmem
    dcache.io.flushReq      := core.io.dcacheFlushReq
    core.io.dcacheFlushDone := dcache.io.flushDone
    backDmem                <> dcache.io.mem

    core.io.icacheMiss := icache.io.missPulse
    core.io.dcacheMiss := dcache.io.missPulse
  } else {
    io.imem                 <> core.io.imem
    backDmem                <> core.io.dmem
    core.io.dcacheFlushDone := true.B
    core.io.icacheMiss      := false.B
    core.io.dcacheMiss      := false.B
  }

  // Decode backing DMem bus: 0x0200_xxxx -> on-chip CLINT; everything else -> external io.dmem
  val isClintAddr = backDmem.reqAddr(31, 16) === "h0200".U
  val clintRespPending = RegInit(false.B)

  clint.io.bus.reqValid := backDmem.reqValid && isClintAddr
  clint.io.bus.reqWrite := backDmem.reqWrite
  clint.io.bus.reqAddr  := backDmem.reqAddr
  clint.io.bus.reqWdata := backDmem.reqWdata
  clint.io.bus.reqWmask := backDmem.reqWmask

  io.dmem.reqValid := backDmem.reqValid && !isClintAddr
  io.dmem.reqWrite := backDmem.reqWrite
  io.dmem.reqAddr  := backDmem.reqAddr
  io.dmem.reqWdata := backDmem.reqWdata
  io.dmem.reqWmask := backDmem.reqWmask

  backDmem.reqReady := Mux(isClintAddr, clint.io.bus.reqReady, io.dmem.reqReady)

  when(clint.io.bus.reqValid && clint.io.bus.reqReady) {
    clintRespPending := true.B
  }.elsewhen(clint.io.bus.respValid) {
    clintRespPending := false.B
  }

  backDmem.respValid := Mux(clintRespPending, clint.io.bus.respValid, io.dmem.respValid)
  backDmem.respRdata := Mux(clintRespPending, clint.io.bus.respRdata, io.dmem.respRdata)

  (io.dbg, core.io.dbg) match {
    case (Some(out), Some(in)) => out <> in
    case _                     =>
  }
}
