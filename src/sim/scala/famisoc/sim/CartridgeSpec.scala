package famisoc.sim

import chisel3._
import chisel3.util.MuxLookup
import chisel3.simulator.scalatest.ChiselSim
import famisoc.{FamiConsole, PowerOn}
import famisoc.cart.{CartridgeBus, MapperCartridge, Nrom}
import org.scalatest.flatspec.AnyFlatSpec

/** Interrupt test cartridge. A write to $8000 drives the mapper IRQ line
  * from bit 0. Only the IRQ handler can acknowledge it and load $5a.
  */
class IrqCartridge extends Module {
  val bus = IO(Flipped(new CartridgeBus))
  private val cpu = bus.cartridge
  private val pending = RegInit(false.B)
  when(cpu.write && cpu.address === "h8000".U) { pending := cpu.writeData(0) }
  bus.cartridgeIrq := pending
  bus.ppuMemory.readData := 0.U
  cpu.readMask := Mux(cpu.address(15), "hff".U, 0.U)
  private def bytes(at: Int, code: Int*) = code.zipWithIndex.map { case (b, i) => (at + i).U -> b.U }
  cpu.readData := MuxLookup(cpu.address, "hea".U)(
    bytes(0x8000, 0x58, 0xa9, 1, 0x8d, 0, 0x80, 0x4c, 6, 0x80) ++
    bytes(0x8010, 0xa9, 0, 0x8d, 0, 0x80, 0xa9, 0x5a, 0x4c, 0x17, 0x80) ++
    bytes(0xfffc, 0, 0x80, 0x10, 0x80))
}

class CartridgeIrqHarness extends Module {
  val irq = IO(Output(Bool()))
  val a = IO(Output(UInt(8.W)))
  val console = Module(new FamiConsole)
  val mapper = Module(new IrqCartridge)
  console.io.power := PowerOn.defaults
  console.io.controllers.readData := 0.U
  console.io.controllers.readMask := 0.U
  mapper.bus.cartridge <> console.io.cartridge
  mapper.bus.ppuMemory <> console.io.ppuMemory
  mapper.bus.cpuEnable := console.io.cpuEnable
  mapper.bus.ppuEnable := console.io.ppuEnable
  console.io.cartridgeIrq := mapper.bus.cartridgeIrq
  irq := console.io.irq
  a := console.io.cpuDebug.a
}

class CartridgeSpec extends AnyFlatSpec with ChiselSim {
  "Cartridge IRQ" should "vector the CPU through $fffe and clear on mapper acknowledgement" in {
    simulate(new CartridgeIrqHarness) { dut =>
      dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
      dut.irq.expect(false)
      dut.clock.stepUntil(dut.irq, 1, 24 * 12)
      dut.a.expect(1)
      dut.clock.step(32 * 12)
      dut.irq.expect(false); dut.a.expect(0x5a)
    }
  }

