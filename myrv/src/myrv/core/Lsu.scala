package myrv.core

import chisel3._
import chisel3.util._

/**
  * Combinational Load/Store byte-lane alignment and sign/zero extension unit.
  * Pure logic, shared cleanly between single-cycle and pipelined cores.
  */
class LsuAligner extends Module {
  val io = IO(new Bundle {
    val addrOffset = Input(UInt(2.W))
    val memWidth   = Input(MemWidth())
    val isUnsigned = Input(Bool())

    // Store path
    val storeData  = Input(UInt(32.W))
    val busWdata   = Output(UInt(32.W))
    val busWmask   = Output(UInt(4.W))

    // Load path
    val busRdata   = Input(UInt(32.W))
    val loadData   = Output(UInt(32.W))
  })

  val off = io.addrOffset

  // Store lane shifting & 4-bit byte mask
  val byteMask = (1.U(4.W) << off)(3, 0)
  val halfMask = Mux(off(1), "b1100".U(4.W), "b0011".U(4.W))

  io.busWmask := MuxLookup(io.memWidth, "b1111".U(4.W))(
    Seq(
      MemWidth.BYTE -> byteMask,
      MemWidth.HALF -> halfMask,
      MemWidth.WORD -> "b1111".U(4.W)
    )
  )

  val shiftBits = Cat(off, 0.U(3.W)) // off * 8
  io.busWdata := MuxLookup(io.memWidth, io.storeData)(
    Seq(
      MemWidth.BYTE -> (io.storeData(7, 0) << shiftBits)(31, 0),
      MemWidth.HALF -> Mux(off(1), Cat(io.storeData(15, 0), 0.U(16.W)), io.storeData),
      MemWidth.WORD -> io.storeData
    )
  )

  // Load lane extraction & sign/zero extension
  val shiftedRdata = io.busRdata >> shiftBits
  val loadByte     = shiftedRdata(7, 0)
  val loadHalf     = Mux(off(1), io.busRdata(31, 16), io.busRdata(15, 0))

  val extByte = Mux(io.isUnsigned, Cat(0.U(24.W), loadByte), Cat(Fill(24, loadByte(7)), loadByte))
  val extHalf = Mux(io.isUnsigned, Cat(0.U(16.W), loadHalf), Cat(Fill(16, loadHalf(15)), loadHalf))

  io.loadData := MuxLookup(io.memWidth, io.busRdata)(
    Seq(
      MemWidth.BYTE -> extByte,
      MemWidth.HALF -> extHalf,
      MemWidth.WORD -> io.busRdata
    )
  )
}
