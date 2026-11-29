package myrv

import circt.stage.ChiselStage
import myrv.config.CoreConfig
import myrv.soc.MyRvSocTop

object EmitVerilog extends App {
  var targetDir      = "generated/sim"
  var enableSimDebug = true

  var i = 0
  while (i < args.length) {
    args(i) match {
      case "--target-dir" if i + 1 < args.length =>
        targetDir = args(i + 1)
        i += 2
      case "--synth" =>
        enableSimDebug = false
        i += 1
      case "--sim" =>
        enableSimDebug = true
        i += 1
      case other =>
        System.err.println(s"Unknown argument: $other")
        sys.exit(1)
    }
  }

  val cfg = CoreConfig(
    enableSimDebug = enableSimDebug
  )

  println(s"[EmitVerilog] targetDir=$targetDir, cfg=$cfg")

  ChiselStage.emitSystemVerilogFile(
    new MyRvSocTop(cfg),
    args = Array("--target-dir", targetDir),
    firtoolOpts = Array(
      "-disable-all-randomization",
      "-strip-debug-info",
      "--lowering-options=disallowLocalVariables,disallowPackedArrays"
    )
  )
}
