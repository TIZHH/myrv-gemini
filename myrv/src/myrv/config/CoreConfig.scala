package myrv.config

/**
  * Top-level configuration for the MyRV RV32IM processor.
  *
  * Keeping architecture parameters in a single case class allows generating:
  *   - Simulation builds (enableSimDebug = true, commit trace enabled for Spike DiffTest)
  *   - Synthesizable / FPGA builds (enableSimDebug = false, zero simulation-only overhead)
  */
case class CoreConfig(
  resetPC: BigInt = BigInt("80000000", 16),
  enableSimDebug: Boolean = true
)
