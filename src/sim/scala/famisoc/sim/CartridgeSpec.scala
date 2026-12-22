package famisoc.sim

import chisel3._
import chisel3.util.MuxLookup
import chisel3.simulator.scalatest.ChiselSim
import famisoc.{FamiConsole, PowerOn}
import famisoc.cart.{CartridgeBus, Nrom}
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
