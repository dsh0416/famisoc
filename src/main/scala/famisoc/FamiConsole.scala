package famisoc

import chisel3._
import famisoc.apu.ApuDebug
import famisoc.bus.DevicePort
import famisoc.cart.CartridgeBus
import famisoc.cpu.CpuDebug
import famisoc.ppu.{PpuCore, PpuDebug, PpuPixel}

/** CPU/APU SoC with a real 2C02 frontend. Cartridge CPU and PPU address spaces
  * remain external so mapper implementations can observe every access.
  */
class FamiConsole extends Module {
  val io = IO(new CartridgeBus {
    val power = Input(new PowerOn)
    val controllers = new DevicePort
    val putCycle = Output(Bool())
    val apuEnable = Output(Bool())
    val dmaActive = Output(Bool())
    val openBus = Output(UInt(8.W))
    val irq = Output(Bool())
    val cpuDebug = Output(new CpuDebug)
    val apuDebug = Output(new ApuDebug)
    val ppuDebug = Output(new PpuDebug)
    val pixel = Output(new PpuPixel)
    val mixed = Output(UInt(16.W))
    val pcmValid = Output(Bool())
    val pcm = Output(SInt(16.W))
  })

  val soc = Module(new FamiSoC)
  soc.io.power := io.power
  val ppu = withReset(reset.asBool && io.power.resetPpu) { Module(new PpuCore(preload = true)) }
  io.power.connectPpu(ppu.io.power)
  ppu.io.enable := soc.io.ppuEnable
  ppu.io.cpu <> soc.io.ppu
  ppu.io.memory <> io.ppuMemory
  soc.io.nmi := ppu.io.nmi
  soc.io.controllers <> io.controllers
  soc.io.cartridge <> io.cartridge
  soc.io.cartridgeIrq := io.cartridgeIrq

  io.cpuEnable := soc.io.cpuEnable
  io.putCycle := soc.io.putCycle
  io.ppuEnable := soc.io.ppuEnable
  io.apuEnable := soc.io.apuEnable
  io.dmaActive := soc.io.dmaActive
  io.openBus := soc.io.openBus
  io.irq := soc.io.irq
  io.cpuDebug := soc.io.cpuDebug
  io.apuDebug := soc.io.apuDebug
  io.ppuDebug := ppu.io.debug
  io.pixel := ppu.io.pixel
  io.mixed := soc.io.mixed
  io.pcmValid := soc.io.pcmValid
  io.pcm := soc.io.pcm
}
