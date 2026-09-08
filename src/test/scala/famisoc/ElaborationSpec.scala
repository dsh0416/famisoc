package famisoc

import circt.stage.ChiselStage
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class ElaborationSpec extends AnyFlatSpec with Matchers {
  "FamiSoC" should "elaborate the bus, RAM and APU with peripheral interfaces" in {
    val chirrtl = ChiselStage.emitCHIRRTL(new FamiSoC)
    chirrtl should include("module FamiSoC")
    Seq("cpuEnable", "ppuEnable", "apuEnable", "Cpu6502", "CpuAlu", "OamDma", "CpuBus", "ApuAudio", "cartridge", "pcmValid").foreach { port =>
      chirrtl should include(port)
    }
  }
  "FamiConsole" should "elaborate the PPU memory and native pixel interfaces" in {
    val chirrtl = ChiselStage.emitCHIRRTL(new FamiConsole)
    chirrtl should include("module FamiConsole")
    Seq("PpuCore", "ppuMemory", "pixel", "frameStart", "frameEnd", "ppuDebug").foreach { port =>
      chirrtl should include(port)
    }
  }
}
