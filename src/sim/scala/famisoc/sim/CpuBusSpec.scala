package famisoc.sim

import chisel3.simulator.scalatest.ChiselSim
import famisoc.bus.CpuBus
import org.scalatest.flatspec.AnyFlatSpec

class CpuBusSpec extends AnyFlatSpec with ChiselSim {
  "CPU bus" should "decode both directions, mirror RAM and preserve external open bus" in {
    simulate(new CpuBus) { dut =>
      val io = dut.io
      io.cpu.valid.poke(false); io.cpu.write.poke(false)
      io.cpu.address.poke(0); io.cpu.writeData.poke(0); io.cpuEnable.poke(false); io.cpuPrepare.poke(false)
      io.apu.readData.poke(4); io.apu.readMask.poke(0xdf)
      io.ppu.readData.poke(0x52); io.ppu.readMask.poke(255)
      io.controllers.readData.poke(1); io.controllers.readMask.poke(1)
      io.cartridge.readData.poke(0x93); io.cartridge.readMask.poke(255)
      dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)

      def request(address: Int, write: Boolean, data: Int = 0): Unit = {
        io.cpuEnable.poke(false)
        io.cpu.address.poke(address); io.cpu.writeData.poke(data)
        io.cpu.write.poke(write); io.cpu.valid.poke(true)
        val held = io.openBus.peek().litValue
        io.cpuPrepare.poke(true); io.cpu.prepare.expect(true); io.cpu.accept.expect(false)
        dut.clock.step(); io.cpuPrepare.poke(false)
        io.cpu.valid.poke(false); io.cpu.address.poke(0xffff); io.cpu.writeData.poke(0xee); io.cpu.write.poke(!write)
        dut.clock.step(5); io.openBus.expect(held)
        io.cpuEnable.poke(true)
      }
      def finish(): Unit = { dut.clock.step(); io.cpuEnable.poke(false); io.cpu.accept.expect(false) }
      def write(address: Int, data: Int): Unit = { request(address, true, data); finish() }
      def read(address: Int, expected: Int): Unit = {
        request(address, false); io.cpu.accept.expect(true); io.cpu.readData.expect(expected); finish()
      }
      // Deliberately keep all response masks asserted, even on unselected ports.
      val boundaries = Seq(0, 0x1fff, 0x2000, 0x2007, 0x2008, 0x3fff, 0x4000, 0x400f,
        0x4010, 0x4013, 0x4014, 0x4015, 0x4016, 0x4017, 0x4018, 0x401f, 0x4020, 0x5fff, 0x6000, 0x8000, 0xffff)
      for (address <- boundaries; isWrite <- Seq(false, true)) {
        request(address, isWrite, 0x5a)
        io.apu.read.expect(!isWrite && address == 0x4015)
        io.apu.write.expect(isWrite && ((address >= 0x4000 && address <= 0x4013) || address == 0x4015 || address == 0x4017))
        io.ppu.read.expect(!isWrite && address >= 0x2000 && address < 0x4000)
        io.ppu.write.expect(isWrite && address >= 0x2000 && address < 0x4000)
        io.controllers.read.expect(!isWrite && (address == 0x4016 || address == 0x4017))
        io.controllers.write.expect(isWrite && address == 0x4016)
        io.cartridge.read.expect(!isWrite && address >= 0x4020)
        io.cartridge.write.expect(isWrite && address >= 0x4020)
        io.oamDmaWrite.expect(isWrite && address == 0x4014)
        io.oamDmaPage.expect(0x5a)
        io.apu.address.expect(address); io.cartridge.address.expect(address)
        io.controllers.address.expect(address); io.ppu.address.expect(0x2000 | (address & 7))
        for (port <- Seq(io.ppu, io.controllers, io.cartridge)) port.writeData.expect(0x5a)
        io.apu.writeData.expect(0x5a)
        // Prepared requests have no I/O side effects outside the completion edge.
        io.cpuEnable.poke(false); io.cpu.accept.expect(false)
        io.apu.read.expect(false); io.apu.write.expect(false)
        for (port <- Seq(io.ppu, io.controllers, io.cartridge)) { port.read.expect(false); port.write.expect(false) }
        io.oamDmaWrite.expect(false)
        io.cpuEnable.poke(true); finish()
      }

      val addresses = (Seq(0, 0x123, 0x456, 0x7ff) ++ (0 until 11).map(1 << _)).distinct
      for ((address, index) <- addresses.zipWithIndex) write(address + (index % 4) * 0x800, index + 17)
      for ((address, index) <- addresses.zipWithIndex; mirror <- 0 until 4) read(address + mirror * 0x800, index + 17)
      write(0x4018, 0xa5); read(0x4015, 0x24); io.openBus.expect(0xa5)
      read(0x4015, 0x24); read(0x4000, 0xa5); read(0x4014, 0xa5); read(0x401f, 0xa5)
      write(0x4018, 0xa0); read(0x4016, 0xa1); io.openBus.expect(0xa1)
      read(0x4017, 0xa1); read(0x2008, 0x52); read(0xffff, 0x93)
      for (port <- Seq(io.ppu, io.controllers, io.cartridge)) port.readMask.poke(0)
      for (address <- Seq(0x2000, 0x4016, 0x4017, 0x4020)) read(address, 0x93)
      // A reset between preparation and completion cancels the pending write.
      request(0, true, 0xee); io.cpuEnable.poke(false); dut.clock.step(24); io.openBus.expect(0x93)
      dut.reset.poke(true); io.cpuEnable.poke(true)
      io.cpu.accept.expect(false); dut.clock.step(2); io.cpuEnable.poke(false); dut.reset.poke(false)
      io.openBus.expect(0); read(0, 17)
      // Late inputs cannot create a transaction without a preparation edge.
      io.cpu.address.poke(0); io.cpu.writeData.poke(0xee); io.cpu.write.poke(true); io.cpu.valid.poke(true)
      io.cpuEnable.poke(true); io.cpu.accept.expect(false); dut.clock.step(2); io.cpuEnable.poke(false)
      read(0, 17)
      // Sampling valid=false must not reuse the preceding RAM response/request.
      io.cpu.valid.poke(false); io.cpuPrepare.poke(true); dut.clock.step(); io.cpuPrepare.poke(false)
      io.cpuEnable.poke(true); io.cpu.accept.expect(false); dut.clock.step(); io.cpuEnable.poke(false)
      // Preparation during reset must not schedule a write after reset releases.
      io.cpu.valid.poke(true); io.cpu.address.poke(0); io.cpu.writeData.poke(0xee); io.cpu.write.poke(true)
      dut.reset.poke(true); io.cpuPrepare.poke(true); io.cpu.prepare.expect(false); dut.clock.step(2)
      io.cpuPrepare.poke(false); io.cpu.valid.poke(false); dut.reset.poke(false)
      io.cpuEnable.poke(true); io.cpu.accept.expect(false); dut.clock.step(); io.cpuEnable.poke(false)
      read(0, 17)
    }
  }
}
