package myrv.soc

import chisel3._
import chisel3.util._
import myrv.accel.{KeccakAccel, NttAccel}
import myrv.bus.{CommitDebugIO, DMemBus, IMemBus}
import myrv.cache.{DCache, ICache, StoreBuffer}
import myrv.config.CoreConfig
import myrv.core.{DualIssueCore, MyRvCore, OooCore}
import myrv.mmu.Sv32Mmu

/**
  * Clean SoC top boundary with integrated CLINT timer (0x0200_0000),
  * selectable 1-wide scalar (MyRvCore) or 2-wide superscalar (DualIssueCore),
  * and optional SyncReadMem I-Cache & Write-Back D-Cache.
  */
class MyRvSocTop(val cfg: CoreConfig) extends Module {
  val io = IO(new Bundle {
    val imem = new IMemBus
    val dmem = new DMemBus
    val dbg  = if (cfg.enableSimDebug) Some(new CommitDebugIO) else None
  })

  val clint = Module(new Clint)

  // Core bus wires unified across 1-wide and 2-wide core implementations
  val coreImem            = Wire(new IMemBus)
  val coreDmem            = Wire(new DMemBus)
  val coreDcacheFlushReq  = Wire(Bool())
  val coreDcacheFlushDone = Wire(Bool())
  val coreIcacheMiss      = Wire(Bool())
  val coreDcacheMiss      = Wire(Bool())

  if (cfg.enableOoo) {
    val core = Module(new OooCore(cfg))
    val mmu  = Module(new Sv32Mmu(tlbEntries = 8))

    mmu.io.cpuImem   <> core.io.imem
    core.io.imemFault := mmu.io.imemFault
    mmu.io.cpuDmem   <> core.io.dmem
    core.io.dmemFault := mmu.io.dmemFault
    mmu.io.satp      := core.io.satp
    mmu.io.priv      := core.io.privMode
    mmu.io.sum       := core.io.statusSum
    mmu.io.mxr       := core.io.statusMxr
    mmu.io.tlbFlush  := core.io.tlbFlush

    coreImem <> mmu.io.physImem
    coreDmem <> mmu.io.physDmem
    coreDcacheFlushReq      := core.io.dcacheFlushReq
    core.io.dcacheFlushDone := coreDcacheFlushDone
    core.io.icacheMiss      := coreIcacheMiss
    core.io.dcacheMiss      := coreDcacheMiss
    core.io.timerIrq        := clint.io.timerIrq
    (io.dbg, core.io.dbg) match {
      case (Some(out), Some(in)) => out <> in
      case _                     =>
    }
  } else if (cfg.issueWidth == 2) {
    val core = Module(new DualIssueCore(cfg))
    coreImem <> core.io.imem
    coreDmem <> core.io.dmem
    coreDcacheFlushReq       := core.io.dcacheFlushReq
    core.io.dcacheFlushDone  := coreDcacheFlushDone
    core.io.icacheMiss       := coreIcacheMiss
    core.io.dcacheMiss       := coreDcacheMiss
    core.io.timerIrq         := clint.io.timerIrq
    (io.dbg, core.io.dbg) match {
      case (Some(out), Some(in)) => out <> in
      case _                     =>
    }
  } else {
    val core = Module(new MyRvCore(cfg))
    coreImem <> core.io.imem
    coreDmem <> core.io.dmem
    coreDcacheFlushReq       := core.io.dcacheFlushReq
    core.io.dcacheFlushDone  := coreDcacheFlushDone
    core.io.icacheMiss       := coreIcacheMiss
    core.io.dcacheMiss       := coreDcacheMiss
    core.io.timerIrq         := clint.io.timerIrq
    (io.dbg, core.io.dbg) match {
      case (Some(out), Some(in)) => out <> in
      case _                     =>
    }
  }

  val backDmem = Wire(new DMemBus)

  // Optional 4-entry Store Buffer between Core and DCache/backing memory
  val postSbDmem      = Wire(new DMemBus)
  val postSbFlushReq  = Wire(Bool())
  val postSbFlushDone = Wire(Bool())

  if (cfg.enableStoreBuffer) {
    val sb = Module(new StoreBuffer(entries = 4))
    sb.io.cpu           <> coreDmem
    sb.io.cpuFlushReq   := coreDcacheFlushReq
    coreDcacheFlushDone := sb.io.cpuFlushDone
    postSbDmem          <> sb.io.mem
    postSbFlushReq      := sb.io.memFlushReq
    sb.io.memFlushDone  := postSbFlushDone
  } else {
    postSbDmem          <> coreDmem
    postSbFlushReq      := coreDcacheFlushReq
    coreDcacheFlushDone := postSbFlushDone
  }

