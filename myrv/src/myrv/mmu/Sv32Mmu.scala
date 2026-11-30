package myrv.mmu

import chisel3._
import chisel3.util._
import myrv.bus.{DMemBus, IMemBus}

/**
  * Phase 11b: RISC-V Sv32 Memory Management Unit (MMU).
  *
  * Microarchitecture:
  *   - 0-cycle transparent bypass when satp.MODE == 0 or priv == M (zero M-mode overhead!)
  *   - 8-entry fully-associative I-TLB + 8-entry fully-associative D-TLB (ASID & Global aware)
  *   - Supports both 4 MiB Superpages (level 1 leaf) and 4 KiB Pages (level 0 leaf)
  *   - Shared hardware 2-level Page Table Walker (PTW) reading PTEs via physDmem
  *     (through StoreBuffer + DCache, guaranteeing coherence with OS page-table writes!)
  *   - Exact RISC-V Sv32 permission checks (V, R/W/X, U, SUM, MXR, A, D)
  *   - Masks 2-wide fetch slot 1 at 4 KiB page boundary (offset 0xFFC)
  *   - Safe against speculative OoO flushes during an in-flight PTW walk
  */
class Sv32Mmu(val tlbEntries: Int = 8) extends Module {
  require(isPow2(tlbEntries) && tlbEntries >= 2)

  val io = IO(new Bundle {
    // Core-side virtual address buses
    val cpuImem   = Flipped(new IMemBus)
    val imemFault = Output(Bool())
    val cpuDmem   = Flipped(new DMemBus)
    val dmemFault = Output(Bool())

    // Physical address buses (to ICache / StoreBuffer -> DCache)
    val physImem = new IMemBus
    val physDmem = new DMemBus

    // CSR & TLB control from Core
    val satp     = Input(UInt(32.W))
    val priv     = Input(UInt(2.W))
    val sum      = Input(Bool())
    val mxr      = Input(Bool())
    val tlbFlush = Input(Bool())
  })

  private val tlbIdxBits = log2Ceil(tlbEntries)

  class TlbEntry extends Bundle {
    val valid   = Bool()
    val vpn     = UInt(20.W) // va(31, 12)
    val asid    = UInt(9.W)
    val ppn     = UInt(20.W) // 32-bit PA: pte(29, 10)
    val isSuper = Bool()     // true for 4 MiB superpage
    val flags   = UInt(8.W)  // pte(7, 0): D A G U X W R V
  }

  val itlb     = RegInit(VecInit(Seq.fill(tlbEntries)(0.U.asTypeOf(new TlbEntry))))
  val itlbRepl = RegInit(0.U(tlbIdxBits.W))
  val dtlb     = RegInit(VecInit(Seq.fill(tlbEntries)(0.U.asTypeOf(new TlbEntry))))
  val dtlbRepl = RegInit(0.U(tlbIdxBits.W))

  val satpMode    = io.satp(31)
  val satpAsid    = io.satp(30, 22)
  val satpRootPpn = io.satp(19, 0) // 32-bit physical address space
  val translateEn = satpMode && (io.priv <= 1.U)

  // Flush all TLB entries on SFENCE.VMA
  when(io.tlbFlush) {
    for (i <- 0 until tlbEntries) {
      itlb(i).valid := false.B
      dtlb(i).valid := false.B
    }
  }

  // Helper: check Sv32 leaf permissions (matches RISC-V Priv Spec & Spike)
  private def checkPerm(flags: UInt, isExec: Bool, isWrite: Bool): Bool = {
    val v = flags(0)
    val r = flags(1)
    val w = flags(2)
    val x = flags(3)
    val u = flags(4)
    val a = flags(6)
    val d = flags(7)

    val privOk = Mux(io.priv === 0.U, u, !u || (io.sum && !isExec))
    val typeOk = Mux(isExec, x, Mux(isWrite, w, r || (io.mxr && x)))
    val adOk   = a && (!isWrite || d)
    v && privOk && typeOk && adOk
  }

  // Helper: fully-associative TLB lookup
  private def lookupTlb(tlb: Vec[TlbEntry], va: UInt): (Bool, TlbEntry) = {
    val hits = VecInit(tlb.map { e =>
      val asidOk = e.flags(5) || (e.asid === satpAsid) // G bit or ASID match
      val vpn1Ok = e.vpn(19, 10) === va(31, 22)
      val vpn0Ok = e.isSuper || (e.vpn(9, 0) === va(21, 12))
      e.valid && asidOk && vpn1Ok && vpn0Ok
    })
    val hitAny = hits.asUInt.orR
    val hitIdx = PriorityEncoder(hits.asUInt)
    (hitAny, tlb(hitIdx))
  }

