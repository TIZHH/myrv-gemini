package myrv

import circt.stage.ChiselStage
import myrv.config.{BranchPredictorMode, CoreConfig}
import myrv.soc.MyRvSocTop

object EmitVerilog extends App {
  var targetDir      = "generated/sim"
  var enableSimDebug = true
  var bpMode: BranchPredictorMode = BranchPredictorMode.GShareRas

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
      case "--bp" if i + 1 < args.length =>
        args(i + 1) match {
          case "none"   => bpMode = BranchPredictorMode.AlwaysNotTaken
          case "bht2"   => bpMode = BranchPredictorMode.Bht2Bit
          case "gshare" => bpMode = BranchPredictorMode.GShareRas
          case other =>
            System.err.println(s"Unknown --bp mode: $other (expected none|bht2|gshare)")
            sys.exit(1)
        }
        i += 2
      case other =>
        System.err.println(s"Unknown argument: $other")
        sys.exit(1)
    }
  }

  val cfg = CoreConfig(
    enableSimDebug = enableSimDebug,
    bpMode = bpMode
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
