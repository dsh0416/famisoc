package famisoc.sim

import chisel3.simulator.scalatest.ChiselSim
import famisoc.bus.CpuRam
import org.scalatest.flatspec.AnyFlatSpec

class CpuRamSpec extends AnyFlatSpec with ChiselSim {
  "CPU synchronous RAM" should "return clocked reads, hold responses and preserve contents across reset" in {
    simulate(new CpuRam) { dut =>
      val io = dut.io
      io.readEnable.poke(false); io.readAddress.poke(0)
      io.writeEnable.poke(false); io.writeAddress.poke(0); io.writeData.poke(0)
      dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
      def write(address: Int, value: Int): Unit = {
        io.writeAddress.poke(address); io.writeData.poke(value); io.writeEnable.poke(true)
        dut.clock.step(); io.writeEnable.poke(false)
      }
      write(0, 0x12); write(1, 0xa5); write(2047, 0x73)
      io.readAddress.poke(0); io.readEnable.poke(true); dut.clock.step(); io.readData.expect(0x12)
      // Address changes alone do not perform an asynchronous read.
      io.readAddress.poke(1); io.readData.expect(0x12)
      dut.clock.step(); io.readData.expect(0xa5)
      io.readAddress.poke(2047); io.readData.expect(0xa5)
      dut.clock.step(); io.readData.expect(0x73)
      io.readEnable.poke(false); io.readAddress.poke(0)
      dut.clock.step(20); io.readData.expect(0x73)
      write(0, 0x49); io.readData.expect(0x73)
      io.readEnable.poke(true); dut.clock.step(); io.readData.expect(0x49)
      io.readEnable.poke(false)
      io.writeEnable.poke(true); io.writeData.poke(0xff)
      dut.reset.poke(true); dut.clock.step(2); io.writeEnable.poke(false); dut.reset.poke(false)
      io.readEnable.poke(true); dut.clock.step(); io.readData.expect(0x49)
      io.readAddress.poke(2047); dut.clock.step(); io.readData.expect(0x73)
    }
  }
}