  "Switchable cartridges" should "respect serial writes, physical address lines, bus conflicts and qualified A12 rises" in {
    simulate(new MapperCartridge(inspector = true)) { dut =>
      val cpu = dut.bus.cartridge
      val ppu = dut.bus.ppuMemory
      val config = dut.config
      dut.bus.cpuEnable.poke(true); dut.bus.ppuEnable.poke(true)
      cpu.readStart.poke(false); cpu.writeStart.poke(false)
      cpu.address.poke(0); cpu.read.poke(false); cpu.write.poke(false); cpu.writeData.poke(0)
      ppu.address.poke(0); ppu.read.poke(false); ppu.write.poke(false); ppu.writeData.poke(0)
      config.prgRamMask.poke(8191); config.vertical.poke(false); config.fourScreen.poke(false)
      config.busConflicts.poke(false)
      dut.inspectAddress.get.poke(0)

      // The marker at the start of each bank is its physical bank number.
      def power(mapper: Int, prgBanks: Int, chrBanks: Int = 0): Unit = {
        config.mapper.poke(mapper); config.prgMask.poke(prgBanks - 1)
        config.chrMask.poke(chrBanks.max(8) - 1); config.chrRam.poke(chrBanks == 0)
        dut.reset.poke(true); dut.load.poke(true); dut.loadChr.poke(false)
        for (i <- 0 until prgBanks) {
          dut.loadAddress.poke(i * 8192); dut.loadData.poke(i); dut.clock.step()
        }
        dut.loadChr.poke(true)
        for (i <- 0 until chrBanks.max(8)) {
          dut.loadAddress.poke(i * 1024); dut.loadData.poke(i); dut.clock.step()
        }
        dut.load.poke(false); dut.reset.poke(false)
      }
      def write(a: Int, v: Int): Unit = {
        cpu.write.poke(true); cpu.address.poke(a); cpu.writeData.poke(v)
        dut.clock.step(); cpu.write.poke(false)
      }
      def read(a: Int, v: Int): Unit = {
        cpu.read.poke(true); cpu.address.poke(a)
        cpu.readMask.expect(255); cpu.readData.expect(v); cpu.read.poke(false)
      }
      def serial(a: Int, v: Int): Unit = {
        for (i <- 0 until 5) {
          dut.clock.step() // an intervening CPU read
          write(if (i == 4) a else 0x8000, (v >> i) & 1)
        }
      }

      power(1, 64)
      serial(0xe000, 3)
      read(0x8000, 6); read(0xc000, 30)
      serial(0x8000, 0) // 32 KiB, low PRG bank bit ignored
      read(0x8000, 4); read(0xc000, 6)
      serial(0x8000, 8) // fixed first bank at $8000
      read(0x8000, 0); read(0xc000, 6)
      dut.clock.step()
      write(0x8000, 1); write(0x8000, 0x80) // D7 reset cannot be filtered
      read(0x8000, 6); read(0xc000, 30)
      write(0xe000, 1) // this D0 write must be filtered
      serial(0xe000, 2)
      read(0x8000, 4)
      serial(0xa000, 16) // SUROM region affects even the fixed bank
      read(0x8000, 36); read(0xc000, 62)
      serial(0x8000, 0x1c)
      ppu.address.poke(0x1000); read(0xc000, 30)
      ppu.address.poke(0); read(0xc000, 62)
      power(1, 32)
      write(0x6000, 0x55)
      serial(0xa000, 16) // SNROM extra RAM disable
      cpu.address.poke(0x6000); cpu.readMask.expect(0)
      write(0x6000, 0xaa)
      serial(0xa000, 0); read(0x6000, 0x55)

      config.busConflicts.poke(true)
      power(2, 64)
      write(0xe000, 19) // $3f AND $13
      read(0x8000, 38); read(0xc000, 62)
      write(0x8000, 7) // old $8000 drives $26, so select bank 6
      read(0x8000, 12)
      power(3, 4, 32)
      write(0xa000, 3) // $01 AND $03
      ppu.readData.expect(8); dut.inspectData.get.expect(8)
      config.busConflicts.poke(false)
      power(7, 32)
      write(0x8000, 0x17)
      read(0x8000, 28); read(0xe000, 31)
      ppu.address.poke(0x2000); ppu.write.poke(true); ppu.writeData.poke(0x69)
      dut.clock.step(); ppu.write.poke(false)
      write(0x8000, 0); ppu.readData.expect(0)
      write(0x8000, 16); ppu.address.poke(0x2c00); ppu.readData.expect(0x69)

      power(4, 64, 256)
      write(0x8000, 6); write(0x8001, 0xfd)
      read(0x8000, 61); read(0xc000, 62)
      write(0x8000, 0xc0); write(0x8001, 255)
      read(0x8000, 62); read(0xc000, 61)
      ppu.address.poke(0x1000); ppu.readData.expect(254)
      ppu.address.poke(0x1400); ppu.readData.expect(255)
      write(0xa001, 0); cpu.address.poke(0x6000); cpu.readMask.expect(0)

      // With both PPU strobes off, only real M2 edges during A12 low
      // qualify the next rise. Long waits in dots alone must not count.
      def edge(lowCycles: Int, expectIrq: Boolean = false): Unit = {
        ppu.address.poke(0)
        dut.bus.cpuEnable.poke(false); dut.clock.step(12)
        dut.bus.cpuEnable.poke(true); dut.clock.step(lowCycles)
        ppu.address.poke(0x1000); dut.clock.step()
        dut.bus.cartridgeIrq.expect(false)
        dut.bus.ppuEnable.poke(false); dut.clock.step(3)
        dut.bus.cartridgeIrq.expect(false)
        dut.bus.ppuEnable.poke(true); dut.clock.step()
        dut.bus.cartridgeIrq.expect(expectIrq)
      }
      write(0xc000, 1); write(0xc001, 0); write(0xe001, 0)
      edge(3) // reload 1
      edge(2)
      edge(3, expectIrq = true)
      write(0xe000, 0); dut.bus.cartridgeIrq.expect(false)
      write(0xc000, 0); write(0xe001, 0)
      edge(3, expectIrq = true) // MMC3B reload to zero
    }
  }