  if (cfg.cache.enabled) {
    val icache = Module(new ICache(cfg.cache))
    val dcache = Module(new DCache(cfg.cache))

    icache.io.cpu        <> coreImem
    icache.io.invalidate := coreDcacheFlushDone
    io.imem              <> icache.io.mem
    dcache.io.cpu   <> postSbDmem
    dcache.io.flushReq := postSbFlushReq
    postSbFlushDone := dcache.io.flushDone
    backDmem        <> dcache.io.mem

    coreIcacheMiss := icache.io.missPulse
    coreDcacheMiss := dcache.io.missPulse
  } else {
    io.imem         <> coreImem
    backDmem        <> postSbDmem
    postSbFlushDone := true.B
    coreIcacheMiss  := false.B
    coreDcacheMiss  := false.B
  }

  // Decode backing DMem bus:
  //   0x0200_xxxx -> on-chip CLINT timer                (src = 1)
  //   0x1001_xxxx -> on-chip Keccak-f[1600] accelerator (src = 2, when enabled)
  //   0x1002_xxxx -> on-chip Universal NTT accelerator  (src = 3, when enabled)
  //   everything else -> external io.dmem               (src = 0)
  val isClintAddr  = backDmem.reqAddr(31, 16) === "h0200".U
  val isKeccakAddr = if (cfg.enableKeccakAccel) (backDmem.reqAddr(31, 16) === "h1001".U) else false.B
  val isNttAddr    = if (cfg.enableNttAccel) (backDmem.reqAddr(31, 16) === "h1002".U) else false.B

  val respSrc = RegInit(0.U(2.W))

  clint.io.bus.reqValid := backDmem.reqValid && isClintAddr
  clint.io.bus.reqWrite := backDmem.reqWrite
  clint.io.bus.reqAddr  := backDmem.reqAddr
  clint.io.bus.reqWdata := backDmem.reqWdata
  clint.io.bus.reqWmask := backDmem.reqWmask

  val keccakReqReady  = WireDefault(true.B)
  val keccakRespValid = WireDefault(false.B)
  val keccakRespRdata = WireDefault(0.U(32.W))

  if (cfg.enableKeccakAccel) {
    val keccak = Module(new KeccakAccel)
    keccak.io.bus.reqValid := backDmem.reqValid && isKeccakAddr
    keccak.io.bus.reqWrite := backDmem.reqWrite
    keccak.io.bus.reqAddr  := backDmem.reqAddr
    keccak.io.bus.reqWdata := backDmem.reqWdata
    keccak.io.bus.reqWmask := backDmem.reqWmask
    keccakReqReady         := keccak.io.bus.reqReady
    keccakRespValid        := keccak.io.bus.respValid
    keccakRespRdata        := keccak.io.bus.respRdata
  }

  val nttReqReady  = WireDefault(true.B)
  val nttRespValid = WireDefault(false.B)
  val nttRespRdata = WireDefault(0.U(32.W))

  if (cfg.enableNttAccel) {
    val ntt = Module(new NttAccel)
    ntt.io.bus.reqValid := backDmem.reqValid && isNttAddr
    ntt.io.bus.reqWrite := backDmem.reqWrite
    ntt.io.bus.reqAddr  := backDmem.reqAddr
    ntt.io.bus.reqWdata := backDmem.reqWdata
    ntt.io.bus.reqWmask := backDmem.reqWmask
    nttReqReady         := ntt.io.bus.reqReady
    nttRespValid        := ntt.io.bus.respValid
    nttRespRdata        := ntt.io.bus.respRdata
  }

  val isExtAddr = !isClintAddr && !isKeccakAddr && !isNttAddr
  io.dmem.reqValid := backDmem.reqValid && isExtAddr
  io.dmem.reqWrite := backDmem.reqWrite
  io.dmem.reqAddr  := backDmem.reqAddr
  io.dmem.reqWdata := backDmem.reqWdata
  io.dmem.reqWmask := backDmem.reqWmask

  backDmem.reqReady := Mux(
    isClintAddr,
    clint.io.bus.reqReady,
    Mux(isKeccakAddr, keccakReqReady, Mux(isNttAddr, nttReqReady, io.dmem.reqReady))
  )

  when(backDmem.reqValid && backDmem.reqReady) {
    respSrc := Mux(isClintAddr, 1.U, Mux(isKeccakAddr, 2.U, Mux(isNttAddr, 3.U, 0.U)))
  }

  backDmem.respValid := MuxLookup(respSrc, io.dmem.respValid)(
    Seq(
      0.U -> io.dmem.respValid,
      1.U -> clint.io.bus.respValid,
      2.U -> keccakRespValid,
      3.U -> nttRespValid
    )
  )
  backDmem.respRdata := MuxLookup(respSrc, io.dmem.respRdata)(
    Seq(
      0.U -> io.dmem.respRdata,
      1.U -> clint.io.bus.respRdata,
      2.U -> keccakRespRdata,
      3.U -> nttRespRdata
    )
  )
}
