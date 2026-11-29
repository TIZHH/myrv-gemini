package myrv

import circt.stage.ChiselStage
import myrv.config.{BranchPredictorMode, CacheConfig, CoreConfig}
import myrv.soc.MyRvSocTop

object EmitVerilog extends App {
  var targetDir      = "generated/sim"
  var enableSimDebug = true
  var issueWidth     = 1
  var bpMode: BranchPredictorMode = BranchPredictorMode.Tournament
  var phtEntries     = 512
  var cacheCfg: CacheConfig = CacheConfig(enabled = true, sets = 32, ways = 2, lineBytes = 16)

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
      case "--width" if i + 1 < args.length =>
        issueWidth = args(i + 1).toInt
        i += 2
      case "--bp" if i + 1 < args.length =>
        args(i + 1) match {
          case "none"       => bpMode = BranchPredictorMode.AlwaysNotTaken
          case "bht2"       => bpMode = BranchPredictorMode.Bht2Bit
          case "gshare"     => bpMode = BranchPredictorMode.GShareRas
          case "tournament" => bpMode = BranchPredictorMode.Tournament
          case other =>
            System.err.println(s"Unknown --bp mode: $other (expected none|bht2|gshare|tournament)")
            sys.exit(1)
        }
        i += 2
      case "--pht" if i + 1 < args.length =>
        phtEntries = args(i + 1).toInt
        i += 2
      case "--cache" if i + 1 < args.length =>
        args(i + 1) match {
          case "none" => cacheCfg = CacheConfig(enabled = false)
          case "dm"   => cacheCfg = CacheConfig(enabled = true, sets = 64, ways = 1, lineBytes = 16)
          case "2way" => cacheCfg = CacheConfig(enabled = true, sets = 32, ways = 2, lineBytes = 16)
          case other =>
            System.err.println(s"Unknown --cache mode: $other (expected none|dm|2way)")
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
    issueWidth = issueWidth,
    bpMode = bpMode,
    phtEntries = phtEntries,
    cache = cacheCfg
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
