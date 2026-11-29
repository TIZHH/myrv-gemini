package myrv.config

sealed trait BranchPredictorMode
object BranchPredictorMode {
  case object AlwaysNotTaken extends BranchPredictorMode
  case object Bht2Bit        extends BranchPredictorMode
  case object GShareRas      extends BranchPredictorMode
}

/**
  * Parameterized Cache configuration (FPGA SyncReadMem / BRAM-friendly).
  *   - Direct-Mapped 1 KB : CacheConfig(enabled = true, sets = 64, ways = 1, lineBytes = 16)
  *   - 2-Way LRU 1 KB     : CacheConfig(enabled = true, sets = 32, ways = 2, lineBytes = 16)
  */
case class CacheConfig(
  enabled: Boolean = true,
  sets: Int = 32,
  ways: Int = 2,
  lineBytes: Int = 16
) {
  def totalBytes: Int = sets * ways * lineBytes
}

/**
  * Top-level configuration for the MyRV RV32IM processor.
  */
case class CoreConfig(
  resetPC: BigInt = BigInt("80000000", 16),
  enableSimDebug: Boolean = true,
  bpMode: BranchPredictorMode = BranchPredictorMode.GShareRas,
  btbEntries: Int = 64,
  phtEntries: Int = 128,
  rasEntries: Int = 8,
  cache: CacheConfig = CacheConfig(enabled = true, sets = 32, ways = 2, lineBytes = 16)
)
