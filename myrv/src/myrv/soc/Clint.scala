package myrv.soc

import chisel3._
import chisel3.util._
import myrv.bus.DMemBus

/**
  * Standard RISC-V CLINT (Core-Local Interruptor) Hardware Timer.
  *
  * Mapped at 0x0200_0000 .. 0x0200_FFFF (uncached MMIO, bypassed by DCache):
  *   - 0x0200_4000 : mtimecmp[31:0]  (reset = 0xFFFF_FFFF)
  *   - 0x0200_4004 : mtimecmp[63:32] (reset = 0xFFFF_FFFF)
  *   - 0x0200_BFF8 : mtime[31:0]
  *   - 0x0200_BFFC : mtime[63:32]
  *
  * Asserts timerIrq whenever mtime >= mtimecmp.
  */
class Clint extends Module {
  val io = IO(new Bundle {
    val bus      = Flipped(new DMemBus)
    val timerIrq = Output(Bool())
  })

  val mtime    = RegInit(0.U(64.W))
  val mtimecmp = RegInit("hffffffffffffffff".U(64.W))

  mtime       := mtime + 1.U
  io.timerIrq := mtime >= mtimecmp

  val respValidReg = RegInit(false.B)
  val respDataReg  = RegInit(0.U(32.W))

  io.bus.reqReady  := true.B
  io.bus.respValid := respValidReg
  io.bus.respRdata := respDataReg

  val off = io.bus.reqAddr(15, 0)

  respValidReg := false.B
  when(io.bus.reqValid) {
    respValidReg := true.B
    when(io.bus.reqWrite) {
      switch(off) {
        is("h4000".U) { mtimecmp := Cat(mtimecmp(63, 32), io.bus.reqWdata) }
        is("h4004".U) { mtimecmp := Cat(io.bus.reqWdata, mtimecmp(31, 0)) }
        is("hBFF8".U) { mtime    := Cat(mtime(63, 32), io.bus.reqWdata) }
        is("hBFFC".U) { mtime    := Cat(io.bus.reqWdata, mtime(31, 0)) }
      }
      respDataReg := 0.U
    }.otherwise {
      respDataReg := MuxLookup(off, 0.U(32.W))(
        Seq(
          "h4000".U -> mtimecmp(31, 0),
          "h4004".U -> mtimecmp(63, 32),
          "hBFF8".U -> mtime(31, 0),
          "hBFFC".U -> mtime(63, 32)
        )
      )
    }
  }
}