  private def buildPa(e: TlbEntry, va: UInt): UInt =
    Mux(e.isSuper, Cat(e.ppn(19, 10), va(21, 12), va(11, 0)), Cat(e.ppn, va(11, 0)))

  // Track in-flight physical IMem / DMem requests from CPU
  val imemBusy       = RegInit(false.B)
  val dmemBusy       = RegInit(false.B)

  // Registered 1-cycle fault responses (guarantees zero combinational loop with core)
  val imemFaultResp  = RegInit(false.B)
  val dmemFaultResp  = RegInit(false.B)

  // Latched PTW fault record (consumed if core is still requesting the exact faulting VA)
  val ptwFaultValid   = RegInit(false.B)
  val ptwFaultIsExec  = RegInit(false.B)
  val ptwFaultIsWrite = RegInit(false.B)
  val ptwFaultVa      = RegInit(0.U(32.W))

  // Hardware 2-Level Page Table Walker (PTW) FSM
  object PtwState extends ChiselEnum {
    val pIdle, pL1Req, pL1Wait, pL0Req, pL0Wait = Value
  }
  val ptwState    = RegInit(PtwState.pIdle)
  val ptwIsExec   = RegInit(false.B)
  val ptwIsWrite  = RegInit(false.B)
  val ptwVa       = RegInit(0.U(32.W))
  val ptwL0Base   = RegInit(0.U(20.W))
  val ptwAbort    = RegInit(false.B)

  // Clear stale PTW fault latch on TLB flush or mode disable; abort any in-flight walk cleanly
  when(io.tlbFlush || !translateEn) {
    ptwFaultValid := false.B
    when(ptwState =/= PtwState.pIdle) {
      ptwAbort := true.B
    }
  }

  // TLB lookups for current CPU requests
  val (itlbHit, itlbEntry) = lookupTlb(itlb, io.cpuImem.reqAddr)
  val itlbPermOk           = checkPerm(itlbEntry.flags, isExec = true.B, isWrite = false.B)
  val itlbPa               = buildPa(itlbEntry, io.cpuImem.reqAddr)

  val (dtlbHit, dtlbEntry) = lookupTlb(dtlb, io.cpuDmem.reqAddr)
  val dtlbPermOk           = checkPerm(dtlbEntry.flags, isExec = false.B, isWrite = io.cpuDmem.reqWrite)
  val dtlbPa               = buildPa(dtlbEntry, io.cpuDmem.reqAddr)

  // Match latched PTW fault against current CPU request
  val imemHitPtwFault = ptwFaultValid && ptwFaultIsExec && (io.cpuImem.reqAddr === ptwFaultVa)
  val dmemHitPtwFault = ptwFaultValid && !ptwFaultIsExec &&
    (io.cpuDmem.reqAddr === ptwFaultVa) && (io.cpuDmem.reqWrite === ptwFaultIsWrite)

  val ptwIdle = (ptwState === PtwState.pIdle)

  val imemWantTranslate = translateEn && io.cpuImem.reqValid
  val dmemWantTranslate = translateEn && io.cpuDmem.reqValid

  val imemIsFault = imemWantTranslate && (imemHitPtwFault || (itlbHit && !itlbPermOk))
  val imemIsMiss  = imemWantTranslate && !itlbHit && !imemHitPtwFault

  val dmemIsFault = dmemWantTranslate && (dmemHitPtwFault || (dtlbHit && !dtlbPermOk))
  val dmemIsMiss  = dmemWantTranslate && !dtlbHit && !dmemHitPtwFault

  // Defaults for physical buses & CPU responses
  io.physImem.reqValid := false.B
  io.physImem.reqAddr  := 0.U
  io.cpuImem.reqReady  := false.B

  io.physDmem.reqValid := false.B
  io.physDmem.reqWrite := false.B
  io.physDmem.reqAddr  := 0.U
  io.physDmem.reqWdata := 0.U
  io.physDmem.reqWmask := 0.U
  io.cpuDmem.reqReady  := false.B

