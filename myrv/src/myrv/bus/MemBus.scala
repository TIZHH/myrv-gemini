package myrv.bus

import chisel3._

/**
  * Simple decoupled read-only instruction bus.
  * Compatible with:
  *   - 0-cycle combinational memory (Phase 1 single-cycle / ideal pipeline)
  *   - 1-cycle SyncReadMem / FPGA BRAM
  *   - Multi-cycle variable-latency backing memory / Cache refill
  */
class IMemBus extends Bundle {
  val reqValid  = Output(Bool())
  val reqReady  = Input(Bool())
  val reqAddr   = Output(UInt(32.W))
  val respValid = Input(Bool())
  val respData  = Input(UInt(32.W))
}

/**
  * Simple decoupled read/write data bus with 4-bit byte write mask.
  */
class DMemBus extends Bundle {
  val reqValid  = Output(Bool())
  val reqReady  = Input(Bool())
  val reqWrite  = Output(Bool())
  val reqAddr   = Output(UInt(32.W))
  val reqWdata  = Output(UInt(32.W))
  val reqWmask  = Output(UInt(4.W))
  val respValid = Input(Bool())
  val respRdata = Input(UInt(32.W))
}

/**
  * Retire / Commit trace port exposed only when CoreConfig.enableSimDebug = true.
  * Used by Verilator + Spike DiffTest to verify every retired instruction.
  */
class CommitDebugIO extends Bundle {
  val valid  = Output(Bool())
  val pc     = Output(UInt(32.W))
  val inst   = Output(UInt(32.W))
  val rdWen  = Output(Bool())
  val rdAddr = Output(UInt(5.W))
  val rdData = Output(UInt(32.W))
}
