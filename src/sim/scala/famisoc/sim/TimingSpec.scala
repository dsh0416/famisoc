package famisoc.sim

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import famisoc.NtscTiming
import org.scalatest.flatspec.AnyFlatSpec

class TimingSpec extends AnyFlatSpec with ChiselSim {
  "NtscTiming" should "produce NTSC enables and recover phase after reset" in {
    simulate(new NtscTiming) { dut =>
      def reset(): Unit = {
        dut.reset.poke(true); dut.clock.step(2)
        dut.io.cpuEnable.expect(false); dut.io.ppuEnable.expect(false); dut.io.apuEnable.expect(false)
        dut.io.cpuPrepare.expect(false)
        dut.reset.poke(false)
      }
      def checkCycles(n: Int): Unit = for (cycle <- 1 to n) {
        dut.io.cpuEnable.expect(cycle % 12 == 0)
        dut.io.cpuPrepare.expect(cycle % 12 == 6)
        dut.io.ppuEnable.expect(cycle % 4 == 0)
        dut.io.apuEnable.expect(cycle % 12 == 0)
        dut.clock.step()
      }
      reset(); checkCycles(1200); checkCycles(5); reset(); checkCycles(120)
    }
  }
}
