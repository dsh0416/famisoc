package famisoc.cart

import chisel3._
import chisel3.util.{Cat, MuxLookup, RegEnable, is, switch}
import famisoc.bus.DevicePort
import famisoc.ppu.PpuMemoryPort

/** Fixed while running. Masks are the last connected bank number for each
  * power-of-two ROM. PRG RAM uses a byte mask, or zero for an absent chip.
  */
class MapperConfig extends Bundle {
  val mapper = UInt(3.W)
  val prgMask = UInt(6.W)     // 8 KiB
  val chrMask = UInt(8.W)     // 1 KiB
  val prgRamMask = UInt(13.W)
  val chrRam = Bool()
  val vertical = Bool()
  val fourScreen = Bool()
  val busConflicts = Bool()
}

private[cart] object Mirroring {
  val horizontal = 0.U(3.W)
  val vertical = 1.U(3.W)
  val lower = 2.U(3.W)
  val upper = 3.U(3.W)
  val four = 4.U(3.W)
}

private[cart] class Mmc1(bus: DevicePort, config: MapperConfig, ppuA12: Bool, cpuEnable: Bool) {
  private val a = bus.address
  private val data = bus.writeData
  private val shift = RegInit(16.U(5.W))
  private val control = RegInit(12.U(5.W))
  private val chr0 = RegInit(0.U(5.W))
  private val chr1 = RegInit(0.U(5.W))
  private val prg = RegInit(0.U(5.W))

  // Only D0 is filtered on consecutive CPU writes. A D7 reset must work
  // even on the second write of a read-modify-write instruction.
  private val previousWrite = RegEnable(bus.write, false.B, cpuEnable)
  when(config.mapper === 1.U && bus.write && a(15)) {
    when(data(7)) {
      shift := 16.U
      control := control | 12.U
    }.elsewhen(!previousWrite) {
      val next = Cat(data(0), shift(4, 1))
      // The sentinel reaches bit 0 just before the fifth write.
      when(shift(0)) {
        shift := 16.U
        switch(a(14, 13)) {
          is(0.U) { control := next }
          is(1.U) { chr0 := next }
          is(2.U) { chr1 := next }
          is(3.U) { prg := next }
        }
      }.otherwise { shift := next }
    }
  }

  // On SUROM CHR A16 selects a 256 KiB PRG region, including the fixed
  // bank. SNROM uses this same line as a second RAM chip disable.
  private val chrA16 = Mux(control(4) && ppuA12, chr1(4), chr0(4))
  val ramEnabled = !prg(4) && !(config.chrRam && !config.prgMask(5) && chrA16)
  private val bank = MuxLookup(control(3, 2), Cat(prg(3, 1), a(14)))(Seq(
    2.U -> Mux(a(14), prg(3, 0), 0.U),
    3.U -> Mux(a(14), 15.U, prg(3, 0))))
  val prgBank = Cat(chrA16, bank, a(13))
  def chrBank(slot: Int): UInt = Mux(control(4),
    Cat(if (slot < 4) chr0 else chr1, (slot & 3).U(2.W)),
    Cat(chr0(4, 1), slot.U(3.W)))
  val mirroring = VecInit(Seq(Mirroring.lower, Mirroring.upper,
    Mirroring.vertical, Mirroring.horizontal))(control(1, 0))
}

