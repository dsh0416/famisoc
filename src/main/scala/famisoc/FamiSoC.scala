package famisoc

import chisel3._
import famisoc.apu._
import famisoc.bus._
import famisoc.cpu._

/** The CPU polls the preceding phi2 sample of the external IRQ pin.
  * Sample even during DMA. The internal APU already supplies a synchronous IRQ.
  */
object CartridgeIrq {
  def sample(pin: Bool, cpuEnable: Bool): Bool = chisel3.util.RegEnable(pin, false.B, cpuEnable)
}

/** Externally-driven subsystem retained for focused bus/APU tests and trace playback. */
class BusSoC extends Module {
  val io = IO(new Bundle {
    val cpu = new CpuPort
    val ppu = new DevicePort; val controllers = new DevicePort; val cartridge = new DevicePort
    val cpuEnable = Output(Bool()); val ppuEnable = Output(Bool()); val apuEnable = Output(Bool())
    val oamDmaWrite = Output(Bool()); val oamDmaPage = Output(UInt(8.W)); val openBus = Output(UInt(8.W))
    val irq = Output(Bool()); val debug = Output(new ApuDebug)
    val mixed = Output(UInt(16.W)); val pcmValid = Output(Bool()); val pcm = Output(SInt(16.W))
    val dma = new DmcMemoryPort
  })
  val timing = Module(new NtscTiming); val bus = Module(new CpuBus); val audio = Module(new ApuAudio)
  io.cpuEnable := timing.io.cpuEnable; io.ppuEnable := timing.io.ppuEnable; io.apuEnable := timing.io.apuEnable
  bus.io.cpuEnable := timing.io.cpuEnable; bus.io.cpuPrepare := timing.io.cpuPrepare; bus.io.cpu <> io.cpu
  bus.io.ppu <> io.ppu; bus.io.controllers <> io.controllers; bus.io.cartridge <> io.cartridge
  bus.io.apu <> audio.io.bus; audio.io.cpuEnable := timing.io.apuEnable
  io.dma <> audio.io.dma
  io.oamDmaWrite := bus.io.oamDmaWrite; io.oamDmaPage := bus.io.oamDmaPage; io.openBus := bus.io.openBus
  io.irq := audio.io.irq; io.debug := audio.io.debug; io.mixed := audio.io.mixed
  io.pcmValid := audio.io.pcmValid; io.pcm := audio.io.pcm
}

/** Complete non-PPU portion of an NTSC Famicom SoC: 2A03 CPU, OAM DMA,
  * address bus, internal RAM, APU, and audio output.
  */
class FamiSoC extends Module {
  val io = IO(new Bundle {
    val power = Input(new PowerOn)
    val nmi = Input(Bool())
    val cartridgeIrq = Input(Bool())
    val ppu = new DevicePort; val controllers = new DevicePort; val cartridge = new DevicePort
    val cpuEnable = Output(Bool()); val ppuEnable = Output(Bool()); val apuEnable = Output(Bool())
    val putCycle = Output(Bool())
    val dmaActive = Output(Bool()); val openBus = Output(UInt(8.W)); val irq = Output(Bool())
    val cpuDebug = Output(new CpuDebug); val apuDebug = Output(new ApuDebug)
    val mixed = Output(UInt(16.W)); val pcmValid = Output(Bool()); val pcm = Output(SInt(16.W))
  })

  val timing = Module(new NtscTiming(configurable = true))
  timing.io.power.get := io.power
  val cpu = Module(new Cpu6502(configurable = true))
  cpu.power.get := io.power
  cpu.sampleNmi.get := timing.io.ppuEnable
  val dma = Module(new CpuDma)
  val bus = Module(new CpuBus(dmaDecoder = true))
  bus.power.get := io.power
  val audio = Module(new ApuAudio(configurable = true))
  audio.power.get := io.power
  val cycleOdd = audio.io.debug.cpuPhase
  io.putCycle := cycleOdd

  bus.io.cpuEnable := timing.io.cpuEnable
  bus.io.cpuPrepare := timing.io.cpuPrepare
  dma.io.cpu <> cpu.io.bus; bus.io.cpu <> dma.io.bus
  cpu.io.dmaHalt := dma.io.active
  bus.io.rawCpuAddress.get := cpu.io.bus.address
  dma.io.oamReadData := bus.io.dmaReadData
  dma.io.dmc <> audio.io.dma
  dma.io.cpuEnable := timing.io.cpuEnable; dma.io.putCycle := cycleOdd
  dma.io.oamStart := bus.io.oamDmaWrite; dma.io.oamPage := bus.io.oamDmaPage

  val irq = audio.io.irq || io.cartridgeIrq
  cpu.io.irq := audio.io.irq || CartridgeIrq.sample(io.cartridgeIrq, timing.io.cpuEnable)
  cpu.io.nmi := io.nmi
  bus.io.apu <> audio.io.bus
  bus.io.ppu <> io.ppu; bus.io.controllers <> io.controllers; bus.io.cartridge <> io.cartridge
  audio.io.cpuEnable := timing.io.apuEnable

  io.cpuEnable := timing.io.cpuEnable; io.ppuEnable := timing.io.ppuEnable; io.apuEnable := timing.io.apuEnable
  io.dmaActive := dma.io.active; io.openBus := bus.io.openBus; io.irq := irq
  io.cpuDebug := cpu.io.debug; io.apuDebug := audio.io.debug
  io.mixed := audio.io.mixed; io.pcmValid := audio.io.pcmValid; io.pcm := audio.io.pcm
}
