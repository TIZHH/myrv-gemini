package myrv.accel

import chisel3._
import chisel3.util._
import myrv.bus.DMemBus

/**
  * Synthesizable Keccak-f[1600] (FIPS 202 / SHA-3 / SHAKE128 / SHAKE256) MMIO Accelerator.
  *
  * Architecture:
  *   - 1 round/cycle iterative datapath (24 cycles per full Keccak-f[1600] permutation)
  *   - Pure XOR/AND/NOT + zero-cost hardwired bit rotations -> <3 ns critical path (~100+ MHz)
  *   - Zero BRAM, zero DSP48 (~3.5k-5k LUTs + 1,600 FFs on UltraScale)
  *
  * Memory Map (base 0x1001_0000):
  *   - 0x000 .. 0x0C4 : STATE[0..49]     (R/W 50 x 32-bit LE words = 25 x 64-bit lanes)
  *   - 0x0D0          : CTRL / STATUS
  *       * Write bit 0 = 1 : start 24-round Keccak-f[1600] permutation
  *       * Write bit 1 = 1 : clear all 1600 state bits to 0 in 1 cycle
  *       * Read  bit 0     : busy flag (1 = running, 0 = idle/done)
  *   - 0x100 .. 0x1C4 : STATE_XOR[0..49] (Write XORs masked wdata into STATE[i]; Read returns STATE[i])
  *
  * Backpressure convenience:
  *   - Reads to STATUS (0x0D0) are always accepted immediately even while busy.
  *   - Accesses to STATE/STATE_XOR while busy automatically stall reqReady until round 23 completes,
  *     so software drivers can optionally omit explicit status polling!
  */
class KeccakAccel extends Module {
  val io = IO(new Bundle {
    val bus = Flipped(new DMemBus)
  })

  // FIPS 202 round constants (RC[0..23])
  private val rcTable = VecInit(
    Seq(
      "h0000000000000001", "h0000000000008082",
      "h800000000000808a", "h8000000080008000",
      "h000000000000808b", "h0000000080000001",
      "h8000000080008081", "h8000000000008009",
      "h000000000000008a", "h0000000000000088",
      "h0000000080008009", "h000000008000000a",
      "h000000008000808b", "h800000000000008b",
      "h8000000000008089", "h8000000000008003",
      "h8000000000008002", "h8000000000000080",
      "h000000000000800a", "h800000008000000a",
      "h8000000080008081", "h8000000000008080",
      "h0000000080000001", "h8000000080008008"
    ).map(_.U(64.W))
  )

  // FIPS 202 rho rotation offsets indexed by (x + 5*y)
  private val rhoOffsets: Array[Int] = Array(
     0,  1, 62, 28, 27, // y = 0
    36, 44,  6, 55, 20, // y = 1
     3, 10, 43, 25, 39, // y = 2
    41, 45, 15, 21,  8, // y = 3
    18,  2, 61, 56, 14  // y = 4
  )

  private def rol64(v: UInt, shift: Int): UInt = {
    val s = shift & 63
    if (s == 0) v else Cat(v(63 - s, 0), v(63, 64 - s))
  }

  private def mergeBytes(oldW: UInt, newW: UInt, mask: UInt): UInt = {
    val bs = (0 until 4).map(b => Mux(mask(b), newW((b + 1) * 8 - 1, b * 8), oldW((b + 1) * 8 - 1, b * 8)))
    Cat(bs.reverse)
  }

  private def maskBytes(w: UInt, mask: UInt): UInt = {
    val bs = (0 until 4).map(b => Mux(mask(b), w((b + 1) * 8 - 1, b * 8), 0.U(8.W)))
    Cat(bs.reverse)
  }

  // 25 x 64-bit internal Keccak state lanes
  val state = RegInit(VecInit(Seq.fill(25)(0.U(64.W))))
  val busy  = RegInit(false.B)
  val round = RegInit(0.U(5.W))

  // ----------------
  // Combinational 1-Round Keccak-f[1600] Datapath (Theta -> Rho -> Pi -> Chi -> Iota)
  // ----------------
  val c = VecInit((0 until 5).map { x =>
    state(x) ^ state(x + 5) ^ state(x + 10) ^ state(x + 15) ^ state(x + 20)
  })
  val d = VecInit((0 until 5).map { x =>
    c((x + 4) % 5) ^ rol64(c((x + 1) % 5), 1)
  })

  val b = Array.ofDim[UInt](25)
  for (y <- 0 until 5; x <- 0 until 5) {
    val idx   = x + 5 * y
    val t     = state(idx) ^ d(x)
    val rot   = rol64(t, rhoOffsets(idx))
    val newX  = y
    val newY  = (2 * x + 3 * y) % 5
    b(newX + 5 * newY) = rot
  }

  val nextState = Wire(Vec(25, UInt(64.W)))
  for (y <- 0 until 5; x <- 0 until 5) {
    val idx  = x + 5 * y
    val b0   = b(idx)
    val b1   = b(((x + 1) % 5) + 5 * y)
    val b2   = b(((x + 2) % 5) + 5 * y)
    val chi  = b0 ^ ((~b1) & b2)
    nextState(idx) := (if (idx == 0) chi ^ rcTable(round) else chi)
  }

  // ----------------
  // MMIO Bus Interface (1-cycle synchronous response)
  // ----------------
  val isXorWindow = io.bus.reqAddr(8)
  val wordIdx     = io.bus.reqAddr(7, 2) // 0..63
  val isStateIdx  = wordIdx < 50.U
  val isCtrlAddr  = !isXorWindow && (wordIdx === 52.U) // 0x0D0

  val isStatusRead = io.bus.reqValid && !io.bus.reqWrite && isCtrlAddr
  io.bus.reqReady := !busy || isStatusRead

  val respValidReg = RegInit(false.B)
  val respDataReg  = RegInit(0.U(32.W))
  io.bus.respValid := respValidReg
  io.bus.respRdata := respDataReg

  val laneIdx  = wordIdx(5, 1) // 0..24
  val isHiWord = wordIdx(0)
  val curLane  = state(Mux(isStateIdx, laneIdx, 0.U))
  val curWord  = Mux(isHiWord, curLane(63, 32), curLane(31, 0))

  // Update FSM & MMIO writes
  respValidReg := false.B

  when(busy) {
    state := nextState
    when(round === 23.U) {
      busy  := false.B
      round := 0.U
    }.otherwise {
      round := round + 1.U
    }
  }

  when(io.bus.reqValid && io.bus.reqReady) {
    respValidReg := true.B
    when(!io.bus.reqWrite) {
      respDataReg := Mux(isCtrlAddr, Cat(0.U(31.W), busy), Mux(isStateIdx, curWord, 0.U(32.W)))
    }.otherwise {
      respDataReg := 0.U
      when(isCtrlAddr) {
        when(io.bus.reqWdata(1)) {
          for (i <- 0 until 25) {
            state(i) := 0.U
          }
          busy  := false.B
          round := 0.U
        }.elsewhen(io.bus.reqWdata(0)) {
          busy  := true.B
          round := 0.U
        }
      }.elsewhen(isStateIdx && !busy) {
        val updatedWord = Mux(
          isXorWindow,
          curWord ^ maskBytes(io.bus.reqWdata, io.bus.reqWmask),
          mergeBytes(curWord, io.bus.reqWdata, io.bus.reqWmask)
        )
        val updatedLane = Mux(isHiWord, Cat(updatedWord, curLane(31, 0)), Cat(curLane(63, 32), updatedWord))
        state(laneIdx) := updatedLane
      }
    }
  }
}
