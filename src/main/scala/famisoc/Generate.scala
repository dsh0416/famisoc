package famisoc

import circt.stage.ChiselStage

object Generate extends App {
  ChiselStage.emitSystemVerilogFile(
    new FamiSoC,
    args = Array("--target-dir", "generated"),
    firtoolOpts = Array("-disable-all-randomization", "-strip-debug-info")
  )
}
