package myrv.bus

import chisel3._

/**
  * Simple decoupled read-only instruction bus.
  * Exposes an optional 2nd sequential instruction word (respData1, respSlot1Valid)
  * so 2-wide superscalar fetch works seamlessly with both ICache (128-bit lines)
  * and ideal direct memory.
  */
class IMemBus extends Bundle {
  val reqValid       = Output(Bool())
  val reqReady       = Input(Bool())
  val reqAddr        = Output(UInt(32.W))
  val respValid      = Input(Bool())
  val respData       = Input(UInt(32.W))
  val respData1      = Input(UInt(32.W))
  val respSlot1Valid = Input(Bool())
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
  * Supports up to 2 retired instructions per cycle (slot 0 older, slot 1 younger)
  * for bit-for-bit Spike DiffTest on both scalar and 2-wide superscalar cores.
  */
class CommitDebugIO extends Bundle {
  val valid   = Output(Bool())
  val pc      = Output(UInt(32.W))
  val inst    = Output(UInt(32.W))
  val rdWen   = Output(Bool())
  val rdAddr  = Output(UInt(5.W))
  val rdData  = Output(UInt(32.W))

  val valid1  = Output(Bool())
  val pc1     = Output(UInt(32.W))
  val inst1   = Output(UInt(32.W))
  val rdWen1  = Output(Bool())
  val rdAddr1 = Output(UInt(5.W))
  val rdData1 = Output(UInt(32.W))
}
