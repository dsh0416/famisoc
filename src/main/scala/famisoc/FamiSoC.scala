package famisoc

import chisel3._
import famisoc.apu._
import famisoc.bus._

/** CPU-driven bus/RAM/APU subsystem. CPU execution and external devices follow. */
class FamiSoC extends Module {
  val io = IO(new Bundle {
    val cpu = new CpuPort
    val ppu = new DevicePort
    val controllers = new DevicePort
    val cartridge = new DevicePort
    val cpuEnable = Output(Bool())
    val ppuEnable = Output(Bool())
    val apuEnable = Output(Bool())
    val oamDmaWrite = Output(Bool())
    val oamDmaPage = Output(UInt(8.W))
    val openBus = Output(UInt(8.W))
    val irq = Output(Bool())
    val debug = Output(new ApuDebug)
    val mixed = Output(UInt(16.W))
    val pcmValid = Output(Bool())
    val pcm = Output(SInt(16.W))
  })

  val timing = Module(new NtscTiming)
  val bus = Module(new CpuBus)
  val audio = Module(new ApuAudio)
  io.cpuEnable := timing.io.cpuEnable
  io.ppuEnable := timing.io.ppuEnable
  io.apuEnable := timing.io.apuEnable
  bus.io.cpuEnable := timing.io.cpuEnable
  bus.io.cpuPrepare := timing.io.cpuPrepare
  bus.io.cpu <> io.cpu
  bus.io.ppu <> io.ppu
  bus.io.controllers <> io.controllers
  bus.io.cartridge <> io.cartridge
  bus.io.apu <> audio.io.bus
  audio.io.cpuEnable := timing.io.apuEnable
  io.oamDmaWrite := bus.io.oamDmaWrite
  io.oamDmaPage := bus.io.oamDmaPage
  io.openBus := bus.io.openBus
  io.irq := audio.io.irq
  io.debug := audio.io.debug
  io.mixed := audio.io.mixed
  io.pcmValid := audio.io.pcmValid
  io.pcm := audio.io.pcm
}
