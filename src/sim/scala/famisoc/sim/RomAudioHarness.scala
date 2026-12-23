package famisoc.sim

import chisel3._
import chisel3.util._
import chisel3.util.experimental.loadMemoryFromFileInline
import famisoc.FamiSoC
import famisoc.bus.DevicePort
import famisoc.cart.NromPrg
import java.nio.file.Path

/** NOT a PPU implementation. Only the frame clock, $2000 NMI enable,
  * $2002 read-to-clear and PPU I/O latch needed for pre-PPU audio bring-up.
  * No VRAM/OAM, $2007 reads, sprite hit, rendering, race quirks or odd-frame skip.
  */
class AudioPpuStub extends Module {
  val io = IO(new Bundle {
    val bus = Flipped(new DevicePort)
    val enable = Input(Bool())
    val nmi = Output(Bool())
    val frames = Output(UInt(32.W))
  })
  val dot = RegInit(0.U(9.W)); val line = RegInit(0.U(9.W))
  val frames = RegInit(0.U(32.W))
  val blank = RegInit(false.B); val control = RegInit(0.U(8.W))
  val latch = RegInit(0.U(8.W))
  when(io.enable) {
    when(dot === 340.U) {
      dot := 0.U
      when(line === 261.U) { line := 0.U; frames := frames + 1.U }
        .otherwise { line := line + 1.U }
    }.otherwise { dot := dot + 1.U }
    when(line === 241.U && dot === 1.U) { blank := true.B }
    when(line === 261.U && dot === 1.U) { blank := false.B }
  }
  val status = Cat(blank, 0.U(2.W), latch(4, 0))
  io.bus.readData := Mux(io.bus.address(2, 0) === 2.U, status, latch)
  io.bus.readMask := "hff".U
  when(io.bus.write) {
    latch := io.bus.writeData
    when(io.bus.address(2, 0) === 0.U) { control := io.bus.writeData }
  }
  when(io.bus.read && io.bus.address(2, 0) === 2.U) { blank := false.B; latch := status }
  io.nmi := blank && control(7)
  io.frames := frames
}

class AudioObservedSoC extends FamiSoC {
  val apuWrite = IO(Output(Bool()))
  val apuAddress = IO(Output(UInt(16.W)))
  val apuData = IO(Output(UInt(8.W)))
  apuWrite := bus.io.apu.write
  apuAddress := bus.io.apu.address
  apuData := bus.io.apu.writeData
}

/** ROM and bounded capture rings execute inside Verilator, not via per-cycle IPC. */
class RomAudioHarness(rom: CartridgeImage, hexDirectory: Path) extends Module {
  require(rom.mapper == 0)
  val pcmAddress = IO(Input(UInt(12.W)))
  val pcmData = IO(Output(UInt(512.W)))
  val pcmCount = IO(Output(UInt(32.W)))
  val eventAddress = IO(Input(UInt(12.W)))
  val eventData = IO(Output(UInt(80.W)))
  val eventCount = IO(Output(UInt(32.W)))
  val pc = IO(Output(UInt(16.W)))
  val jammed = IO(Output(Bool()))
  val frames = IO(Output(UInt(32.W)))
  val nmis = IO(Output(UInt(32.W)))
  val soc = Module(new AudioObservedSoC)
  soc.io.power := famisoc.PowerOn.defaults
  val ppu = Module(new AudioPpuStub)
  ppu.io.bus <> soc.io.ppu
  ppu.io.enable := soc.io.ppuEnable
  soc.io.nmi := ppu.io.nmi
  // No buttons attached. Reads after eight shifts return 1, like a standard pad.
  val controllers = Module(new famisoc.bus.ControllerPorts)
  val putCycle = RegInit(false.B)
  when(soc.io.cpuEnable) { putCycle := !putCycle }
  controllers.io.nesMode := false.B
  controllers.io.bus <> soc.io.controllers
  controllers.io.cpuEnable := soc.io.cpuEnable; controllers.io.putCycle := putCycle
  controllers.io.buttons := VecInit(0.U(8.W), 0.U(8.W))
  val prg = new NromPrg(soc.io.cartridge, (rom.prg.length == 32768).B, (rom.prgRamSize - 1).max(0).U, rom.prg.length)
  loadMemoryFromFileInline(prg.rom, rom.writePrgHex(hexDirectory))
  if (rom.prgRamSize > 0) loadMemoryFromFileInline(prg.ram, rom.writeRamHex(hexDirectory))
  soc.io.cartridgeIrq := prg.irq
  val pcm = Mem(4096, UInt(16.W)); val count = RegInit(0.U(32.W))
  when(soc.io.pcmValid) { pcm(count(11, 0)) := soc.io.pcm.asUInt; count := count + 1.U }
  pcmCount := count
  pcmData := VecInit((0 until 32).map(i => pcm((pcmAddress + i.U)(11, 0)))).asUInt
  val cycles = RegInit(0.U(64.W)); cycles := cycles + 1.U
  val events = Mem(4096, UInt(80.W)); val writes = RegInit(0.U(32.W))
  when(soc.apuWrite) {
    events(writes(11, 0)) := Cat(cycles, soc.apuAddress(7, 0), soc.apuData)
    writes := writes + 1.U
  }
  eventCount := writes; eventData := events(eventAddress)
  val nmiCount = RegInit(0.U(32.W))
  when(ppu.io.nmi && !RegNext(ppu.io.nmi, false.B)) { nmiCount := nmiCount + 1.U }
  nmis := nmiCount; frames := ppu.io.frames
  pc := soc.io.cpuDebug.pc; jammed := soc.io.cpuDebug.jammed
}
