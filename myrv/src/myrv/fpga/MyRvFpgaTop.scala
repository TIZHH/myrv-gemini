package myrv.fpga

import chisel3._
import chisel3.util._
import myrv.config.CoreConfig
import myrv.soc.MyRvSocTop

/**
  * Synthesizable Standalone FPGA SoC Top Wrapper (Phase 7 + PQC-SoC v2).
  *
  * Supports two memory layouts:
  *   1. Legacy Single-BRAM Mode (bootRomWords == 0):
  *        - Single initialized OnChipBram at 0x8000_0000 (resetPC = 0x8000_0000)
  *        - Bidirectional 8N1 UART + LED/Info MMIO at 0x1000_0000
  *   2. PQC-SoC BootROM + MainRAM Mode (bootRomWords > 0, e.g., 16 KB BootROM + 512 KB MainRAM):
  *        - 0x0000_0000 : Initialized BootROM (16 KB, resetPC = 0x0000_0000) with UART bootloader
  *        - 0x0200_0000 : On-chip CLINT timer (inside MyRvSocTop)
  *        - 0x1000_0000 : Bidirectional 8N1 UART (16B TX / 64B RX FIFO) + LED/Info MMIO
  *        - 0x8000_0000 : Large uninitialized MainRAM (e.g. 512 KB True Dual-Port BRAM)
  *
  * Physical top-level pins:
  *   - clock, reset
  *   - io.uartTx       : 1-bit 8N1 serial TX output
  *   - io.uartRx       : 1-bit 8N1 serial RX input (idle HIGH)
  *   - io.ledHeartbeat : live clock-divided heartbeat LED
  *   - io.ledPass      : latched HIGH on PASS (tohost == 1 or MMIO 0x1000_0010 == 1)
  *   - io.ledFail      : latched HIGH on FAIL (tohost > 1 or MMIO 0x1000_0010 >= 2)
  */
