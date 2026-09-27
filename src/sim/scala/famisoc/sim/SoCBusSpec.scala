package famisoc.sim

import chisel3._
import chisel3.util.Cat
import chisel3.simulator.scalatest.ChiselSim
import famisoc.BusSoC
import org.scalatest.flatspec.AnyFlatSpec

class SoCHarness extends BusSoC {
  val capture = IO(new CapturePort)
  val recorder = Module(new SampleCapture(mixedLatency = 1))
  recorder.io.cpuEnable := io.cpuEnable
  recorder.io.valid := io.pcmValid
  recorder.io.pcm := io.pcm
  recorder.io.levels := Cat(io.debug.dmc, io.debug.noise, io.debug.triangle, io.debug.pulse2, io.debug.pulse1)
  recorder.io.mixed := io.mixed
  capture <> recorder.io.port
}

class SoCBusSpec extends AnyFlatSpec with ChiselSim {
  "FamiSoC bus and APU" should "sample one transaction per CPU edge while audio and IRQ keep running" in {
    simulate(new SoCHarness, settings = AudioSimulation.settings[SoCHarness]) { dut =>
      val io = dut.io
      io.dma.accept.poke(false); io.dma.data.poke(0)
      io.cpu.valid.poke(false); io.cpu.write.poke(false); io.cpu.address.poke(0); io.cpu.writeData.poke(0)
      for (port <- Seq(io.ppu, io.controllers, io.cartridge)) { port.readData.poke(0); port.readMask.poke(0) }
      dut.capture.pcmAddress.poke(0); dut.capture.dacAddress.poke(0)
      dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
      var reader = new CaptureReader(dut, dut.capture, true)
      def edge(): Long = ((reader.master + 6) / 12 + 1) * 12
      def write(address: Int, data: Int): Unit = {
        val at = edge()
        io.cpu.address.poke(address); io.cpu.writeData.poke(data); io.cpu.write.poke(true); io.cpu.valid.poke(true)
        reader.runTo(at - 7); io.cpu.prepare.expect(true); io.cpu.accept.expect(false)
        reader.runTo(at - 6)
        // The bus owns a snapshot now; the master may release/change its pins.
        io.cpu.valid.poke(false); io.cpu.address.poke(0x4011); io.cpu.writeData.poke(0)
        reader.runTo(at - 1); io.cpu.accept.expect(true)
        reader.runTo(at); io.cpu.valid.poke(false)
      }
      def read(address: Int, expected: Int): Unit = {
        val at = edge()
        io.cpu.address.poke(address); io.cpu.write.poke(false); io.cpu.valid.poke(true)
        reader.runTo(at - 7); io.cpu.prepare.expect(true)
        reader.runTo(at - 6); io.cpu.valid.poke(false); io.cpu.address.poke(0x4011)
        reader.runTo(at - 1); io.cpu.accept.expect(true); io.cpu.readData.expect(expected)
        reader.runTo(at); io.cpu.valid.poke(false)
      }
      // A request arriving after prepare must not complete in this CPU cycle.
      reader.runTo(6)
      io.cpu.valid.poke(true); io.cpu.write.poke(true); io.cpu.address.poke(0x4011); io.cpu.writeData.poke(127)
      reader.runTo(10); io.cpu.accept.expect(false); io.debug.dmc.expect(0); io.openBus.expect(0)
      io.cpu.valid.poke(false); reader.runTo(12); io.debug.dmc.expect(0)
      write(0x4011, 0xff); io.debug.dmc.expect(127)
      write(0x4015, 4); write(0x4008, 0xff); write(0x400a, 3); write(0x400b, 0)
      write(0x4017, 0xc0)
      reader.runTo(reader.master + 60); io.debug.triangleLinear.expect(127)
      write(0x4018, 0xa0); read(0x4015, 0x24); io.openBus.expect(0xa0)
      read(0x4017, 0xa0) // absent controller, not APU status
      write(0x10, 0x67); write(0x11, 0x95)
      read(0x1810, 0x67); read(0x811, 0x95); read(0x1010, 0x67)
      val phase = io.debug.trianglePhase.peek().litValue
      io.cpu.valid.poke(false); reader.runTo(reader.master + 48)
      io.debug.trianglePhase.expect((phase + 1) & 31)
      reader.runTo(AudioClock.deadline(256) + 1)
      assert(reader.samples.size == 256 && reader.samples.exists(_ != 0))
      write(0x4015, 0)
      val held = io.debug.triangle.peek().litValue
      reader.runTo(reader.master + 240); io.debug.triangle.expect(held)

      // Fresh frame timeline: bus idle never stalls frame IRQ or clears it.
      dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
      reader = new CaptureReader(dut, dut.capture, true)
      write(0x4018, 0xa0)
      reader.runTo(29828L * 12); io.irq.expect(false)
      // The CPU IRQ pin follows the internal frame flag one CPU cycle later.
      reader.runTo(29829L * 12); io.irq.expect(true)
      read(0x4017, 0xa0); io.irq.expect(true)
      reader.runTo(29831L * 12)
      read(0x4015, 0x60); io.irq.expect(true); io.openBus.expect(0xa0)
      reader.runTo(reader.master + 12); io.irq.expect(false)
      read(0x4018, 0xa0)
    }
  }
}
