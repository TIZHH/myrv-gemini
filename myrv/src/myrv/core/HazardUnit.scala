package myrv.core

import chisel3._

object FwdSel extends ChiselEnum {
  val NONE, FROM_MEM, FROM_WB = Value
}

/**
  * Data Forwarding & Load-Use Hazard Detection Unit.
  *
  * Forwarding priority (newest producer wins):
  *   1. EX/MEM stage (ALU result or PC+4 from JAL/JALR)
  *   2. MEM/WB stage (ALU, Load, or PC+4 result)
  *   3. Register File (already has WB -> ID internal write-first bypass)
  */
class HazardUnit extends Module {
  val io = IO(new Bundle {
    // ID stage consumer (for load-use stall check)
    val idValid   = Input(Bool())
    val idUsesRs1 = Input(Bool())
    val idUsesRs2 = Input(Bool())
    val idRs1Addr = Input(UInt(5.W))
    val idRs2Addr = Input(UInt(5.W))

    // EX stage consumer & potential load producer
    val exValid   = Input(Bool())
    val exMemRead = Input(Bool())
    val exRs1Addr = Input(UInt(5.W))
    val exRs2Addr = Input(UInt(5.W))
    val exRdAddr  = Input(UInt(5.W))

    // MEM stage producer
    val memValid   = Input(Bool())
    val memRdWen   = Input(Bool())
    val memMemRead = Input(Bool())
    val memRdAddr  = Input(UInt(5.W))

    // WB stage producer
    val wbValid  = Input(Bool())
    val wbRdWen  = Input(Bool())
    val wbRdAddr = Input(UInt(5.W))

    // Outputs
    val fwdA          = Output(FwdSel())
    val fwdB          = Output(FwdSel())
    val loadUseHazard = Output(Bool())
  })

  private def computeFwd(rsAddr: UInt): FwdSel.Type = {
    val memMatch = io.memValid && io.memRdWen && !io.memMemRead &&
      (io.memRdAddr =/= 0.U) && (io.memRdAddr === rsAddr)
    val wbMatch = io.wbValid && io.wbRdWen &&
      (io.wbRdAddr =/= 0.U) && (io.wbRdAddr === rsAddr)

    Mux(memMatch, FwdSel.FROM_MEM, Mux(wbMatch, FwdSel.FROM_WB, FwdSel.NONE))
  }

  io.fwdA := computeFwd(io.exRs1Addr)
  io.fwdB := computeFwd(io.exRs2Addr)

  val rs1LoadDep = io.idUsesRs1 && (io.idRs1Addr === io.exRdAddr)
  val rs2LoadDep = io.idUsesRs2 && (io.idRs2Addr === io.exRdAddr)
  io.loadUseHazard := io.idValid && io.exValid && io.exMemRead &&
    (io.exRdAddr =/= 0.U) && (rs1LoadDep || rs2LoadDep)
}
