package myrv.cache

import chisel3._
import chisel3.util._
import myrv.bus.DMemBus

/**
  * Phase 8a: 4-Entry Store Buffer with Byte-Accurate Store-to-Load Forwarding.
  *
  * Sits between the CPU core and DCache:
  *   - Non-blocking Stores : Absorbs cacheable stores (>= 0x8000_0000) in 0 stall cycles
  *                           whenever not full, draining asynchronously into DCache.
  *   - Store-to-Load Fwd   : Scans buffered stores oldest-to-newest on cacheable loads;
  *                           full-word hits forward in 0 stall cycles without touching DCache!
  *   - Load-Bypass-Store   : Non-conflicting loads bypass older buffered stores to DCache.
  *   - Strict Ordering     : Uncached MMIO (< 0x8000_0000) and FENCE drain the buffer
  *                           completely before forwarding to DCache/peripherals.
  */
class StoreBuffer(val entries: Int = 4) extends Module {
  require(isPow2(entries) && entries >= 2, "StoreBuffer entries must be power of 2 >= 2")
  val ptrBits = log2Ceil(entries)

  val io = IO(new Bundle {
    val cpu          = Flipped(new DMemBus)
    val cpuFlushReq  = Input(Bool())
    val cpuFlushDone = Output(Bool())

    val mem          = new DMemBus
    val memFlushReq  = Output(Bool())
    val memFlushDone = Input(Bool())
  })

  val validVec = RegInit(VecInit(Seq.fill(entries)(false.B)))
  val addrVec  = RegInit(VecInit(Seq.fill(entries)(0.U(32.W))))
  val wdataVec = RegInit(VecInit(Seq.fill(entries)(0.U(32.W))))
  val wmaskVec = RegInit(VecInit(Seq.fill(entries)(0.U(4.W))))

  val head  = RegInit(0.U(ptrBits.W))
  val tail  = RegInit(0.U(ptrBits.W))
  val count = RegInit(0.U((ptrBits + 1).W))

  val empty = count === 0.U
  val full  = count === entries.U

  object MemState extends ChiselEnum {
    val mIdle, mDrainStore, mCpuPass, mFlush = Value
  }
  val memState = RegInit(MemState.mIdle)

  // Latched pass-through request (if mem.reqReady was low or waiting for resp)
  val passWriteReg = RegInit(false.B)
  val passAddrReg  = RegInit(0.U(32.W))
  val passWdataReg = RegInit(0.U(32.W))
  val passWmaskReg = RegInit(0.U(4.W))
  val memReqOut    = RegInit(false.B)

  val isCacheable = io.cpu.reqAddr(31) // >= 0x8000_0000
  val reqWordAddr = Cat(io.cpu.reqAddr(31, 2), 0.U(2.W))

  // Age-ordered Store-to-Load Forwarding scan (oldest head -> newest tail-1)
  var fwdMaskAcc: UInt = 0.U(4.W)
  var fwdBytes: Seq[UInt] = Seq.fill(4)(0.U(8.W))

  for (i <- 0 until entries) {
    val idx   = head + i.U(ptrBits.W)
    val hit   = validVec(idx) && (addrVec(idx) === reqWordAddr)
    val mask  = wmaskVec(idx)
    val data  = wdataVec(idx)
    fwdMaskAcc = fwdMaskAcc | Mux(hit, mask, 0.U(4.W))
    fwdBytes = (0 until 4).map { b =>
      Mux(hit && mask(b), data((b + 1) * 8 - 1, b * 8), fwdBytes(b))
    }
  }
  val fwdData      = Cat(fwdBytes.reverse)
  val sbFullHit    = fwdMaskAcc === "b1111".U
  val sbNoOverlap  = fwdMaskAcc === 0.U
  val sbPartialHit = !sbFullHit && !sbNoOverlap

  // Fast 0-stall CPU responses (safe even while a background drain is in progress!)
  val canAbsorbStore = io.cpu.reqValid && io.cpu.reqWrite && isCacheable && !full &&
    !io.cpuFlushReq && (memState =/= MemState.mCpuPass) && (memState =/= MemState.mFlush)

  val canForwardLoad = io.cpu.reqValid && !io.cpu.reqWrite && isCacheable && sbFullHit &&
    !io.cpuFlushReq && (memState =/= MemState.mCpuPass) && (memState =/= MemState.mFlush)

  // Requests that must go to DCache directly (only started from mIdle)
  val wantLoadPass = io.cpu.reqValid && !io.cpu.reqWrite && isCacheable && sbNoOverlap && !io.cpuFlushReq
  val wantMmioPass = io.cpu.reqValid && !isCacheable && empty && !io.cpuFlushReq
  val canStartPass = (memState === MemState.mIdle) && (wantLoadPass || wantMmioPass)

