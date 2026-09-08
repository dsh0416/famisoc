package famisoc.sim

import chisel3.Module
import chisel3.simulator.{LayerControl, Randomization, Settings}
import svsim.{CommonCompilationSettings, CommonSettingsModifications}

object AudioSimulation {
  // firtool 1.158 emits memory randomization after $readmemh, overwriting ROMs.
  // Keep register randomization, but preserve explicit coefficient initialization.
  def settings[A <: Module]: Settings[A] =
    Settings.default[A].copy(randomization = Randomization.random.copy(memories = false))

  /** Interactive ROM runs favor execution speed. Verilator maps this to -O3,
    * -march=native/-mtune=native, and fast deterministic X handling. Unit tests
    * retain assertions and random register initialization through settings above.
    */
  val optimizeForSpeed: CommonSettingsModifications = new CommonSettingsModifications {
    override def apply(settings: CommonCompilationSettings): CommonCompilationSettings =
      settings.copy(optimizationStyle = CommonCompilationSettings.OptimizationStyle.OptimizeForSimulationSpeed)
  }
  def fastSettings[A <: Module]: Settings[A] =
    Settings.default[A].copy(verilogLayers = LayerControl.DisableAll, randomization = Randomization.uninitialized)
}
