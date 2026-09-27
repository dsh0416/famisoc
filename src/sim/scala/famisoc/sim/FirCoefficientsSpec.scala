package famisoc.sim

import chisel3.simulator.scalatest.ChiselSim
import famisoc.apu.{AudioTables, FirCoefficients}
import org.scalatest.flatspec.AnyFlatSpec

class FirCoefficientsSpec extends AnyFlatSpec with ChiselSim {
  "The banked FIR ROM" should "read every signed coefficient in one clock and hold while disabled" in {
    simulate(new FirCoefficients) { dut =>
      dut.io.enable.poke(true)
      dut.io.address.poke(0)
      dut.clock.step()
      var previous = AudioTables.fir.head
      dut.io.coefficient.expect(previous)
      // Odd multiplication permutes all 8192 addresses while changing banks
      // frequently; this catches selectors pipelined separately from the data.
      for (step <- AudioTables.fir.indices) {
        val address = (step * 4051) % AudioTables.fir.size
        dut.io.address.poke(address)
        dut.io.enable.poke(true)
        dut.io.coefficient.expect(previous)
        dut.clock.step()
        previous = AudioTables.fir(address)
        dut.io.coefficient.expect(previous)
        if (step % 31 == 0) {
          dut.io.enable.poke(false)
          for (offset <- 1 to 3) {
            dut.io.address.poke((address + offset * 17) % AudioTables.fir.size)
            dut.clock.step()
            dut.io.coefficient.expect(previous)
          }
        }
      }
    }
  }
}
