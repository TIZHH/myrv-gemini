package myrv.config

sealed trait BranchPredictorMode
object BranchPredictorMode {
  case object AlwaysNotTaken extends BranchPredictorMode
  case object Bht2Bit        extends BranchPredictorMode
  case object GShareRas      extends BranchPredictorMode
}

/**
  * Top-level configuration for the MyRV RV32IM processor.
  *
  * Keeping architecture parameters in a single case class allows generating:
  *   - Simulation builds (enableSimDebug = true, commit trace enabled for Spike DiffTest)
  *   - Synthesizable / FPGA builds (enableSimDebug = false, zero simulation-only overhead)
  *   - Microarchitecture sweeps (branch predictor mode, table sizes, etc.)
  */
case class CoreConfig(
  resetPC: BigInt = BigInt("80000000", 16),
  enableSimDebug: Boolean = true,
  bpMode: BranchPredictorMode = BranchPredictorMode.GShareRas,
  btbEntries: Int = 64,
  phtEntries: Int = 128,
  rasEntries: Int = 8
)
