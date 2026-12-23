package famisoc

import circt.stage.ChiselStage
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}

object Generate extends App {
  ChiselStage.emitSystemVerilogFile(
    new FamiSoC,
    args = Array("--target-dir", "generated"),
    firtoolOpts = Array("-disable-all-randomization", "-strip-debug-info")
  )
  ChiselStage.emitSystemVerilogFile(
    new FamiConsole,
    args = Array("--target-dir", "generated/console"),
    firtoolOpts = Array("-disable-all-randomization", "-strip-debug-info")
  )
  ChiselStage.emitSystemVerilogFile(
    new bus.ControllerPorts,
    args = Array("--target-dir", "generated/controllers"),
    firtoolOpts = Array("-disable-all-randomization", "-strip-debug-info")
  )
  ChiselStage.emitSystemVerilogFile(
    new BusSoC,
    args = Array("--target-dir", "generated/bus-soc"),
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
  ChiselStage.emitSystemVerilogFile(
    new cart.MapperCartridge,
    args = Array("--target-dir", "generated/cartridge"),
    firtoolOpts = Array("-disable-all-randomization", "-strip-debug-info")
  )
  // Disabling randomization also removes firtool's default memory-init macro.
  // Explicit ROM initialization must remain enabled, including for FPGA synthesis.
  for (directory <- Seq("generated", "generated/console", "generated/bus-soc", "generated/apu", "generated/pcm")) {
    val filelist = Paths.get(directory, "filelist.f")
    val contents = "+define+ENABLE_INITIAL_MEM_\n" + Files.readString(filelist)
    Files.writeString(filelist, contents, StandardCharsets.UTF_8)
  }
}
