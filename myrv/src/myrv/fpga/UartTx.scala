package myrv.fpga

import chisel3._
import chisel3.util._
import myrv.bus.DMemBus

/**
  * Synthesizable 8N1 Hardware UART Transmitter with 16-byte TX FIFO.
  *
  * Mapped at 0x1000_0000 .. 0x1000_0007 (NS16550-compatible TX/LSR):
  *   - Write 0x1000_0000 : enqueue byte into 16-byte TX FIFO (backpressures bus if full)
  *   - Read  0x1000_0004 : LSR at byte offset 1 (0x1000_0005), bit 5/6 = TX ready (0x60)
  *
  * @param cyclesPerBit Clock divider = clockHz / baudRate (e.g. 434 for 50 MHz @ 115200 baud)
  */
class UartTx(val cyclesPerBit: Int = 434) extends Module {
  require(cyclesPerBit >= 2, "cyclesPerBit must be >= 2")

  val io = IO(new Bundle {
    val bus   = Flipped(new DMemBus)
    val txPin = Output(Bool())
    val busy  = Output(Bool())
  })

  val fifo = Module(new Queue(UInt(8.W), entries = 16))

  // Bus interface (1-cycle synchronous response; backpressures CPU writes when TX FIFO full)
  val respValidReg = RegInit(false.B)
  val respDataReg  = RegInit(0.U(32.W))

  val isTxWrite = io.bus.reqValid && io.bus.reqWrite && (io.bus.reqAddr(3, 0) === 0.U) && io.bus.reqWmask(0)
  io.bus.reqReady  := Mux(io.bus.reqWrite && (io.bus.reqAddr(3, 0) === 0.U), fifo.io.enq.ready, true.B)
  io.bus.respValid := respValidReg
  io.bus.respRdata := respDataReg

  fifo.io.enq.valid := isTxWrite && io.bus.reqReady
  fifo.io.enq.bits  := io.bus.reqWdata(7, 0)

  respValidReg := false.B
  when(io.bus.reqValid && io.bus.reqReady) {
    respValidReg := true.B
    when(!io.bus.reqWrite) {
      val lsrByte = Mux(fifo.io.enq.ready, "h60".U(8.W), 0.U(8.W))
      respDataReg := Mux(io.bus.reqAddr(3, 2) === 1.U, Cat(0.U(16.W), lsrByte, 0.U(8.W)), 0.U(32.W))
    }.otherwise {
      respDataReg := 0.U
    }
  }

  // 8N1 Serial Transmitter FSM
  object State extends ChiselEnum {
    val sIdle, sStart, sData, sStop = Value
  }

  val state    = RegInit(State.sIdle)
  val baudCnt  = RegInit(0.U(log2Ceil(cyclesPerBit + 1).W))
  val bitIdx   = RegInit(0.U(3.W))
  val shiftReg = RegInit(0.U(8.W))
  val txReg    = RegInit(true.B)

  io.txPin := txReg
  io.busy  := (state =/= State.sIdle) || (fifo.io.count =/= 0.U)

  fifo.io.deq.ready := (state === State.sIdle)

  switch(state) {
    is(State.sIdle) {
      txReg := true.B
      when(fifo.io.deq.valid) {
        shiftReg := fifo.io.deq.bits
        baudCnt  := (cyclesPerBit - 1).U
        txReg    := false.B // Start bit
        state    := State.sStart
      }
    }

    is(State.sStart) {
      txReg := false.B
      when(baudCnt === 0.U) {
        baudCnt := (cyclesPerBit - 1).U
        bitIdx  := 0.U
        txReg   := shiftReg(0)
        state   := State.sData
      }.otherwise {
        baudCnt := baudCnt - 1.U
      }
    }

    is(State.sData) {
      txReg := shiftReg(0)
      when(baudCnt === 0.U) {
        baudCnt  := (cyclesPerBit - 1).U
        shiftReg := Cat(0.U(1.W), shiftReg(7, 1))
        when(bitIdx === 7.U) {
          txReg := true.B // Stop bit
          state := State.sStop
        }.otherwise {
          bitIdx := bitIdx + 1.U
          txReg  := shiftReg(1)
        }
      }.otherwise {
        baudCnt := baudCnt - 1.U
      }
    }

    is(State.sStop) {
      txReg := true.B
      when(baudCnt === 0.U) {
        state := State.sIdle
      }.otherwise {
        baudCnt := baudCnt - 1.U
      }
    }
  }
}