private[cart] class Mmc3(bus: DevicePort, config: MapperConfig, ppuA12: Bool,
                         cpuEnable: Bool, ppuEnable: Bool) {
  private val enabled = config.mapper === 4.U
  private val a = bus.address
  private val data = bus.writeData
  private val select = RegInit(0.U(8.W))
  private val banks = RegInit(VecInit(Seq(0, 2, 4, 5, 6, 7, 0, 1).map(_.U(8.W))))
  val vertical = RegInit(config.vertical)
  val ramEnabled = RegInit(true.B)
  val ramProtected = RegInit(false.B)

  private val latch = RegInit(0.U(8.W))
  private val counter = RegInit(0.U(8.W))
  private val reload = RegInit(false.B)
  private val armed = RegInit(false.B)
  // The counter changes on the address phase. Drive the IRQ pin on the
  // following PPU data phase, while an $E000 acknowledge releases it at once.
  private val pending = RegInit(false.B)
  val irq = pending && RegEnable(pending, false.B, ppuEnable)

  // MMC3B counts A12 rises after three falling M2 edges with A12 low.
  // Watch the PPU address pins even when neither /RD nor /WR is asserted.
  private val lowM2 = RegInit(0.U(2.W))
  when(enabled && ppuEnable && ppuA12) {
    lowM2 := 0.U
    when(lowM2.andR) {
      val next = Mux(reload || counter === 0.U, latch, counter - 1.U)
      counter := next
      reload := false.B
      when(armed && next === 0.U) { pending := true.B }
    }
  }.elsewhen(enabled && cpuEnable && !ppuA12 && !lowM2.andR) {
    lowM2 := lowM2 + 1.U
  }

  when(enabled && bus.write && a(15)) {
    switch(Cat(a(14, 13), a(0))) {
      is(0.U) { select := data }
      is(1.U) { banks(select(2, 0)) := data }
      is(2.U) { vertical := !data(0) }
      is(3.U) { ramEnabled := data(7); ramProtected := data(6) }
      is(4.U) { latch := data }
      is(5.U) { reload := true.B }
      is(6.U) { armed := false.B; pending := false.B }
      is(7.U) { armed := true.B }
    }
  }

  // Bit 6 swaps the $8000 and $c000 windows. Bit 7 exchanges the two
  // 4 KiB halves of CHR, keeping the two 2 KiB pairs even-aligned.
  val prgBank = Mux(a(13),
    Mux(a(14), 63.U, banks(7)(5, 0)),
    Mux(a(14) ^ select(6), 62.U, banks(6)(5, 0)))
  def chrBank(slot: Int): UInt = {
    val pair = Cat(banks((slot & 3) / 2)(7, 1), (slot & 1).U(1.W))
    val single = banks(2 + (slot & 3))
    Mux(select(7) ^ (slot >= 4).B, single, pair)
  }
}

/** CPU side and shared mapper registers. Split simulators pass eight packed
  * 1 KiB CHR bank numbers (slot zero in the low byte) and the nametable
  * wiring to the PPU. The hardware and native models share all banking logic.
  */
class MapperPrg(bus: DevicePort, config: MapperConfig, ppuA12: Bool,
                cpuEnable: Bool, ppuEnable: Bool) {
  val rom = Mem(512 * 1024, UInt(8.W))
  val ram = Mem(8192, UInt(8.W))
  private val a = bus.address
  private val mapper = config.mapper
  private val mmc1 = new Mmc1(bus, config, ppuA12, cpuEnable)
  private val mmc3 = new Mmc3(bus, config, ppuA12, cpuEnable, ppuEnable)
  private val latch = RegInit(0.U(5.W))

  private val prgBank = MuxLookup(mapper, a(14, 13))(Seq(
    1.U -> mmc1.prgBank,
    2.U -> Cat(Mux(a(14), 31.U, latch), a(13)),
    4.U -> mmc3.prgBank,
    7.U -> Cat(latch(2, 0), a(14, 13))))
  private val romData = rom(Cat(prgBank & config.prgMask, a(12, 0)))
  when(bus.write && a(15) && (mapper === 2.U || mapper === 3.U || mapper === 7.U)) {
    // Bus conflicts use the byte driven by the old mapping.
    latch := Mux(config.busConflicts, bus.writeData & romData, bus.writeData)(4, 0)
  }

  private val ramAddress = a(12, 0) & config.prgRamMask
  private val ramSelected = a(15, 13) === 3.U && config.prgRamMask.orR &&
    MuxLookup(mapper, true.B)(Seq(1.U -> mmc1.ramEnabled, 4.U -> mmc3.ramEnabled))
  bus.readData := Mux(ramSelected, ram(ramAddress), romData)
  bus.readMask := Mux(a(15) || ramSelected, "hff".U, 0.U)
  when(bus.write && ramSelected && !(mapper === 4.U && mmc3.ramProtected)) {
    ram(ramAddress) := bus.writeData
  }
  val irq = mapper === 4.U && mmc3.irq

  val chrBanks = VecInit((0 until 8).map { slot =>
    MuxLookup(mapper, slot.U(8.W))(Seq(
      1.U -> mmc1.chrBank(slot),
      3.U -> Cat(latch, slot.U(3.W)),
      4.U -> mmc3.chrBank(slot))) & config.chrMask
  }).asUInt
  val mirroring = Mux(config.fourScreen, Mirroring.four,
    MuxLookup(mapper, config.vertical.asUInt)(Seq(
      1.U -> mmc1.mirroring,
      4.U -> mmc3.vertical.asUInt,
      7.U -> Mux(latch(4), Mirroring.upper, Mirroring.lower))))

  def load(address: UInt, data: UInt): Unit = {
    rom(address) := data
    when(address < 8192.U) { ram(address(12, 0)) := 0.U }
  }
}