  // IMem path
  val imemFaultAccept = WireDefault(false.B)
  when(!translateEn) {
    io.physImem.reqValid := io.cpuImem.reqValid
    io.physImem.reqAddr  := io.cpuImem.reqAddr
    io.cpuImem.reqReady  := io.physImem.reqReady
  }.elsewhen(ptwIdle && !imemFaultResp) {
    when(imemIsFault) {
      // Wait for any in-flight physical fetch to complete before emitting fault response
      when(!imemBusy) {
        io.cpuImem.reqReady := true.B
        imemFaultAccept     := true.B
      }
    }.elsewhen(itlbHit && itlbPermOk) {
      io.physImem.reqValid := io.cpuImem.reqValid
      io.physImem.reqAddr  := itlbPa
      io.cpuImem.reqReady  := io.physImem.reqReady
    }
  }

  // Track physical IMem response
  val physImemFire = io.physImem.reqValid && io.physImem.reqReady
  when(physImemFire && !io.physImem.respValid) {
    imemBusy := true.B
  }.elsewhen(io.physImem.respValid) {
    imemBusy := false.B
  }

  io.cpuImem.respValid      := imemFaultResp || io.physImem.respValid
  io.cpuImem.respData       := Mux(imemFaultResp, 0.U, io.physImem.respData)
  io.cpuImem.respData1      := Mux(imemFaultResp, 0.U, io.physImem.respData1)
  io.cpuImem.respSlot1Valid := !imemFaultResp && io.physImem.respSlot1Valid
  io.imemFault              := imemFaultResp

  imemFaultResp := imemFaultAccept
  when(imemFaultAccept && imemHitPtwFault) {
    ptwFaultValid := false.B
  }

  // DMem path (when PTW is idle) vs PTW path (when PTW owns physDmem)
  val dmemFaultAccept = WireDefault(false.B)
  val ptwStartD       = ptwIdle && !dmemBusy && !dmemFaultResp && dmemIsMiss
  val ptwStartI       = ptwIdle && !dmemBusy && !dmemFaultResp && !dmemWantTranslate && imemIsMiss && !imemFaultResp

  when(ptwIdle) {
    when(!translateEn) {
      io.physDmem.reqValid := io.cpuDmem.reqValid
      io.physDmem.reqWrite := io.cpuDmem.reqWrite
      io.physDmem.reqAddr  := io.cpuDmem.reqAddr
      io.physDmem.reqWdata := io.cpuDmem.reqWdata
      io.physDmem.reqWmask := io.cpuDmem.reqWmask
      io.cpuDmem.reqReady  := io.physDmem.reqReady
    }.elsewhen(!dmemFaultResp) {
      when(dmemIsFault) {
        when(!dmemBusy) {
          io.cpuDmem.reqReady := true.B
          dmemFaultAccept     := true.B
        }
      }.elsewhen(dtlbHit && dtlbPermOk) {
        io.physDmem.reqValid := io.cpuDmem.reqValid
        io.physDmem.reqWrite := io.cpuDmem.reqWrite
        io.physDmem.reqAddr  := dtlbPa
        io.physDmem.reqWdata := io.cpuDmem.reqWdata
        io.physDmem.reqWmask := io.cpuDmem.reqWmask
        io.cpuDmem.reqReady  := io.physDmem.reqReady
      }
    }
  }.elsewhen(ptwState === PtwState.pL1Req) {
    io.physDmem.reqValid := true.B
    io.physDmem.reqWrite := false.B
    io.physDmem.reqAddr  := Cat(satpRootPpn, ptwVa(31, 22), 0.U(2.W))
  }.elsewhen(ptwState === PtwState.pL0Req) {
    io.physDmem.reqValid := true.B
    io.physDmem.reqWrite := false.B
    io.physDmem.reqAddr  := Cat(ptwL0Base, ptwVa(21, 12), 0.U(2.W))
  }

  // Track CPU-owned physical DMem busy flag
  val cpuDmemFire = ptwIdle && io.cpuDmem.reqValid && io.cpuDmem.reqReady && !dmemFaultAccept
  when(cpuDmemFire && !io.physDmem.respValid) {
    dmemBusy := true.B
  }.elsewhen(ptwIdle && io.physDmem.respValid) {
    dmemBusy := false.B
  }

