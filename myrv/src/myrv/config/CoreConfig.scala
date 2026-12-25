package myrv.config

sealed trait BranchPredictorMode
object BranchPredictorMode {
  case object AlwaysNotTaken extends BranchPredictorMode
  case object Bht2Bit        extends BranchPredictorMode
  case object GShareRas      extends BranchPredictorMode
  case object Tournament     extends BranchPredictorMode
}

/**
  * Parameterized Cache configuration (FPGA SyncReadMem / BRAM-friendly).
  */
case class CacheConfig(
  enabled: Boolean = true,
  sets: Int = 32,
  ways: Int = 2,
  lineBytes: Int = 16,
  enablePrefetch: Boolean = false
) {
  def totalBytes: Int = sets * ways * lineBytes
}

/**
  * Top-level configuration for the MyRV RV32IM processor.
  *   - issueWidth = 1 : 5-stage scalar in-order pipeline (MyRvCore)
  *   - issueWidth = 2 : 5-stage 2-wide asymmetric superscalar pipeline (DualIssueCore)
  */
case class CoreConfig(
  resetPC: BigInt = BigInt("80000000", 16),
  enableSimDebug: Boolean = true,
  issueWidth: Int = 1,
  enableOoo: Boolean = false,
  bpMode: BranchPredictorMode = BranchPredictorMode.Tournament,
  btbEntries: Int = 64,
  phtEntries: Int = 512,
  rasEntries: Int = 8,
  cache: CacheConfig = CacheConfig(enabled = true, sets = 32, ways = 2, lineBytes = 16),
  enableStoreBuffer: Boolean = true,
  enableKeccakAccel: Boolean = true,
  enableNttAccel: Boolean = true
) {
  require(issueWidth == 1 || issueWidth == 2, "issueWidth must be 1 or 2")
}
