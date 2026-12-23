package famisoc.sim

import chisel3._
import chisel3.util._
import famisoc.apu.{ApuCore, NonlinearMixer}
import famisoc.cart.{MapperChr, MapperConfig, MapperPrg}
import famisoc.cpu.{Cpu6502, CpuDma}
import famisoc.ppu.PpuCore

/** Shared native loading and save port. Mapper registers see cartridge
  * power, not the console reset button. No game clock is spent on restores. */
abstract class NativeCartTop extends Module {
  val config = IO(Input(new MapperConfig))
  val power = IO(Input(new famisoc.PowerOn))
  val load = IO(Input(Bool()))
  val loadAddress = IO(Input(UInt(19.W)))
  val loadData = IO(Input(UInt(8.W)))
  val saveWrite = IO(Input(Bool()))
  val saveData = IO(Output(UInt(8.W)))
  val mirroring = IO(Output(UInt(3.W)))

  def connectPrg(bus: famisoc.bus.DevicePort, a12: Bool, cpuEnable: Bool, loading: Bool): MapperPrg = {
    val prg = withReset(reset.asBool && !power.softReset) {
      new MapperPrg(bus, config, a12, cpuEnable, !(reset.asBool && power.resetPpu))
    }
    mirroring := prg.mirroring
    saveData := prg.ram(loadAddress(12, 0))
    when(reset.asBool && !power.softReset) {
      when(loading) { prg.load(loadAddress, loadData) }
      when(saveWrite) { prg.ram(loadAddress(12, 0)) := loadData }
    }
    prg
  }
}

/** Native interactive model. ROM initialization is performed while reset is held.
  * No debug capture RAM or filesystem operations are included in this top. */
class NativeConsole extends NativeCartTop {
  val loadChr = IO(Input(Bool()))
  val buttons1 = IO(Input(UInt(8.W)))
  val buttons2 = IO(Input(UInt(8.W)))
  val pixelValid = IO(Output(Bool()))
  val pixelX = IO(Output(UInt(8.W)))
  val pixelY = IO(Output(UInt(8.W)))
  val pixel = IO(Output(UInt(9.W)))
  val frameStart = IO(Output(Bool()))
  val frameEnd = IO(Output(Bool()))
  val sampleValid = IO(Output(Bool()))
  val sampleRecord = IO(Output(UInt(32.W)))
  val pc = IO(Output(UInt(16.W)))
  val cpuState = IO(Output(UInt(48.W)))
  val inspectAddress = IO(Input(UInt(14.W)))
  val inspectData = IO(Output(UInt(8.W)))
  val inspectCpuAddress = IO(Input(UInt(11.W)))
  val inspectCpuData = IO(Output(UInt(8.W)))
  val ppuState = IO(Output(UInt(64.W)))
  val jammed = IO(Output(Bool()))
  val frames = IO(Output(UInt(32.W)))
  val nmis = IO(Output(UInt(32.W)))
  val cpuCycles = IO(Output(UInt(64.W)))
  val apuWrite = IO(Output(Bool()))
  val apuAddress = IO(Output(UInt(16.W)))
  val apuData = IO(Output(UInt(8.W)))
  // One simulation clock is one PPU dot; CPU/APU advance every third dot.
  val (first, prepare, cpuEnable) = famisoc.CpuPhase(true.B, reset.asBool, power.dotOffset, power.lateStrobe)
  val cpu = Module(new Cpu6502(configurable = true)); val dma = Module(new CpuDma); val bus = Module(new FastCpuBus(inspector = true, dmaDecoder = true))
  bus.io.inspectAddress.get := inspectCpuAddress
  inspectCpuData := bus.io.inspectData.get
  val apu = Module(new ApuCore(configurable = true)); val mixer = Module(new NonlinearMixer)
  val resetPpu = reset.asBool && power.resetPpu
  val ppu = withReset(resetPpu) { Module(new PpuCore(inspector = true)) }
  power.connectPpu(ppu.io.power)
  cpu.power.get := power
  cpu.sampleNmi.get := true.B
  apu.power.get := power
  bus.power.get := power
  val cycleOdd = apu.io.debug.cpuPhase
  bus.io.cpuEnable := cpuEnable
  bus.io.cpuPrepare := prepare
  dma.io.cpu <> cpu.io.bus; bus.io.cpu <> dma.io.bus
  cpu.io.dmaHalt := dma.io.active
  bus.io.rawCpuAddress.get := cpu.io.bus.address
  dma.io.oamReadData := bus.io.dmaReadData
  dma.io.dmc <> apu.io.dma
  dma.io.cpuEnable := cpuEnable; dma.io.putCycle := cycleOdd
  dma.io.oamStart := bus.io.oamDmaWrite; dma.io.oamPage := bus.io.oamDmaPage
  val prg = connectPrg(bus.io.cartridge, ppu.io.memory.address(12), cpuEnable, load && !loadChr)
  cpu.io.irq := apu.io.irq || famisoc.CartridgeIrq.sample(prg.irq, cpuEnable); cpu.io.nmi := ppu.io.nmi
  bus.io.apu <> apu.io.bus; apu.io.cpuEnable := cpuEnable
  ppu.io.cpu <> bus.io.ppu; ppu.io.enable := !resetPpu

