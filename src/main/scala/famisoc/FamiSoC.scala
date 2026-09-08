package famisoc

import chisel3._
import famisoc.apu._
import famisoc.bus._
import famisoc.cpu._

/** Externally-driven subsystem retained for focused bus/APU tests and trace playback. */
class BusSoC extends Module {
  val io = IO(new Bundle {
    val cpu = new CpuPort
    val ppu = new DevicePort; val controllers = new DevicePort; val cartridge = new DevicePort
    val cpuEnable = Output(Bool()); val ppuEnable = Output(Bool()); val apuEnable = Output(Bool())
    val oamDmaWrite = Output(Bool()); val oamDmaPage = Output(UInt(8.W)); val openBus = Output(UInt(8.W))
    val irq = Output(Bool()); val debug = Output(new ApuDebug)
    val mixed = Output(UInt(16.W)); val pcmValid = Output(Bool()); val pcm = Output(SInt(16.W))
  })
  val timing = Module(new NtscTiming); val bus = Module(new CpuBus); val audio = Module(new ApuAudio)
  io.cpuEnable := timing.io.cpuEnable; io.ppuEnable := timing.io.ppuEnable; io.apuEnable := timing.io.apuEnable
  bus.io.cpuEnable := timing.io.cpuEnable; bus.io.cpuPrepare := timing.io.cpuPrepare; bus.io.cpu <> io.cpu
  bus.io.ppu <> io.ppu; bus.io.controllers <> io.controllers; bus.io.cartridge <> io.cartridge
  bus.io.apu <> audio.io.bus; audio.io.cpuEnable := timing.io.apuEnable
  io.oamDmaWrite := bus.io.oamDmaWrite; io.oamDmaPage := bus.io.oamDmaPage; io.openBus := bus.io.openBus
  io.irq := audio.io.irq; io.debug := audio.io.debug; io.mixed := audio.io.mixed
  io.pcmValid := audio.io.pcmValid; io.pcm := audio.io.pcm
}

/** Complete non-PPU portion of an NTSC Famicom SoC: 2A03 CPU, OAM DMA,
  * address bus, internal RAM, APU, and audio output.
  */
class FamiSoC extends Module {
  val io = IO(new Bundle {
    val nmi = Input(Bool())
    val ppu = new DevicePort; val controllers = new DevicePort; val cartridge = new DevicePort
    val cpuEnable = Output(Bool()); val ppuEnable = Output(Bool()); val apuEnable = Output(Bool())
    val dmaActive = Output(Bool()); val openBus = Output(UInt(8.W)); val irq = Output(Bool())
    val cpuDebug = Output(new CpuDebug); val apuDebug = Output(new ApuDebug)
    val mixed = Output(UInt(16.W)); val pcmValid = Output(Bool()); val pcm = Output(SInt(16.W))
  })

  val timing = Module(new NtscTiming)
  val cpu = Module(new Cpu6502)
  val dma = Module(new OamDma)
  val bus = Module(new CpuBus)
  val audio = Module(new ApuAudio)
  val cycleOdd = RegInit(false.B)
  when(timing.io.cpuEnable) { cycleOdd := !cycleOdd }

  bus.io.cpuEnable := timing.io.cpuEnable
  bus.io.cpuPrepare := timing.io.cpuPrepare
  val dmaOwnsBus = dma.io.active
  bus.io.cpu.valid := Mux(dmaOwnsBus, dma.io.bus.valid, cpu.io.bus.valid)
  bus.io.cpu.write := Mux(dmaOwnsBus, dma.io.bus.write, cpu.io.bus.write)
  bus.io.cpu.address := Mux(dmaOwnsBus, dma.io.bus.address, cpu.io.bus.address)
  bus.io.cpu.writeData := Mux(dmaOwnsBus, dma.io.bus.writeData, cpu.io.bus.writeData)
  cpu.io.bus.readData := bus.io.cpu.readData
  cpu.io.bus.prepare := bus.io.cpu.prepare && !dmaOwnsBus
  cpu.io.bus.accept := bus.io.cpu.accept && !dmaOwnsBus
  dma.io.bus.readData := bus.io.cpu.readData
  dma.io.bus.prepare := bus.io.cpu.prepare && dmaOwnsBus
  dma.io.bus.accept := bus.io.cpu.accept && dmaOwnsBus
  dma.io.start := bus.io.oamDmaWrite
  dma.io.page := bus.io.oamDmaPage
  dma.io.cpuCycleOdd := cycleOdd
  dma.io.haltAddress := cpu.io.bus.address

  cpu.io.irq := audio.io.irq; cpu.io.nmi := io.nmi
  bus.io.apu <> audio.io.bus
  bus.io.ppu <> io.ppu; bus.io.controllers <> io.controllers; bus.io.cartridge <> io.cartridge
  audio.io.cpuEnable := timing.io.apuEnable

  io.cpuEnable := timing.io.cpuEnable; io.ppuEnable := timing.io.ppuEnable; io.apuEnable := timing.io.apuEnable
  io.dmaActive := dma.io.active; io.openBus := bus.io.openBus; io.irq := audio.io.irq
  io.cpuDebug := cpu.io.debug; io.apuDebug := audio.io.debug
  io.mixed := audio.io.mixed; io.pcmValid := audio.io.pcmValid; io.pcm := audio.io.pcm
}
