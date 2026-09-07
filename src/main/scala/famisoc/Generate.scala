package famisoc

import circt.stage.ChiselStage

object Generate extends App {
  ChiselStage.emitSystemVerilogFile(
    new FamiSoC,
    args = Array("--target-dir", "generated"),
    firtoolOpts = Array("-disable-all-randomization", "-strip-debug-info")
  )
  ChiselStage.emitSystemVerilogFile(
    new apu.ApuCore,
    args = Array("--target-dir", "generated/apu-core"),
    firtoolOpts = Array("-disable-all-randomization", "-strip-debug-info")
  )
  ChiselStage.emitSystemVerilogFile(
    new apu.ApuSynth,
    args = Array("--target-dir", "generated/apu"),
    firtoolOpts = Array("-disable-all-randomization", "-strip-debug-info")
  )
  ChiselStage.emitSystemVerilogFile(
    new apu.Pcm48k,
    args = Array("--target-dir", "generated/pcm"),
    firtoolOpts = Array("-disable-all-randomization", "-strip-debug-info")
  )
}