  val controllers = Module(new famisoc.bus.ControllerPorts)
  controllers.io.nesMode := power.nesMode
  controllers.io.bus <> bus.io.controllers
  controllers.io.cpuEnable := cpuEnable; controllers.io.putCycle := cycleOdd
  controllers.io.buttons := VecInit(buttons1, buttons2)
  val chr = new MapperChr(ppu.io.memory, config.chrRam && !reset.asBool, prg.chrBanks, prg.mirroring)
  when(load && loadChr && reset.asBool) { chr.load(loadAddress, loadData) }
  // Read-only asynchronous inspection: no CPU/PPU bus transactions or clocks.
  ppu.io.inspectAddress.get := Mux(inspectAddress(1, 0) === 0.U, Cat(0.U(1.W), inspectAddress(3, 0)), inspectAddress(4, 0))
  inspectData := Mux(inspectAddress < "h3f00".U, chr.read(inspectAddress), ppu.io.inspectData.get)
  ppuState := Cat(ppu.io.debug.status, ppu.io.debug.mask, ppu.io.debug.control,
    ppu.io.debug.vramAddress, ppu.io.debug.dot, ppu.io.debug.scanline)
  pixelValid := ppu.io.pixel.valid && !reset.asBool
  pixelX := ppu.io.pixel.x; pixelY := ppu.io.pixel.y
  pixel := Cat(ppu.io.pixel.emphasis, ppu.io.pixel.color)
  frameStart := ppu.io.pixel.frameStart; frameEnd := ppu.io.pixel.frameEnd
  val completedFrames = withReset(resetPpu) { RegInit(0.U(32.W)) }
  when(ppu.io.pixel.frameEnd) { completedFrames := completedFrames + 1.U }
  frames := completedFrames
  val nmiCount = withReset(resetPpu) { RegInit(0.U(32.W)) }
  when(ppu.io.nmi && !withReset(resetPpu) { RegNext(ppu.io.nmi, false.B) }) { nmiCount := nmiCount + 1.U }
  nmis := nmiCount
  val cycles = RegInit(0.U(64.W)); when(cpuEnable) { cycles := cycles + 1.U }
  cpuCycles := cycles; pc := cpu.io.debug.pc; jammed := cpu.io.debug.jammed
  cpuState := Cat(cpu.io.debug.opcode, cpu.io.debug.status, cpu.io.debug.sp, cpu.io.debug.y, cpu.io.debug.x, cpu.io.debug.a)
  apuWrite := apu.io.bus.write; apuAddress := apu.io.bus.address; apuData := apu.io.bus.writeData
  mixer.io.pulse1 := apu.io.debug.pulse1; mixer.io.pulse2 := apu.io.debug.pulse2
  mixer.io.triangle := apu.io.debug.triangle; mixer.io.noise := apu.io.debug.noise; mixer.io.dmc := apu.io.debug.dmc
  val ratePhase = RegInit(0.U(14.W)); val levelSum = RegInit(0.U(22.W)); val levelCount = RegInit(0.U(6.W))
  val nextRate = ratePhase + 352.U; val nextSum = levelSum + mixer.io.level; val nextCount = levelCount + 1.U
  sampleValid := cpuEnable && nextRate >= 13125.U
  sampleRecord := Cat(nextCount, 0.U(4.W), nextSum)
  when(cpuEnable) {
    when(nextRate >= 13125.U) { ratePhase := nextRate - 13125.U; levelSum := 0.U; levelCount := 0.U }
      .otherwise { ratePhase := nextRate; levelSum := nextSum; levelCount := nextCount }
  }
}

class NativeSmoke extends Module {
  val value = IO(Output(UInt(8.W)))
  val counter = RegInit(0.U(8.W)); counter := counter + 1.U; value := counter
}

object GenerateNative extends App {
  _root_.circt.stage.ChiselStage.emitSystemVerilogFile(new NativeSmoke,
    args = Array("--target-dir", args.headOption.getOrElse("generated/native") + "/smoke"),
    firtoolOpts = Array("-disable-all-randomization", "-strip-debug-info"))
  _root_.circt.stage.ChiselStage.emitSystemVerilogFile(new NativeConsole,
    args = Array("--target-dir", args.headOption.getOrElse("generated/native")),
    firtoolOpts = Array("-disable-all-randomization", "-strip-debug-info"))
}