  // Background store drain (when mIdle, buffer non-empty, and no bypassing load taking priority)
  val needDrainForBarrier = (io.cpu.reqValid && (!isCacheable || (!io.cpu.reqWrite && sbPartialHit))) || io.cpuFlushReq
  val canStartDrain       = (memState === MemState.mIdle) && !empty && !canStartPass

  // Defaults
  io.cpu.reqReady  := canAbsorbStore || canForwardLoad || canStartPass
  io.cpu.respValid := canAbsorbStore || canForwardLoad
  io.cpu.respRdata := Mux(canForwardLoad, fwdData, 0.U)
  io.cpuFlushDone  := false.B

  io.mem.reqValid := false.B
  io.mem.reqWrite := false.B
  io.mem.reqAddr  := 0.U
  io.mem.reqWdata := 0.U
  io.mem.reqWmask := 0.U
  io.memFlushReq  := false.B

  val doEnq = canAbsorbStore
  val doDeq = WireDefault(false.B)

  switch(memState) {
    is(MemState.mIdle) {
      when(io.cpuFlushReq && empty) {
        io.memFlushReq := true.B
        when(io.memFlushDone) {
          io.cpuFlushDone := true.B
        }.otherwise {
          memState := MemState.mFlush
        }
      }.elsewhen(canStartPass) {
        io.mem.reqValid := true.B
        io.mem.reqWrite := io.cpu.reqWrite
        io.mem.reqAddr  := reqWordAddr
        io.mem.reqWdata := io.cpu.reqWdata
        io.mem.reqWmask := io.cpu.reqWmask

        when(io.mem.reqReady && io.mem.respValid) {
          // 0-cycle memory completion
          io.cpu.respValid := true.B
          io.cpu.respRdata := io.mem.respRdata
        }.otherwise {
          passWriteReg := io.cpu.reqWrite
          passAddrReg  := reqWordAddr
          passWdataReg := io.cpu.reqWdata
          passWmaskReg := io.cpu.reqWmask
          memReqOut    := io.mem.reqReady
          memState     := MemState.mCpuPass
        }
      }.elsewhen(canStartDrain || (needDrainForBarrier && !empty)) {
        io.mem.reqValid := true.B
        io.mem.reqWrite := true.B
        io.mem.reqAddr  := addrVec(head)
        io.mem.reqWdata := wdataVec(head)
        io.mem.reqWmask := wmaskVec(head)

        when(io.mem.reqReady && io.mem.respValid) {
          doDeq := true.B
        }.otherwise {
          memReqOut := io.mem.reqReady
          memState  := MemState.mDrainStore
        }
      }
    }

    is(MemState.mDrainStore) {
      io.mem.reqValid := !memReqOut
      io.mem.reqWrite := true.B
      io.mem.reqAddr  := addrVec(head)
      io.mem.reqWdata := wdataVec(head)
      io.mem.reqWmask := wmaskVec(head)

      when(!memReqOut && io.mem.reqReady && !io.mem.respValid) {
        memReqOut := true.B
      }
      val done = (!memReqOut && io.mem.reqReady && io.mem.respValid) || (memReqOut && io.mem.respValid)
      when(done) {
        memReqOut := false.B
        doDeq     := true.B
        memState  := MemState.mIdle
      }
    }

    is(MemState.mCpuPass) {
      io.mem.reqValid := !memReqOut
      io.mem.reqWrite := passWriteReg
      io.mem.reqAddr  := passAddrReg
      io.mem.reqWdata := passWdataReg
      io.mem.reqWmask := passWmaskReg

      when(!memReqOut && io.mem.reqReady && !io.mem.respValid) {
        memReqOut := true.B
      }
      val done = (!memReqOut && io.mem.reqReady && io.mem.respValid) || (memReqOut && io.mem.respValid)
      when(done) {
        memReqOut        := false.B
        io.cpu.respValid := true.B
        io.cpu.respRdata := io.mem.respRdata
        memState         := MemState.mIdle
      }
    }

    is(MemState.mFlush) {
      io.memFlushReq := true.B
      when(io.memFlushDone) {
        io.cpuFlushDone := true.B
        memState        := MemState.mIdle
      }
    }
  }

  // FIFO Enqueue / Dequeue pointer updates
  when(doEnq) {
    validVec(tail) := true.B
    addrVec(tail)  := reqWordAddr
    wdataVec(tail) := io.cpu.reqWdata
    wmaskVec(tail) := io.cpu.reqWmask
    tail           := tail + 1.U
  }
  when(doDeq) {
    validVec(head) := false.B
    head           := head + 1.U
  }
  when(doEnq && !doDeq) {
    count := count + 1.U
  }.elsewhen(!doEnq && doDeq) {
    count := count - 1.U
  }
}
