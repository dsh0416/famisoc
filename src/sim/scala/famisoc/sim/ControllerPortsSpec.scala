package famisoc.sim

import chisel3.simulator.scalatest.ChiselSim
import famisoc.bus.ControllerPorts
import org.scalatest.flatspec.AnyFlatSpec

class ControllerPortsSpec extends AnyFlatSpec with ChiselSim {
  "Controller ports" should "sample OUT on get cycles and preserve each console's /OE clock across DMA" in {
    simulate(new ControllerPorts) { dut =>
      val io = dut.io
      io.bus.readStart.poke(false); io.bus.writeStart.poke(false)
      io.bus.read.poke(false); io.bus.write.poke(false)
      io.bus.address.poke(0); io.bus.writeData.poke(0)
      io.cpuEnable.poke(false); io.putCycle.poke(false)
      io.buttons(0).poke(0); io.buttons(1).poke(0)

      var put = false
      def cycle(port: Int = -1, write: Int = -1): Int = {
        // An inactive strobe between CPU edges must not end an /OE pulse.
        io.cpuEnable.poke(false); io.bus.read.poke(false); io.bus.write.poke(false)
        dut.clock.step(2)
        io.cpuEnable.poke(true); io.putCycle.poke(put)
        io.bus.address.poke(if (port == 1) 0x4017 else 0x4016)
        io.bus.read.poke(port >= 0); io.bus.write.poke(write >= 0)
        io.bus.writeData.poke(write & 255)
        val data = io.bus.readData.peek().litValue.toInt
        dut.clock.step()
        put = !put
        data
      }
      def latch(): Unit = {
        if (put) cycle()
        cycle(write = 1); cycle(); cycle(write = 0)
      }

      for (nes <- Seq(false, true)) {
        io.nesMode.poke(nes)
        dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
        put = false
        io.buttons(0).poke(1); io.buttons(1).poke(2)
        cycle() // A one followed by a zero on put then get never strobes.
        cycle(write = 1); cycle(write = 0)
        assert(cycle(0) == 0)
        cycle(write = 3)
        assert(cycle(0) == 1)
        io.buttons(0).poke(2)
        assert(cycle(0) == 0)
        io.buttons(0).poke(1)
        cycle(write = 0); cycle() // OUT goes low at the next get boundary.
        io.buttons(0).poke(0)
        assert(cycle(0) == 1)
        assert(cycle(0) == (if (nes) 1 else 0))
        assert(cycle(1) == 0)
        assert(cycle(0) == 0)
        assert(cycle(1) == 1)

        val consumed = if (nes) Seq(false -> 2, true -> 1) else Seq(false -> 4, true -> 5)
        for ((conflict, shifted) <- consumed) {
          io.buttons(0).poke(0x55)
          latch()
          // DMA halt, dummy, alignment, sample get, resumed CPU read.
          // Only a sample get also decoding $4016 keeps /OE asserted.
          assert(Seq.fill(3)(cycle(0)) == (if (nes) Seq(1, 1, 1) else Seq(1, 0, 1)))
          if (conflict) assert(cycle(0) == (if (nes) 1 else 0)) else cycle()
          assert(cycle(0) == (if (conflict) 1 else 0))
          cycle()
          for (bit <- shifted until 10) {
            assert(cycle(0) == (if (bit >= 8) 1 else (0x55 >> bit) & 1))
            cycle()
          }
        }
      }
    }
  }
}
