package myrv.fpga

import chisel3._
import chisel3.util._
import myrv.bus.DMemBus

/**
  * Synthesizable Bidirectional 8N1 Hardware UART + Board Control/Info MMIO.
  *
  * Mapped at 0x1000_0000 .. 0x1000_0017 (NS16550-compatible TX/RX/LSR):
  *   - Write 0x1000_0000 : enqueue byte into TX FIFO (backpressures CPU if full)
  *   - Read  0x1000_0000 : dequeue byte from RX FIFO (returns 0 if empty)
  *   - Read  0x1000_0004 : LSR at byte offset 1 (0x1000_0005):
  *       * bit 0 (0x01)   = RX Data Ready (rxFifo non-empty)
  *       * bits 5-6 (0x60) = TX Ready (txFifo not full)
  *   - R/W   0x1000_0010 : Board LED Status register (1 = PASS, >=2 = FAIL, 0 = CLEAR)
  *   - Read  0x1000_0014 : SoC Hardware Info register (RAM KB, Cache KB, core flags)
  *
  * @param cyclesPerBit  Clock divider = clockHz / baudRate (e.g. 868 for 100 MHz @ 115200 baud)
  * @param txFifoEntries TX FIFO depth (default 16)
  * @param rxFifoEntries RX FIFO depth (default 64)
  * @param socInfoWord   Read-only SoC configuration word exposed at 0x1000_0014
  */
