package famisoc.cart

import chisel3._
import chisel3.util.{Cat, log2Ceil}
import famisoc.bus.DevicePort
import famisoc.ppu.PpuMemoryPort

/** Console-facing bus. A mapper consumes its flipped form. The address lines
  * remain visible independently of read/write strobes, e.g. for A12 counters.
  * Cartridge IRQ is active high inside the SoC.
  */
class CartridgeBus extends Bundle {
  val cartridge = new DevicePort
  val ppuMemory = new PpuMemoryPort
  val cpuEnable = Output(Bool())
  val ppuEnable = Output(Bool())
  val cartridgeIrq = Input(Bool())
}

/** Mapper 0 has no shared CPU/PPU state. Keeping the two halves independent
  * lets the split simulator instantiate exactly the same address decoders.
  * A mask of zero disconnects PRG-RAM and preserves CPU open bus.
  */
class NromPrg(bus: DevicePort, prg32: Bool, ramMask: UInt, romSize: Int = 32768) {
  require(romSize == 16384 || romSize == 32768)
  val rom = Mem(romSize, UInt(8.W))
  val ram = Mem(8192, UInt(8.W))
  val irq = false.B
  private val romAddress = Cat(prg32 && bus.address(14), bus.address(13, 0))
  private val ramAddress = bus.address(12, 0) & ramMask
  private val ramSelected = ramMask.orR && bus.address(15, 13) === 3.U
  bus.readData := Mux(ramSelected, ram(ramAddress), rom(romAddress(log2Ceil(romSize) - 1, 0)))
  bus.readMask := Mux(bus.address(15) || ramSelected, "hff".U, 0.U)
  when(bus.write && ramSelected) { ram(ramAddress) := bus.writeData }

  // Loading a new PRG image clears volatile cartridge RAM in parallel.
  // The console reset button does not issue loader writes.
  def load(address: UInt, data: UInt): Unit = {
    rom(address) := data
    when(address < 8192.U) { ram(address(12, 0)) := 0.U }
  }
}

class NromChr(bus: PpuMemoryPort, writable: Bool, vertical: Bool) {
  val chr = Mem(8192, UInt(8.W))
  private val ciram = Mem(2048, UInt(8.W))
  private def nametable(a: UInt): UInt = Cat(Mux(vertical, a(10), a(11)), a(9, 0))
  def read(a: UInt): UInt = Mux(a(13), ciram(nametable(a)), chr(a(12, 0)))
  bus.readData := read(bus.address)
  when(bus.write) {
    when(bus.address(13)) { ciram(nametable(bus.address)) := bus.writeData }
      .elsewhen(writable) { chr(bus.address(12, 0)) := bus.writeData }
  }
  def load(address: UInt, data: UInt): Unit = {
    chr(address(12, 0)) := data
    when(address < 2048.U) { ciram(address(10, 0)) := 0.U }
  }
}

/** NROM-128/256 with reset-time byte loading. Cover all PRG bytes and all
  * 8192 CHR bytes (zeros for CHR-RAM) before releasing reset.
  */
class Nrom(inspector: Boolean = false) extends Module {
  val bus = IO(Flipped(new CartridgeBus))
  val prg32 = IO(Input(Bool()))
  val prgRamMask = IO(Input(UInt(13.W)))
  val chrRam = IO(Input(Bool()))
  val vertical = IO(Input(Bool()))
  val load = IO(Input(Bool()))
  val loadChr = IO(Input(Bool()))
  val loadAddress = IO(Input(UInt(15.W)))
  val loadData = IO(Input(UInt(8.W)))
  val inspectAddress = if (inspector) Some(IO(Input(UInt(14.W)))) else None
  val inspectData = if (inspector) Some(IO(Output(UInt(8.W)))) else None

  val prg = new NromPrg(bus.cartridge, prg32, prgRamMask)
  val chr = new NromChr(bus.ppuMemory, chrRam && !reset.asBool, vertical)
  bus.cartridgeIrq := prg.irq
  when(load && reset.asBool) {
    when(loadChr) { chr.load(loadAddress, loadData) }
      .otherwise { prg.load(loadAddress, loadData) }
  }
  if (inspector) inspectData.get := chr.read(inspectAddress.get)
}