  "NROM" should "mirror PRG and nametables, protect ROM and retain cartridge RAM on reset" in {
    simulate(new Nrom) { dut =>
      val cpu = dut.bus.cartridge
      val ppu = dut.bus.ppuMemory
      dut.bus.cpuEnable.poke(true); dut.bus.ppuEnable.poke(true)
      cpu.readStart.poke(false); cpu.writeStart.poke(false)
      cpu.address.poke(0x8000); cpu.read.poke(false); cpu.write.poke(false); cpu.writeData.poke(0)
      ppu.address.poke(0); ppu.read.poke(false); ppu.write.poke(false); ppu.writeData.poke(0)
      dut.prg32.poke(false); dut.prgRamMask.poke(0); dut.chrRam.poke(false); dut.vertical.poke(false)
      dut.reset.poke(true); dut.load.poke(true); dut.loadChr.poke(false)
      dut.loadAddress.poke(0); dut.loadData.poke(0x12); dut.clock.step()
      dut.loadAddress.poke(0x4000); dut.loadData.poke(0x34); dut.clock.step()
      dut.loadChr.poke(true); dut.loadAddress.poke(0); dut.loadData.poke(0x56); dut.clock.step()
      dut.reset.poke(false); dut.load.poke(false)
      dut.bus.cartridgeIrq.expect(false)
      cpu.address.poke(0xc000); cpu.write.poke(true); cpu.writeData.poke(0xff)
      ppu.write.poke(true); ppu.writeData.poke(0xff); dut.clock.step()
      cpu.write.poke(false); cpu.read.poke(true); ppu.write.poke(false); ppu.read.poke(true)
      cpu.readMask.expect(255); cpu.readData.expect(0x12); ppu.readData.expect(0x56)
      dut.prg32.poke(true); cpu.readData.expect(0x34)
      cpu.address.poke(0x6000); cpu.readMask.expect(0)
      dut.prgRamMask.poke(0x7ff); cpu.readMask.expect(255); cpu.readData.expect(0)
      cpu.read.poke(false); cpu.write.poke(true); cpu.writeData.poke(0xab)
      dut.chrRam.poke(true); ppu.read.poke(false); ppu.write.poke(true); ppu.writeData.poke(0xcd)
      dut.clock.step()
      cpu.write.poke(false); ppu.address.poke(0x2000); ppu.writeData.poke(0xef); dut.clock.step()
      ppu.write.poke(false); dut.reset.poke(true); dut.clock.step(); dut.reset.poke(false)
      cpu.read.poke(true); cpu.address.poke(0x7800); cpu.readData.expect(0xab)
      ppu.read.poke(true); ppu.address.poke(0); ppu.readData.expect(0xcd)
      ppu.address.poke(0x2400); ppu.readData.expect(0xef)
      dut.vertical.poke(true); ppu.address.poke(0x2800); ppu.readData.expect(0xef)
    }
  }
}
