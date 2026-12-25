package myrv

import circt.stage.ChiselStage
import myrv.config.{BranchPredictorMode, CacheConfig, CoreConfig}
import myrv.fpga.MyRvFpgaTop
import myrv.soc.MyRvSocTop

object EmitVerilog extends App {
  var targetDir      = "generated/sim"
  var enableSimDebug = true
  var emitFpga       = false
  var issueWidth     = 1
  var enableOoo      = false
  var bpMode: BranchPredictorMode = BranchPredictorMode.Tournament
  var phtEntries     = 512
  var cacheCfg: CacheConfig = CacheConfig(enabled = true, sets = 32, ways = 2, lineBytes = 16)
  var enablePrefetch    = false
  var enableStoreBuffer = true
  var enableKeccakAccel = true
  var enableNttAccel    = true
  var initHexFile    = ""
  var tohostAddr     = BigInt("80001000", 16)
  var uartDiv        = 434 // 50 MHz / 115200 baud
  var ramKb          = 16  // MainRAM size in KB (power of 2)
  var bootRomKb      = 0   // 0 = legacy single-BRAM; >0 = BootROM @ 0x0000_0000 + MainRAM @ 0x8000_0000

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
      case "--fpga" =>
        emitFpga = true
        enableSimDebug = false
        i += 1
      case "--init-hex" if i + 1 < args.length =>
        initHexFile = args(i + 1)
        i += 2
      case "--tohost" if i + 1 < args.length =>
        val raw = args(i + 1).stripPrefix("0x").stripPrefix("0X")
        tohostAddr = BigInt(raw, 16)
        i += 2
      case "--uart-div" if i + 1 < args.length =>
        uartDiv = args(i + 1).toInt
        i += 2
      case "--ram-kb" if i + 1 < args.length =>
        ramKb = args(i + 1).toInt
        i += 2
      case "--bootrom-kb" if i + 1 < args.length =>
        bootRomKb = args(i + 1).toInt
        i += 2
      case "--width" if i + 1 < args.length =>
        issueWidth = args(i + 1).toInt
        i += 2
      case "--ooo" =>
        enableOoo = true
        i += 1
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
          case "4k"   => cacheCfg = CacheConfig(enabled = true, sets = 128, ways = 2, lineBytes = 16)
          case "8k"   => cacheCfg = CacheConfig(enabled = true, sets = 256, ways = 2, lineBytes = 16)
          case "16k"  => cacheCfg = CacheConfig(enabled = true, sets = 512, ways = 2, lineBytes = 16)
          case "32k"  => cacheCfg = CacheConfig(enabled = true, sets = 1024, ways = 2, lineBytes = 16)
          case "64k"  => cacheCfg = CacheConfig(enabled = true, sets = 2048, ways = 2, lineBytes = 16)
          case other =>
            System.err.println(s"Unknown --cache mode: $other (expected none|dm|2way|4k|8k|16k|32k)")
            sys.exit(1)
        }
        i += 2
      case "--prefetch" if i + 1 < args.length =>
        args(i + 1) match {
          case "on"  => enablePrefetch = true
          case "off" => enablePrefetch = false
          case other =>
            System.err.println(s"Unknown --prefetch mode: $other (expected on|off)")
            sys.exit(1)
        }
        i += 2
      case "--sb" if i + 1 < args.length =>
        args(i + 1) match {
          case "on"  => enableStoreBuffer = true
          case "off" => enableStoreBuffer = false
          case other =>
            System.err.println(s"Unknown --sb mode: $other (expected on|off)")
            sys.exit(1)
        }
        i += 2
      case "--keccak" if i + 1 < args.length =>
        args(i + 1) match {
          case "on"  => enableKeccakAccel = true
          case "off" => enableKeccakAccel = false
          case other =>
            System.err.println(s"Unknown --keccak mode: $other (expected on|off)")
            sys.exit(1)
        }
        i += 2
      case "--ntt" if i + 1 < args.length =>
        args(i + 1) match {
          case "on"  => enableNttAccel = true
          case "off" => enableNttAccel = false
          case other =>
            System.err.println(s"Unknown --ntt mode: $other (expected on|off)")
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
    enableOoo = enableOoo,
    bpMode = bpMode,
    phtEntries = phtEntries,
    cache = cacheCfg.copy(enablePrefetch = enablePrefetch),
    enableStoreBuffer = enableStoreBuffer,
    enableKeccakAccel = enableKeccakAccel,
    enableNttAccel = enableNttAccel
  )

  val firtoolOpts = Array(
    "-disable-all-randomization",
    "-strip-debug-info",
    "--lowering-options=disallowLocalVariables,disallowPackedArrays"
  )

  if (emitFpga) {
    val bramWords    = ramKb * 256
    val bootRomWords = bootRomKb * 256
    println(s"[EmitVerilog] FPGA mode targetDir=$targetDir, ramKb=$ramKb, bootRomKb=$bootRomKb, uartDiv=$uartDiv, tohost=0x${tohostAddr.toString(16)}, initHex='$initHexFile', cfg=$cfg")
    ChiselStage.emitSystemVerilogFile(
      new MyRvFpgaTop(
        cfg = cfg,
        bramWords = bramWords,
        bootRomWords = bootRomWords,
        initHexFile = initHexFile,
        tohostAddr = tohostAddr,
        uartCyclesPerBit = uartDiv
      ),
      args = Array("--target-dir", targetDir),
      firtoolOpts = firtoolOpts
    )
  } else {
    println(s"[EmitVerilog] SoC mode targetDir=$targetDir, cfg=$cfg")
    ChiselStage.emitSystemVerilogFile(
      new MyRvSocTop(cfg),
      args = Array("--target-dir", targetDir),
      firtoolOpts = firtoolOpts
    )
  }
}