class MyRvFpgaTop(
  val cfg: CoreConfig,
  val bramWords: Int = 4096,
  val bootRomWords: Int = 0,
  val initHexFile: String = "",
  val tohostAddr: BigInt = BigInt("80001000", 16),
  val uartCyclesPerBit: Int = 434
) extends Module {
  val io = IO(new Bundle {
    val uartTx       = Output(Bool())
    val uartRx       = Input(Bool())
    val ledHeartbeat = Output(Bool())
    val ledPass      = Output(Bool())
    val ledFail      = Output(Bool())
  })

  val useBootRom = bootRomWords > 0

  // Force simulation debug ports OFF for pure synthesizable FPGA RTL
  val fpgaCfg = cfg.copy(
    enableSimDebug = false,
    resetPC = if (useBootRom) BigInt("00000000", 16) else cfg.resetPC
  )

  // Pack SoC configuration info into read-only MMIO register 0x1000_0014
  val ramKb    = (bramWords * 4) / 1024
  val cacheKb  = if (cfg.cache.enabled) cfg.cache.totalBytes / 1024 else 0
  val effWidth = if (cfg.enableOoo) 2 else cfg.issueWidth
  val socInfoWord: BigInt =
    BigInt(ramKb & 0xffff) |
      (BigInt(cacheKb & 0xff) << 16) |
      (BigInt(if (cfg.enableOoo) 1 else 0) << 24) |
      (BigInt(effWidth & 0x3) << 25) |
      (BigInt(if (cfg.enableNttAccel) 1 else 0) << 27) |
      (BigInt(if (cfg.enableStoreBuffer) 1 else 0) << 28) |
      (BigInt(if (cfg.cache.enablePrefetch) 1 else 0) << 29) |
      (BigInt(if (useBootRom) 1 else 0) << 30) |
      (BigInt(if (cfg.enableKeccakAccel) 1 else 0) << 31)

  // 2-stage reset synchronizer
  val rstSync1 = RegNext(reset.asBool, true.B)
  val rstSync2 = RegNext(rstSync1, true.B)

  withReset(rstSync2) {
    val soc  = Module(new MyRvSocTop(fpgaCfg))
    val uart = Module(new Uart(cyclesPerBit = uartCyclesPerBit, socInfoWord = socInfoWord))
    uart.io.rxPin := io.uartRx

    val bramPassLed = Wire(Bool())
    val bramFailLed = Wire(Bool())

    if (useBootRom) {
      val bootRom = Module(new OnChipBram(bootRomWords, initHexFile = initHexFile, enableTohost = false))
      val mainRam = Module(new OnChipBram(bramWords, initHexFile = "", tohostAddr = tohostAddr, enableTohost = false))

      // ----------------
      // IMem decode: addr[31] == 1 -> MainRAM (0x8000_0000+); addr[31] == 0 -> BootROM (0x0000_0000+)
      // ----------------
      val isMainRamI  = soc.io.imem.reqAddr(31)
      val iRamPending = RegInit(false.B)

      bootRom.io.imem.reqValid := soc.io.imem.reqValid && !isMainRamI
      bootRom.io.imem.reqAddr  := soc.io.imem.reqAddr
      mainRam.io.imem.reqValid := soc.io.imem.reqValid && isMainRamI
      mainRam.io.imem.reqAddr  := soc.io.imem.reqAddr

      soc.io.imem.reqReady := Mux(isMainRamI, mainRam.io.imem.reqReady, bootRom.io.imem.reqReady)
      when(soc.io.imem.reqValid && soc.io.imem.reqReady) {
        iRamPending := isMainRamI
      }

      soc.io.imem.respValid      := Mux(iRamPending, mainRam.io.imem.respValid, bootRom.io.imem.respValid)
      soc.io.imem.respData       := Mux(iRamPending, mainRam.io.imem.respData, bootRom.io.imem.respData)
      soc.io.imem.respData1      := 0.U
      soc.io.imem.respSlot1Valid := false.B

      // ----------------
      // DMem decode:
      //   0x1000_xxxx -> Bidirectional UART + LED/Info MMIO (src = 2)
      //   0x8000_xxxx -> MainRAM Port B                     (src = 1)
      //   0x0000_xxxx -> BootROM Port B                     (src = 0)
      // ----------------
      val isUartAddr = soc.io.dmem.reqAddr(31, 16) === "h1000".U
      val isMainRamD = soc.io.dmem.reqAddr(31)
      val isBootRomD = !isUartAddr && !isMainRamD
      val dRespSrc   = RegInit(0.U(2.W))

      uart.io.bus.reqValid := soc.io.dmem.reqValid && isUartAddr
      uart.io.bus.reqWrite := soc.io.dmem.reqWrite
      uart.io.bus.reqAddr  := soc.io.dmem.reqAddr
      uart.io.bus.reqWdata := soc.io.dmem.reqWdata
      uart.io.bus.reqWmask := soc.io.dmem.reqWmask

      mainRam.io.dmem.reqValid := soc.io.dmem.reqValid && isMainRamD
      mainRam.io.dmem.reqWrite := soc.io.dmem.reqWrite
      mainRam.io.dmem.reqAddr  := soc.io.dmem.reqAddr
      mainRam.io.dmem.reqWdata := soc.io.dmem.reqWdata
      mainRam.io.dmem.reqWmask := soc.io.dmem.reqWmask

      bootRom.io.dmem.reqValid := soc.io.dmem.reqValid && isBootRomD
      bootRom.io.dmem.reqWrite := soc.io.dmem.reqWrite
      bootRom.io.dmem.reqAddr  := soc.io.dmem.reqAddr
      bootRom.io.dmem.reqWdata := soc.io.dmem.reqWdata
      bootRom.io.dmem.reqWmask := soc.io.dmem.reqWmask

      soc.io.dmem.reqReady := Mux(
        isUartAddr,
        uart.io.bus.reqReady,
        Mux(isMainRamD, mainRam.io.dmem.reqReady, bootRom.io.dmem.reqReady)
      )

      when(soc.io.dmem.reqValid && soc.io.dmem.reqReady) {
        dRespSrc := Mux(isUartAddr, 2.U, Mux(isMainRamD, 1.U, 0.U))
      }

      soc.io.dmem.respValid := MuxLookup(dRespSrc, false.B)(
        Seq(
          0.U -> bootRom.io.dmem.respValid,
          1.U -> mainRam.io.dmem.respValid,
          2.U -> uart.io.bus.respValid
        )
      )
      soc.io.dmem.respRdata := MuxLookup(dRespSrc, 0.U(32.W))(
        Seq(
          0.U -> bootRom.io.dmem.respRdata,
          1.U -> mainRam.io.dmem.respRdata,
          2.U -> uart.io.bus.respRdata
        )
      )

      bramPassLed := mainRam.io.passLed
      bramFailLed := mainRam.io.failLed
    } else {
      // Legacy Single-BRAM Mode (100% backward compatible with Phase 7)
      val bram = Module(new OnChipBram(bramWords, initHexFile, tohostAddr))

      bram.io.imem <> soc.io.imem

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

      bramPassLed := bram.io.passLed
      bramFailLed := bram.io.failLed
    }

    // Heartbeat LED counter
    val hbCnt = RegInit(0.U(24.W))
    hbCnt := hbCnt + 1.U

    io.uartTx       := uart.io.txPin
    io.ledHeartbeat := hbCnt(23)
    io.ledPass      := (bramPassLed || uart.io.ledPass) && !uart.io.busy
    io.ledFail      := bramFailLed || uart.io.ledFail
  }
}