class Uart(
  val cyclesPerBit: Int = 434,
  val txFifoEntries: Int = 16,
  val rxFifoEntries: Int = 64,
  val socInfoWord: BigInt = BigInt(0)
) extends Module {
  require(cyclesPerBit >= 4, "cyclesPerBit must be >= 4 for reliable mid-bit RX sampling")

  val io = IO(new Bundle {
    val bus     = Flipped(new DMemBus)
    val txPin   = Output(Bool())
    val rxPin   = Input(Bool())
    val busy    = Output(Bool())
    val ledPass = Output(Bool())
    val ledFail = Output(Bool())
  })

  val txFifo = Module(new Queue(UInt(8.W), entries = txFifoEntries))
  val rxFifo = Module(new Queue(UInt(8.W), entries = rxFifoEntries))

  // Board LED status registers (MMIO 0x1000_0010)
  val passReg = RegInit(false.B)
  val failReg = RegInit(false.B)
  io.ledPass := passReg
  io.ledFail := failReg

  // ----------------
  // Bus Interface (1-cycle synchronous response)
  // ----------------
  val respValidReg = RegInit(false.B)
  val respDataReg  = RegInit(0.U(32.W))

  val regIdx     = io.bus.reqAddr(4, 2)
  val isTxWrite  = io.bus.reqValid && io.bus.reqWrite && (regIdx === 0.U) && io.bus.reqWmask(0)
  val isRxRead   = io.bus.reqValid && !io.bus.reqWrite && (regIdx === 0.U)
  val isLedWrite = io.bus.reqValid && io.bus.reqWrite && (regIdx === 4.U)

  io.bus.reqReady  := Mux(io.bus.reqWrite && (regIdx === 0.U), txFifo.io.enq.ready, true.B)
  io.bus.respValid := respValidReg
  io.bus.respRdata := respDataReg

  txFifo.io.enq.valid := isTxWrite && io.bus.reqReady
  txFifo.io.enq.bits  := io.bus.reqWdata(7, 0)

  rxFifo.io.deq.ready := isRxRead && io.bus.reqReady

  val lsrByte = Cat(
    0.U(1.W),
    txFifo.io.enq.ready,
    txFifo.io.enq.ready,
    0.U(4.W),
    rxFifo.io.deq.valid
  )

  respValidReg := false.B
  when(io.bus.reqValid && io.bus.reqReady) {
    respValidReg := true.B
    when(!io.bus.reqWrite) {
      respDataReg := MuxLookup(regIdx, 0.U(32.W))(
        Seq(
          0.U -> Mux(rxFifo.io.deq.valid, Cat(0.U(24.W), rxFifo.io.deq.bits), 0.U(32.W)),
          1.U -> Cat(0.U(16.W), lsrByte, 0.U(8.W)),
          4.U -> Cat(0.U(30.W), failReg, passReg),
          5.U -> socInfoWord.U(32.W)
        )
      )
    }.otherwise {
      respDataReg := 0.U
      when(isLedWrite) {
        when(io.bus.reqWdata === 0.U) {
          passReg := false.B
          failReg := false.B
        }.elsewhen(io.bus.reqWdata === 1.U) {
          passReg := true.B
          failReg := false.B
        }.otherwise {
          passReg := false.B
          failReg := true.B
        }
      }
    }
  }

  // ----------------
  // 8N1 Serial Transmitter FSM
  // ----------------
  object TxState extends ChiselEnum {
    val tIdle, tStart, tData, tStop = Value
  }

  val txState    = RegInit(TxState.tIdle)
  val txBaudCnt  = RegInit(0.U(log2Ceil(cyclesPerBit + 1).W))
  val txBitIdx   = RegInit(0.U(3.W))
  val txShiftReg = RegInit(0.U(8.W))
  val txReg      = RegInit(true.B)

  io.txPin := txReg
  io.busy  := (txState =/= TxState.tIdle) || (txFifo.io.count =/= 0.U)

  txFifo.io.deq.ready := (txState === TxState.tIdle)

  switch(txState) {
    is(TxState.tIdle) {
      txReg := true.B
      when(txFifo.io.deq.valid) {
        txShiftReg := txFifo.io.deq.bits
        txBaudCnt  := (cyclesPerBit - 1).U
        txReg      := false.B // Start bit
        txState    := TxState.tStart
      }
    }

    is(TxState.tStart) {
      txReg := false.B
      when(txBaudCnt === 0.U) {
        txBaudCnt := (cyclesPerBit - 1).U
        txBitIdx  := 0.U
        txReg     := txShiftReg(0)
        txState   := TxState.tData
      }.otherwise {
        txBaudCnt := txBaudCnt - 1.U
      }
    }

    is(TxState.tData) {
      txReg := txShiftReg(0)
      when(txBaudCnt === 0.U) {
        txBaudCnt  := (cyclesPerBit - 1).U
        txShiftReg := Cat(0.U(1.W), txShiftReg(7, 1))
        when(txBitIdx === 7.U) {
          txReg   := true.B // Stop bit
          txState := TxState.tStop
        }.otherwise {
          txBitIdx := txBitIdx + 1.U
          txReg    := txShiftReg(1)
        }
      }.otherwise {
        txBaudCnt := txBaudCnt - 1.U
      }
    }

    is(TxState.tStop) {
      txReg := true.B
      when(txBaudCnt === 0.U) {
        txState := TxState.tIdle
      }.otherwise {
        txBaudCnt := txBaudCnt - 1.U
      }
    }
  }

  // ----------------
  // 8N1 Serial Receiver FSM (2-FF async synchronizer + mid-bit sampling)
  // ----------------
  val rxSync1 = RegNext(io.rxPin, true.B)
  val rxSync2 = RegNext(rxSync1, true.B)
  val rxPrev  = RegNext(rxSync2, true.B)

  object RxState extends ChiselEnum {
    val rIdle, rStart, rData, rStop = Value
  }

  val rxState    = RegInit(RxState.rIdle)
  val rxBaudCnt  = RegInit(0.U(log2Ceil(cyclesPerBit + 1).W))
  val rxBitIdx   = RegInit(0.U(3.W))
  val rxShiftReg = RegInit(0.U(8.W))

  rxFifo.io.enq.valid := false.B
  rxFifo.io.enq.bits  := rxShiftReg

  switch(rxState) {
    is(RxState.rIdle) {
      when(rxPrev && !rxSync2) {
        // Falling edge -> wait half a bit period to sample mid-start bit
        rxBaudCnt := ((cyclesPerBit / 2) - 1).U
        rxState   := RxState.rStart
      }
    }

    is(RxState.rStart) {
      when(rxBaudCnt === 0.U) {
        when(!rxSync2) {
          // Valid start bit
          rxBaudCnt := (cyclesPerBit - 1).U
          rxBitIdx  := 0.U
          rxState   := RxState.rData
        }.otherwise {
          // Glitch rejected
          rxState := RxState.rIdle
        }
      }.otherwise {
        rxBaudCnt := rxBaudCnt - 1.U
      }
    }

    is(RxState.rData) {
      when(rxBaudCnt === 0.U) {
        rxShiftReg := Cat(rxSync2, rxShiftReg(7, 1))
        rxBaudCnt  := (cyclesPerBit - 1).U
        when(rxBitIdx === 7.U) {
          rxState := RxState.rStop
        }.otherwise {
          rxBitIdx := rxBitIdx + 1.U
        }
      }.otherwise {
        rxBaudCnt := rxBaudCnt - 1.U
      }
    }

    is(RxState.rStop) {
      when(rxBaudCnt === 0.U) {
        when(rxSync2) {
          // Valid stop bit: push byte into RX FIFO (drop cleanly if full)
          rxFifo.io.enq.valid := true.B
        }
        rxState := RxState.rIdle
      }.otherwise {
        rxBaudCnt := rxBaudCnt - 1.U
      }
    }
  }
}
