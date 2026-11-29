package myrv.fpga

import chisel3._
import myrv.config.CoreConfig
import myrv.soc.MyRvSocTop

/**
  * Phase 7: 100% Synthesizable Standalone FPGA SoC Top Wrapper.
  *
  * Connects MyRvSocTop (enableSimDebug = false) to:
  *   - Dual-port SyncReadMem OnChipBram (firmware preloaded via $readmemh)
  *   - Hardware 8N1 UartTx with 16-byte TX FIFO at 0x1000_0000
  *   - 2-stage external reset synchronizer & board status LEDs
  *
  * Physical top-level pins:
  *   - clock, reset
  *   - io.uartTx       : 1-bit 8N1 serial TX output
  *   - io.ledHeartbeat : live clock-divided heartbeat LED
  *   - io.ledPass      : latched HIGH when firmware reports PASS (tohost == 1)
  *   - io.ledFail      : latched HIGH when firmware reports FAIL (tohost > 1)
  */
class MyRvFpgaTop(
  val cfg: CoreConfig,
  val bramWords: Int = 4096,
  val initHexFile: String = "",
  val tohostAddr: BigInt = BigInt("80001000", 16),
  val uartCyclesPerBit: Int = 434
) extends Module {
  val io = IO(new Bundle {
    val uartTx       = Output(Bool())
    val ledHeartbeat = Output(Bool())
    val ledPass      = Output(Bool())
    val ledFail      = Output(Bool())
  })

  // Force simulation debug ports OFF for pure synthesizable FPGA RTL
  val fpgaCfg = cfg.copy(enableSimDebug = false)

  // 2-stage reset synchronizer
  val rstSync1 = RegNext(reset.asBool, true.B)
  val rstSync2 = RegNext(rstSync1, true.B)

  withReset(rstSync2) {
    val soc  = Module(new MyRvSocTop(fpgaCfg))
    val bram = Module(new OnChipBram(bramWords, initHexFile, tohostAddr))
    val uart = Module(new UartTx(uartCyclesPerBit))

    // Instruction port goes directly to BRAM Port A
    bram.io.imem <> soc.io.imem

    // Data port address decode: 0x1000_xxxx -> Hardware UART TX; >= 0x8000_0000 -> BRAM Port B
    val isUartAddr  = soc.io.dmem.reqAddr(31, 16) === "h1000".U
    val uartPending = RegInit(false.B)

    uart.io.bus.reqValid := soc.io.dmem.reqValid && isUartAddr
    uart.io.bus.reqWrite := soc.io.dmem.reqWrite
    uart.io.bus.reqAddr  := soc.io.dmem.reqAddr
    uart.io.bus.reqWdata := soc.io.dmem.reqWdata
    uart.io.bus.reqWmask := soc.io.dmem.reqWmask

    bram.io.dmem.reqValid := soc.io.dmem.reqValid && !isUartAddr
    bram.io.dmem.reqWrite := soc.io.dmem.reqWrite
    bram.io.dmem.reqAddr  := soc.io.dmem.reqAddr
    bram.io.dmem.reqWdata := soc.io.dmem.reqWdata
    bram.io.dmem.reqWmask := soc.io.dmem.reqWmask

    soc.io.dmem.reqReady := Mux(isUartAddr, uart.io.bus.reqReady, bram.io.dmem.reqReady)

    when(uart.io.bus.reqValid && uart.io.bus.reqReady) {
      uartPending := true.B
    }.elsewhen(uart.io.bus.respValid) {
      uartPending := false.B
    }

    soc.io.dmem.respValid := Mux(uartPending, uart.io.bus.respValid, bram.io.dmem.respValid)
    soc.io.dmem.respRdata := Mux(uartPending, uart.io.bus.respRdata, bram.io.dmem.respRdata)

    // Heartbeat LED counter
    val hbCnt = RegInit(0.U(24.W))
    hbCnt := hbCnt + 1.U

    io.uartTx       := uart.io.txPin
    io.ledHeartbeat := hbCnt(23)
    io.ledPass      := bram.io.passLed && !uart.io.busy
    io.ledFail      := bram.io.failLed
  }
}
