package myrv.core

import chisel3._

/**
  * Pipeline stage register bundles for the 5-stage in-order RV32 core:
  *   IF -> [IfIdReg] -> ID -> [IdExReg] -> EX -> [ExMemReg] -> MEM -> [MemWbReg] -> WB
  */
class IfIdReg extends Bundle {
  val valid = Bool()
  val pc    = UInt(32.W)
  val pc4   = UInt(32.W)
  val inst  = UInt(32.W)
}

class IdExReg extends Bundle {
  val valid   = Bool()
  val pc      = UInt(32.W)
  val pc4     = UInt(32.W)
  val inst    = UInt(32.W)
  val ctrl    = new CtrlSignals
  val rs1Addr = UInt(5.W)
  val rs2Addr = UInt(5.W)
  val rdAddr  = UInt(5.W)
  val rs1Data = UInt(32.W)
  val rs2Data = UInt(32.W)
  val imm     = UInt(32.W)
}

class ExMemReg extends Bundle {
  val valid     = Bool()
  val pc        = UInt(32.W)
  val pc4       = UInt(32.W)
  val inst      = UInt(32.W)
  val ctrl      = new CtrlSignals
  val rdAddr    = UInt(5.W)
  val aluOut    = UInt(32.W)
  val storeData = UInt(32.W)
}

class MemWbReg extends Bundle {
  val valid  = Bool()
  val pc     = UInt(32.W)
  val inst   = UInt(32.W)
  val rdWen  = Bool()
  val rdAddr = UInt(5.W)
  val wbData = UInt(32.W)
}
