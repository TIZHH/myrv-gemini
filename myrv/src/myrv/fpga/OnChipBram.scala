package myrv.fpga

import chisel3._
import chisel3.util._
import chisel3.util.experimental.loadMemoryFromFileInline
import myrv.bus.{DMemBus, IMemBus}

/**
  * FPGA-friendly True Dual-Port On-Chip Block RAM (SyncReadMem).
  *
  * - Uses strictly 1 read port (Port A: IMem) + 1 readWrite port (Port B: DMem)
  *   so Vivado always infers Xilinx True Dual-Port BRAM (RAMB36E2) cleanly.
  * - Optional $readmemh initialization (used for BootROM or standalone firmware).
  * - Supports full 32-bit writes in 1 cycle (normal behind DCache) and sub-word
  *   masked writes via 2-cycle RMW.
  * - Optionally monitors writes to `tohostAddr` to latch PASS / FAIL status LEDs.
  */
class OnChipBram(
  val numWords: Int = 4096, // 16 KB default
  val initHexFile: String = "",
  val tohostAddr: BigInt = BigInt("80001000", 16),
  val enableTohost: Boolean = true
) extends Module {
  require(isPow2(numWords), "numWords must be a power of 2")
  val addrBits = log2Ceil(numWords)

  val io = IO(new Bundle {
    val imem    = Flipped(new IMemBus)
    val dmem    = Flipped(new DMemBus)
    val passLed = Output(Bool())
    val failLed = Output(Bool())
  })

  val mem = SyncReadMem(numWords, UInt(32.W))
  if (initHexFile.nonEmpty) {
    loadMemoryFromFileInline(mem, initHexFile)
  }

  // ----------------
  // Port A: Instruction Read (1-cycle synchronous BRAM, R0)
  // ----------------
  val iAddrWord  = io.imem.reqAddr(addrBits + 1, 2)
  val iRespValid = RegNext(io.imem.reqValid, false.B)
  val iRespData  = mem.read(iAddrWord, io.imem.reqValid)

  io.imem.reqReady       := true.B
  io.imem.respValid      := iRespValid
  io.imem.respData       := iRespData
  io.imem.respData1      := 0.U
  io.imem.respSlot1Valid := false.B

  // ----------------
  // Port B: Data Read/Write (1-cycle full read/write, 2-cycle RMW for sub-word writes, RW0)
  // ----------------
  object DState extends ChiselEnum {
    val sIdle, sRmw = Value
  }

  val dState     = RegInit(DState.sIdle)
  val rmwAddr    = RegInit(0.U(addrBits.W))
  val rmwWdata   = RegInit(0.U(32.W))
  val rmwWmask   = RegInit(0.U(4.W))
  val rmwFullAdr = RegInit(0.U(32.W))

  val dRespValidReg = RegInit(false.B)
  val dReadData     = Wire(UInt(32.W))

  def mergeBytes(oldW: UInt, newW: UInt, mask: UInt): UInt = {
    val bs = (0 until 4).map(b => Mux(mask(b), newW((b + 1) * 8 - 1, b * 8), oldW((b + 1) * 8 - 1, b * 8)))
    Cat(bs.reverse)
  }

  val dWordAddr = io.dmem.reqAddr(addrBits + 1, 2)
  val isFullWr  = io.dmem.reqWrite && (io.dmem.reqWmask === "b1111".U)
  val doingRmw  = dState === DState.sRmw

  // Single physical readWrite port so Vivado infers True Dual-Port BRAM (R0 + RW0)
  val dPortAddr = Mux(doingRmw, rmwAddr, dWordAddr)
  val dPortData = Mux(doingRmw, mergeBytes(dReadData, rmwWdata, rmwWmask), io.dmem.reqWdata)
  dReadData := mem.readWrite(dPortAddr, dPortData, doingRmw || io.dmem.reqValid, doingRmw || isFullWr)

  io.dmem.reqReady  := (dState === DState.sIdle)
  io.dmem.respValid := dRespValidReg
  io.dmem.respRdata := dReadData

  val passReg = RegInit(false.B)
  val failReg = RegInit(false.B)
  io.passLed := passReg
  io.failLed := failReg

  val tohostWord = (tohostAddr & BigInt("FFFFFFFC", 16)).U(32.W)

  dRespValidReg := false.B

  switch(dState) {
    is(DState.sIdle) {
      when(io.dmem.reqValid) {
        when(!io.dmem.reqWrite) {
          dRespValidReg := true.B
        }.elsewhen(isFullWr) {
          dRespValidReg := true.B
          if (enableTohost) {
            when(Cat(io.dmem.reqAddr(31, 2), 0.U(2.W)) === tohostWord && io.dmem.reqWdata =/= 0.U) {
              when(io.dmem.reqWdata === 1.U) { passReg := true.B }.otherwise { failReg := true.B }
            }
          }
        }.otherwise {
          // Sub-word write: read existing word this cycle, merge & write next cycle
          rmwAddr    := dWordAddr
          rmwWdata   := io.dmem.reqWdata
          rmwWmask   := io.dmem.reqWmask
          rmwFullAdr := Cat(io.dmem.reqAddr(31, 2), 0.U(2.W))
          dState     := DState.sRmw
        }
      }
    }

    is(DState.sRmw) {
      dRespValidReg := true.B
      if (enableTohost) {
        when(rmwFullAdr === tohostWord && dPortData =/= 0.U) {
          when(dPortData === 1.U) { passReg := true.B }.otherwise { failReg := true.B }
        }
      }
      dState := DState.sIdle
    }
  }
}