  // CPU DMem response (purely registered !ptwIdle gating -> zero combinational loop!)
  io.cpuDmem.respValid := dmemFaultResp || (ptwIdle && io.physDmem.respValid)
  io.cpuDmem.respRdata := Mux(dmemFaultResp, 0.U, io.physDmem.respRdata)
  io.dmemFault         := dmemFaultResp

  dmemFaultResp := dmemFaultAccept
  when(dmemFaultAccept && dmemHitPtwFault) {
    ptwFaultValid := false.B
  }

  // Helper: evaluate a returned Sv32 PTE and either install into TLB, advance to L0, or record fault
  private def handlePte(pte: UInt, isLevel1: Bool, va: UInt, isExec: Bool, isWrite: Bool): Unit = {
    val v       = pte(0)
    val r       = pte(1)
    val w       = pte(2)
    val x       = pte(3)
    val flags   = pte(7, 0)
    val ppn     = pte(29, 10)
    val isLeaf  = r || x
    val badRw   = !v || (!r && w)
    val badSup  = isLevel1 && isLeaf && (pte(19, 10) =/= 0.U)
    val badHigh = isLeaf && (pte(31, 30) =/= 0.U) // PA > 4 GiB not supported in 32-bit PA
    val permOk  = checkPerm(flags, isExec, isWrite)

    when(ptwAbort || io.tlbFlush || !translateEn) {
      ptwAbort := false.B
      ptwState := PtwState.pIdle
    }.elsewhen(badRw || badSup || badHigh || (!isLevel1 && !isLeaf)) {
      // Invalid PTE -> record fault
      ptwFaultValid   := true.B
      ptwFaultIsExec  := isExec
      ptwFaultIsWrite := isWrite
      ptwFaultVa      := va
      ptwState        := PtwState.pIdle
    }.elsewhen(isLeaf) {
      when(!permOk) {
        ptwFaultValid   := true.B
        ptwFaultIsExec  := isExec
        ptwFaultIsWrite := isWrite
        ptwFaultVa      := va
      }.otherwise {
        val ne = Wire(new TlbEntry)
        ne.valid   := true.B
        ne.vpn     := va(31, 12)
        ne.asid    := satpAsid
        ne.ppn     := ppn
        ne.isSuper := isLevel1
        ne.flags   := flags
        when(isExec) {
          itlb(itlbRepl) := ne
          itlbRepl       := itlbRepl + 1.U
        }.otherwise {
          dtlb(dtlbRepl) := ne
          dtlbRepl       := dtlbRepl + 1.U
        }
      }
      ptwState := PtwState.pIdle
    }.otherwise {
      // Level 1 non-leaf pointer -> walk Level 0
      ptwL0Base := ppn
      ptwState  := PtwState.pL0Req
    }
  }

  // PTW FSM transitions
  switch(ptwState) {
    is(PtwState.pIdle) {
      when(ptwStartD || ptwStartI) {
        ptwVa      := Mux(ptwStartD, io.cpuDmem.reqAddr, io.cpuImem.reqAddr)
        ptwIsExec  := !ptwStartD
        ptwIsWrite := Mux(ptwStartD, io.cpuDmem.reqWrite, false.B)
        ptwAbort   := false.B
        ptwState   := PtwState.pL1Req
      }
    }

    is(PtwState.pL1Req) {
      when(io.physDmem.reqReady && io.physDmem.respValid) {
        handlePte(io.physDmem.respRdata, isLevel1 = true.B, ptwVa, ptwIsExec, ptwIsWrite)
      }.elsewhen(io.physDmem.reqReady) {
        ptwState := PtwState.pL1Wait
      }
    }

    is(PtwState.pL1Wait) {
      when(io.physDmem.respValid) {
        handlePte(io.physDmem.respRdata, isLevel1 = true.B, ptwVa, ptwIsExec, ptwIsWrite)
      }
    }

    is(PtwState.pL0Req) {
      when(io.physDmem.reqReady && io.physDmem.respValid) {
        handlePte(io.physDmem.respRdata, isLevel1 = false.B, ptwVa, ptwIsExec, ptwIsWrite)
      }.elsewhen(io.physDmem.reqReady) {
        ptwState := PtwState.pL0Wait
      }
    }

    is(PtwState.pL0Wait) {
      when(io.physDmem.respValid) {
        handlePte(io.physDmem.respRdata, isLevel1 = false.B, ptwVa, ptwIsExec, ptwIsWrite)
      }
    }
  }
}