class MapperChr(bus: PpuMemoryPort, writable: Bool, chrBanks: UInt, mirroring: UInt) {
  val chr = Mem(256 * 1024, UInt(8.W))
  val ciram = Mem(4096, UInt(8.W))
  private val banks = chrBanks.asTypeOf(Vec(8, UInt(8.W)))
  private def pattern(a: UInt): UInt = Cat(banks(a(12, 10)), a(9, 0))
  private def nametable(a: UInt): UInt = {
    val page = MuxLookup(mirroring, a(11).asUInt)(Seq(
      Mirroring.vertical -> a(10).asUInt,
      Mirroring.lower -> 0.U,
      Mirroring.upper -> 1.U,
      Mirroring.four -> a(11, 10)))
    Cat(page, a(9, 0))
  }
  def read(a: UInt): UInt = Mux(a(13), ciram(nametable(a)), chr(pattern(a)))
  bus.readData := read(bus.address)
  when(bus.write) {
    when(bus.address(13)) { ciram(nametable(bus.address)) := bus.writeData }
      .elsewhen(writable) { chr(pattern(bus.address)) := bus.writeData }
  }
  def load(address: UInt, data: UInt): Unit = {
    chr(address(17, 0)) := data
    when(address < 4096.U) { ciram(address(11, 0)) := 0.U }
  }
}

/** Loader and cartridge bus for NROM, MMC1, UxROM, CNROM, MMC3B and AxROM.
  * Use cold reset for this module. The console reset button leaves the
  * mapper powered. Load at least 8 KiB of CHR bytes (zero for CHR RAM).
  */
class MapperCartridge(inspector: Boolean = false) extends Module {
  val bus = IO(Flipped(new CartridgeBus))
  val config = IO(Input(new MapperConfig))
  val load = IO(Input(Bool()))
  val loadChr = IO(Input(Bool()))
  val loadAddress = IO(Input(UInt(19.W)))
  val loadData = IO(Input(UInt(8.W)))
  val inspectAddress = if (inspector) Some(IO(Input(UInt(14.W)))) else None
  val inspectData = if (inspector) Some(IO(Output(UInt(8.W)))) else None

  val prg = new MapperPrg(bus.cartridge, config, bus.ppuMemory.address(12),
    bus.cpuEnable, bus.ppuEnable)
  val chr = new MapperChr(bus.ppuMemory, config.chrRam && !reset.asBool, prg.chrBanks, prg.mirroring)
  bus.cartridgeIrq := prg.irq
  when(load && reset.asBool) {
    when(loadChr) { chr.load(loadAddress, loadData) }
      .otherwise { prg.load(loadAddress, loadData) }
  }
  if (inspector) inspectData.get := chr.read(inspectAddress.get)
}
