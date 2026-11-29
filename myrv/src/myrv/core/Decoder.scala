package myrv.core

import chisel3._
import chisel3.util._

/**
  * Combinational RV32I instruction decoder using ListLookup.
  */
class Decoder extends Module {
  val io = IO(new Bundle {
    val inst = Input(UInt(32.W))
    val ctrl = Output(new CtrlSignals)
  })

  import Rv32iInst._
  val Y = true.B
  val N = false.B

  // Table columns:
  // valid, aluOp, immType, op1Sel, op2Sel, wbSrc, rdWen, memRd, memWr, memWidth, memUnsig, brType
  val default = List(
    N, AluOp.ADD, ImmType.NONE, Op1Sel.RS1, Op2Sel.RS2, WbSrc.ALU, N, N, N, MemWidth.WORD, N, BrType.NONE
  )

  val table = Array(
    // U-type
    LUI   -> List(Y, AluOp.COPY_B, ImmType.U, Op1Sel.ZERO, Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    AUIPC -> List(Y, AluOp.ADD,    ImmType.U, Op1Sel.PC,   Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),

    // Jumps
    JAL   -> List(Y, AluOp.ADD,    ImmType.J, Op1Sel.PC,   Op2Sel.IMM, WbSrc.PC4, Y, N, N, MemWidth.WORD, N, BrType.JAL),
    JALR  -> List(Y, AluOp.ADD,    ImmType.I, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.PC4, Y, N, N, MemWidth.WORD, N, BrType.JALR),

    // Branches (ALU computes branch target PC + immB, BranchUnit compares rs1 vs rs2)
    BEQ   -> List(Y, AluOp.ADD,    ImmType.B, Op1Sel.PC,   Op2Sel.IMM, WbSrc.ALU, N, N, N, MemWidth.WORD, N, BrType.BEQ),
    BNE   -> List(Y, AluOp.ADD,    ImmType.B, Op1Sel.PC,   Op2Sel.IMM, WbSrc.ALU, N, N, N, MemWidth.WORD, N, BrType.BNE),
    BLT   -> List(Y, AluOp.ADD,    ImmType.B, Op1Sel.PC,   Op2Sel.IMM, WbSrc.ALU, N, N, N, MemWidth.WORD, N, BrType.BLT),
    BGE   -> List(Y, AluOp.ADD,    ImmType.B, Op1Sel.PC,   Op2Sel.IMM, WbSrc.ALU, N, N, N, MemWidth.WORD, N, BrType.BGE),
    BLTU  -> List(Y, AluOp.ADD,    ImmType.B, Op1Sel.PC,   Op2Sel.IMM, WbSrc.ALU, N, N, N, MemWidth.WORD, N, BrType.BLTU),
    BGEU  -> List(Y, AluOp.ADD,    ImmType.B, Op1Sel.PC,   Op2Sel.IMM, WbSrc.ALU, N, N, N, MemWidth.WORD, N, BrType.BGEU),

    // Loads
    LB    -> List(Y, AluOp.ADD,    ImmType.I, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.MEM, Y, Y, N, MemWidth.BYTE, N, BrType.NONE),
    LH    -> List(Y, AluOp.ADD,    ImmType.I, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.MEM, Y, Y, N, MemWidth.HALF, N, BrType.NONE),
    LW    -> List(Y, AluOp.ADD,    ImmType.I, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.MEM, Y, Y, N, MemWidth.WORD, N, BrType.NONE),
    LBU   -> List(Y, AluOp.ADD,    ImmType.I, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.MEM, Y, Y, N, MemWidth.BYTE, Y, BrType.NONE),
    LHU   -> List(Y, AluOp.ADD,    ImmType.I, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.MEM, Y, Y, N, MemWidth.HALF, Y, BrType.NONE),

    // Stores
    SB    -> List(Y, AluOp.ADD,    ImmType.S, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, N, N, Y, MemWidth.BYTE, N, BrType.NONE),
    SH    -> List(Y, AluOp.ADD,    ImmType.S, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, N, N, Y, MemWidth.HALF, N, BrType.NONE),
    SW    -> List(Y, AluOp.ADD,    ImmType.S, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, N, N, Y, MemWidth.WORD, N, BrType.NONE),

    // ALU Immediate
    ADDI  -> List(Y, AluOp.ADD,    ImmType.I, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    SLTI  -> List(Y, AluOp.SLT,    ImmType.I, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    SLTIU -> List(Y, AluOp.SLTU,   ImmType.I, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    XORI  -> List(Y, AluOp.XOR,    ImmType.I, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    ORI   -> List(Y, AluOp.OR,     ImmType.I, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    ANDI  -> List(Y, AluOp.AND,    ImmType.I, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    SLLI  -> List(Y, AluOp.SLL,    ImmType.I, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    SRLI  -> List(Y, AluOp.SRL,    ImmType.I, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    SRAI  -> List(Y, AluOp.SRA,    ImmType.I, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),

    // ALU Register
    ADD   -> List(Y, AluOp.ADD,    ImmType.NONE, Op1Sel.RS1, Op2Sel.RS2, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    SUB   -> List(Y, AluOp.SUB,    ImmType.NONE, Op1Sel.RS1, Op2Sel.RS2, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    SLL   -> List(Y, AluOp.SLL,    ImmType.NONE, Op1Sel.RS1, Op2Sel.RS2, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    SLT   -> List(Y, AluOp.SLT,    ImmType.NONE, Op1Sel.RS1, Op2Sel.RS2, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    SLTU  -> List(Y, AluOp.SLTU,   ImmType.NONE, Op1Sel.RS1, Op2Sel.RS2, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    XOR   -> List(Y, AluOp.XOR,    ImmType.NONE, Op1Sel.RS1, Op2Sel.RS2, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    SRL   -> List(Y, AluOp.SRL,    ImmType.NONE, Op1Sel.RS1, Op2Sel.RS2, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    SRA   -> List(Y, AluOp.SRA,    ImmType.NONE, Op1Sel.RS1, Op2Sel.RS2, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    OR    -> List(Y, AluOp.OR,     ImmType.NONE, Op1Sel.RS1, Op2Sel.RS2, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    AND   -> List(Y, AluOp.AND,    ImmType.NONE, Op1Sel.RS1, Op2Sel.RS2, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),

    // Fence (NOP)
    FENCE -> List(Y, AluOp.ADD,    ImmType.NONE, Op1Sel.ZERO, Op2Sel.IMM, WbSrc.ALU, N, N, N, MemWidth.WORD, N, BrType.NONE)
  )

  val decoded = ListLookup(io.inst, default, table)

  io.ctrl.valid    := decoded(0).asTypeOf(Bool())
  io.ctrl.aluOp    := AluOp.safe(decoded(1).asUInt)._1
  io.ctrl.immType  := ImmType.safe(decoded(2).asUInt)._1
  io.ctrl.op1Sel   := Op1Sel.safe(decoded(3).asUInt)._1
  io.ctrl.op2Sel   := Op2Sel.safe(decoded(4).asUInt)._1
  io.ctrl.wbSrc    := WbSrc.safe(decoded(5).asUInt)._1
  io.ctrl.rdWen    := decoded(6).asTypeOf(Bool())
  io.ctrl.memRead  := decoded(7).asTypeOf(Bool())
  io.ctrl.memWrite := decoded(8).asTypeOf(Bool())
  io.ctrl.memWidth := MemWidth.safe(decoded(9).asUInt)._1
  io.ctrl.memUnsig := decoded(10).asTypeOf(Bool())
  io.ctrl.brType   := BrType.safe(decoded(11).asUInt)._1
}
