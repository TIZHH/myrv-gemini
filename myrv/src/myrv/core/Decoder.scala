package myrv.core

import chisel3._
import chisel3.util._

/**
  * Combinational RV32IM + Zicsr instruction decoder using ListLookup.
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
  // 0:valid, 1:aluOp, 2:mduOp, 3:csrOp, 4:csrImm, 5:immType,
  // 6:op1Sel, 7:op2Sel, 8:wbSrc, 9:rdWen, 10:memRd, 11:memWr, 12:memWidth, 13:memUnsig, 14:brType
  val default = List(
    N, AluOp.ADD, MduOp.NONE, CsrOp.NONE, N, ImmType.NONE,
    Op1Sel.RS1, Op2Sel.RS2, WbSrc.ALU, N, N, N, MemWidth.WORD, N, BrType.NONE
  )

  val table = Array(
    // U-type
    LUI    -> List(Y, AluOp.COPY_B, MduOp.NONE,   CsrOp.NONE, N, ImmType.U,    Op1Sel.ZERO, Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    AUIPC  -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.U,    Op1Sel.PC,   Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),

    // Jumps
    JAL    -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.J,    Op1Sel.PC,   Op2Sel.IMM, WbSrc.PC4, Y, N, N, MemWidth.WORD, N, BrType.JAL),
    JALR   -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.I,    Op1Sel.RS1,  Op2Sel.IMM, WbSrc.PC4, Y, N, N, MemWidth.WORD, N, BrType.JALR),

    // Branches
    BEQ    -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.B,    Op1Sel.PC,   Op2Sel.IMM, WbSrc.ALU, N, N, N, MemWidth.WORD, N, BrType.BEQ),
    BNE    -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.B,    Op1Sel.PC,   Op2Sel.IMM, WbSrc.ALU, N, N, N, MemWidth.WORD, N, BrType.BNE),
    BLT    -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.B,    Op1Sel.PC,   Op2Sel.IMM, WbSrc.ALU, N, N, N, MemWidth.WORD, N, BrType.BLT),
    BGE    -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.B,    Op1Sel.PC,   Op2Sel.IMM, WbSrc.ALU, N, N, N, MemWidth.WORD, N, BrType.BGE),
    BLTU   -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.B,    Op1Sel.PC,   Op2Sel.IMM, WbSrc.ALU, N, N, N, MemWidth.WORD, N, BrType.BLTU),
    BGEU   -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.B,    Op1Sel.PC,   Op2Sel.IMM, WbSrc.ALU, N, N, N, MemWidth.WORD, N, BrType.BGEU),

    // Loads
    LB     -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.I,    Op1Sel.RS1,  Op2Sel.IMM, WbSrc.MEM, Y, Y, N, MemWidth.BYTE, N, BrType.NONE),
    LH     -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.I,    Op1Sel.RS1,  Op2Sel.IMM, WbSrc.MEM, Y, Y, N, MemWidth.HALF, N, BrType.NONE),
    LW     -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.I,    Op1Sel.RS1,  Op2Sel.IMM, WbSrc.MEM, Y, Y, N, MemWidth.WORD, N, BrType.NONE),
    LBU    -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.I,    Op1Sel.RS1,  Op2Sel.IMM, WbSrc.MEM, Y, Y, N, MemWidth.BYTE, Y, BrType.NONE),
    LHU    -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.I,    Op1Sel.RS1,  Op2Sel.IMM, WbSrc.MEM, Y, Y, N, MemWidth.HALF, Y, BrType.NONE),

    // Stores
    SB     -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.S,    Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, N, N, Y, MemWidth.BYTE, N, BrType.NONE),
    SH     -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.S,    Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, N, N, Y, MemWidth.HALF, N, BrType.NONE),
    SW     -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.S,    Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, N, N, Y, MemWidth.WORD, N, BrType.NONE),

    // ALU Immediate
    ADDI   -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.I,    Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    SLTI   -> List(Y, AluOp.SLT,    MduOp.NONE,   CsrOp.NONE, N, ImmType.I,    Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    SLTIU  -> List(Y, AluOp.SLTU,   MduOp.NONE,   CsrOp.NONE, N, ImmType.I,    Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    XORI   -> List(Y, AluOp.XOR,    MduOp.NONE,   CsrOp.NONE, N, ImmType.I,    Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    ORI    -> List(Y, AluOp.OR,     MduOp.NONE,   CsrOp.NONE, N, ImmType.I,    Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    ANDI   -> List(Y, AluOp.AND,    MduOp.NONE,   CsrOp.NONE, N, ImmType.I,    Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    SLLI   -> List(Y, AluOp.SLL,    MduOp.NONE,   CsrOp.NONE, N, ImmType.I,    Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    SRLI   -> List(Y, AluOp.SRL,    MduOp.NONE,   CsrOp.NONE, N, ImmType.I,    Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    SRAI   -> List(Y, AluOp.SRA,    MduOp.NONE,   CsrOp.NONE, N, ImmType.I,    Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),

    // ALU Register
    ADD    -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.RS2, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    SUB    -> List(Y, AluOp.SUB,    MduOp.NONE,   CsrOp.NONE, N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.RS2, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    SLL    -> List(Y, AluOp.SLL,    MduOp.NONE,   CsrOp.NONE, N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.RS2, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    SLT    -> List(Y, AluOp.SLT,    MduOp.NONE,   CsrOp.NONE, N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.RS2, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    SLTU   -> List(Y, AluOp.SLTU,   MduOp.NONE,   CsrOp.NONE, N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.RS2, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    XOR    -> List(Y, AluOp.XOR,    MduOp.NONE,   CsrOp.NONE, N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.RS2, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    SRL    -> List(Y, AluOp.SRL,    MduOp.NONE,   CsrOp.NONE, N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.RS2, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    SRA    -> List(Y, AluOp.SRA,    MduOp.NONE,   CsrOp.NONE, N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.RS2, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    OR     -> List(Y, AluOp.OR,     MduOp.NONE,   CsrOp.NONE, N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.RS2, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    AND    -> List(Y, AluOp.AND,    MduOp.NONE,   CsrOp.NONE, N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.RS2, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),

    // RV32M Multiply / Divide
    MUL    -> List(Y, AluOp.ADD,    MduOp.MUL,    CsrOp.NONE, N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.RS2, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    MULH   -> List(Y, AluOp.ADD,    MduOp.MULH,   CsrOp.NONE, N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.RS2, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    MULHSU -> List(Y, AluOp.ADD,    MduOp.MULHSU, CsrOp.NONE, N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.RS2, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    MULHU  -> List(Y, AluOp.ADD,    MduOp.MULHU,  CsrOp.NONE, N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.RS2, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    DIV    -> List(Y, AluOp.ADD,    MduOp.DIV,    CsrOp.NONE, N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.RS2, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    DIVU   -> List(Y, AluOp.ADD,    MduOp.DIVU,   CsrOp.NONE, N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.RS2, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    REM    -> List(Y, AluOp.ADD,    MduOp.REM,    CsrOp.NONE, N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.RS2, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    REMU   -> List(Y, AluOp.ADD,    MduOp.REMU,   CsrOp.NONE, N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.RS2, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),

    // Zicsr
    CSRRW  -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.RW,   N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    CSRRS  -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.RS,   N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    CSRRC  -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.RC,   N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    CSRRWI -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.RW,   Y, ImmType.NONE, Op1Sel.ZERO, Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    CSRRSI -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.RS,   Y, ImmType.NONE, Op1Sel.ZERO, Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    CSRRCI -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.RC,   Y, ImmType.NONE, Op1Sel.ZERO, Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),

    // RV32A Atomics (immType=NONE -> imm=0 -> aluOut = rs1 + 0 = effective address)
    LR_W      -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    SC_W      -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    AMOSWAP_W -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    AMOADD_W  -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    AMOXOR_W  -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    AMOAND_W  -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    AMOOR_W   -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    AMOMIN_W  -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    AMOMAX_W  -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    AMOMINU_W -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),
    AMOMAXU_W -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.NONE, Op1Sel.RS1,  Op2Sel.IMM, WbSrc.ALU, Y, N, N, MemWidth.WORD, N, BrType.NONE),

    // Fence & System
    FENCE      -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.NONE, Op1Sel.ZERO, Op2Sel.IMM, WbSrc.ALU, N, N, N, MemWidth.WORD, N, BrType.NONE),
    SFENCE_VMA -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.NONE, Op1Sel.ZERO, Op2Sel.IMM, WbSrc.ALU, N, N, N, MemWidth.WORD, N, BrType.NONE),
    ECALL      -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.NONE, Op1Sel.ZERO, Op2Sel.IMM, WbSrc.ALU, N, N, N, MemWidth.WORD, N, BrType.NONE),
    EBREAK     -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.NONE, Op1Sel.ZERO, Op2Sel.IMM, WbSrc.ALU, N, N, N, MemWidth.WORD, N, BrType.NONE),
    MRET       -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.NONE, Op1Sel.ZERO, Op2Sel.IMM, WbSrc.ALU, N, N, N, MemWidth.WORD, N, BrType.NONE),
    SRET       -> List(Y, AluOp.ADD,    MduOp.NONE,   CsrOp.NONE, N, ImmType.NONE, Op1Sel.ZERO, Op2Sel.IMM, WbSrc.ALU, N, N, N, MemWidth.WORD, N, BrType.NONE)
  )

  val decoded = ListLookup(io.inst, default, table)

  io.ctrl.valid    := decoded(0).asTypeOf(Bool())
  io.ctrl.aluOp    := AluOp.safe(decoded(1).asUInt)._1
  io.ctrl.mduOp    := MduOp.safe(decoded(2).asUInt)._1
  io.ctrl.csrOp    := CsrOp.safe(decoded(3).asUInt)._1
  io.ctrl.csrImm   := decoded(4).asTypeOf(Bool())
  val isAmoInst    = io.ctrl.valid && (io.inst(6, 0) === "b0101111".U) && (io.inst(14, 12) === "b010".U)
  io.ctrl.amoOp    := Mux(
    isAmoInst,
    MuxLookup(io.inst(31, 27), AmoOp.NONE)(
      Seq(
        "b00010".U -> AmoOp.LR,
        "b00011".U -> AmoOp.SC,
        "b00001".U -> AmoOp.SWAP,
        "b00000".U -> AmoOp.ADD,
        "b00100".U -> AmoOp.XOR,
        "b01100".U -> AmoOp.AND,
        "b01000".U -> AmoOp.OR,
        "b10000".U -> AmoOp.MIN,
        "b10100".U -> AmoOp.MAX,
        "b11000".U -> AmoOp.MINU,
        "b11100".U -> AmoOp.MAXU
      )
    ),
    AmoOp.NONE
  )
  io.ctrl.immType  := ImmType.safe(decoded(5).asUInt)._1
  io.ctrl.op1Sel   := Op1Sel.safe(decoded(6).asUInt)._1
  io.ctrl.op2Sel   := Op2Sel.safe(decoded(7).asUInt)._1
  io.ctrl.wbSrc    := WbSrc.safe(decoded(8).asUInt)._1
  io.ctrl.rdWen    := decoded(9).asTypeOf(Bool())
  io.ctrl.memRead  := decoded(10).asTypeOf(Bool())
  io.ctrl.memWrite := decoded(11).asTypeOf(Bool())
  io.ctrl.memWidth := MemWidth.safe(decoded(12).asUInt)._1
  io.ctrl.memUnsig := decoded(13).asTypeOf(Bool())
  io.ctrl.brType   := BrType.safe(decoded(14).asUInt)._1
  io.ctrl.isFence     := (io.inst(6, 0) === "b0001111".U)
  io.ctrl.isSfenceVma := (io.inst(31, 25) === "b0001001".U) && (io.inst(14, 0) === "b000000001110011".U)
  io.ctrl.isEcall     := (io.inst === "h00000073".U)
  io.ctrl.isEbreak    := (io.inst === "h00100073".U)
  io.ctrl.isMret      := (io.inst === "h30200073".U)
  io.ctrl.isSret      := (io.inst === "h10200073".U)
}
