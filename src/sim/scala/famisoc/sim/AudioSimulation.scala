package famisoc.sim

import chisel3.Module
import chisel3.simulator.{Randomization, Settings}

object AudioSimulation {
  // firtool 1.158 emits memory randomization after $readmemh, overwriting ROMs.
  // Keep register randomization, but preserve explicit coefficient initialization.
  def settings[A <: Module]: Settings[A] =
    Settings.default[A].copy(randomization = Randomization.random.copy(memories = false))
}
