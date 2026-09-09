package famisoc.sim

import chisel3._
import chisel3.util._
import famisoc.apu.{ApuCore, NonlinearMixer}
import famisoc.cpu.{Cpu6502, OamDma}
import famisoc.ppu.PpuCore

/** Native interactive model. ROM initialization is performed while reset is held.
  * No debug capture RAM or filesystem operations are included in this top. */
class NativeConsole extends Module {
  val load = IO(Input(Bool()))
  val loadChr = IO(Input(Bool()))
  val loadAddress = IO(Input(UInt(15.W)))
  val loadData = IO(Input(UInt(8.W)))
  val prg32 = IO(Input(Bool()))
  val vertical = IO(Input(Bool()))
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
  val ppuState = IO(Output(UInt(64.W)))
  val jammed = IO(Output(Bool()))
  val frames = IO(Output(UInt(32.W)))
  val nmis = IO(Output(UInt(32.W)))
  val cpuCycles = IO(Output(UInt(64.W)))
  val apuWrite = IO(Output(Bool()))
  val apuAddress = IO(Output(UInt(16.W)))
  val apuData = IO(Output(UInt(8.W)))
  // One simulation clock is one PPU dot; CPU/APU advance every third dot.
  val cpuPhase = RegInit(0.U(2.W))
  cpuPhase := Mux(cpuPhase === 2.U, 0.U, cpuPhase + 1.U)
  val cpuEnable = cpuPhase === 2.U && !reset.asBool
  val cpu = Module(new Cpu6502); val dma = Module(new OamDma); val bus = Module(new FastCpuBus)
  val apu = Module(new ApuCore); val mixer = Module(new NonlinearMixer); val ppu = Module(new PpuCore(inspector = true))
  val cycleOdd = RegInit(false.B)
  when(cpuEnable) { cycleOdd := !cycleOdd }
  val dmaOwnsBus = dma.io.active
  bus.io.cpuEnable := cpuEnable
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
  dma.io.start := bus.io.oamDmaWrite; dma.io.page := bus.io.oamDmaPage
  dma.io.cpuCycleOdd := cycleOdd; dma.io.haltAddress := cpu.io.bus.address
  cpu.io.irq := apu.io.irq; cpu.io.nmi := ppu.io.nmi
  bus.io.apu <> apu.io.bus; apu.io.cpuEnable := cpuEnable
  ppu.io.cpu <> bus.io.ppu; ppu.io.enable := !reset.asBool

  val strobe = RegInit(false.B); val padIndex = RegInit(VecInit(Seq.fill(2)(0.U(4.W))))
  val padLatch = RegInit(VecInit(Seq.fill(2)(0.U(8.W))))
  val livePads = VecInit(buttons1, buttons2)
  val selectedPad = bus.io.controllers.address(0)
  when(strobe || (bus.io.controllers.write && bus.io.controllers.writeData(0))) {
    padLatch := livePads
  }
  when(bus.io.controllers.write) { strobe := bus.io.controllers.writeData(0); padIndex.foreach(_ := 0.U) }
  when(bus.io.controllers.read && !strobe && padIndex(selectedPad) < 8.U) { padIndex(selectedPad) := padIndex(selectedPad) + 1.U }
  bus.io.controllers.readData := Mux(strobe, livePads(selectedPad)(0),
    Mux(padIndex(selectedPad) === 8.U, true.B, padLatch(selectedPad)(padIndex(selectedPad)(2, 0))))
  bus.io.controllers.readMask := "h1f".U
  val rom = Mem(32768, UInt(8.W))
  bus.io.cartridge.readData := rom(Mux(prg32, bus.io.cartridge.address(14, 0), Cat(0.U(1.W), bus.io.cartridge.address(13, 0))))
  bus.io.cartridge.readMask := Mux(bus.io.cartridge.address >= "h8000".U, "hff".U, 0.U)

  val chr = Mem(8192, UInt(8.W))
  val ciram = Mem(2048, UInt(8.W))
  val ppuAddress = ppu.io.memory.address
  val ciramA10 = Mux(vertical, ppuAddress(10), ppuAddress(11))
  val ciramAddress = Cat(ciramA10, ppuAddress(9, 0))
  val inspectCiram = Cat(Mux(vertical, inspectAddress(10), inspectAddress(11)), inspectAddress(9, 0))
  // Read-only asynchronous inspection: no CPU/PPU bus transactions or clocks.
  ppu.io.inspectAddress.get := Mux(inspectAddress(1, 0) === 0.U, Cat(0.U(1.W), inspectAddress(3, 0)), inspectAddress(4, 0))
  inspectData := Mux(inspectAddress < "h2000".U, chr(inspectAddress(12, 0)),
    Mux(inspectAddress < "h3f00".U, ciram(inspectCiram), ppu.io.inspectData.get))
  ppuState := Cat(ppu.io.debug.status, ppu.io.debug.mask, ppu.io.debug.control,
    ppu.io.debug.vramAddress, ppu.io.debug.dot, ppu.io.debug.scanline)
  ppu.io.memory.readData := Mux(ppuAddress < "h2000".U, chr(ppuAddress(12, 0)), ciram(ciramAddress))
  when(ppu.io.memory.write && ppuAddress >= "h2000".U) {
    ciram(ciramAddress) := ppu.io.memory.writeData
  }

  when(load && reset.asBool) {
    when(loadChr) { chr(loadAddress(12, 0)) := loadData }
      .otherwise { rom(loadAddress) := loadData }
  }
  pixelValid := ppu.io.pixel.valid && !reset.asBool
  pixelX := ppu.io.pixel.x; pixelY := ppu.io.pixel.y
  pixel := Cat(ppu.io.pixel.emphasis, ppu.io.pixel.color)
  frameStart := ppu.io.pixel.frameStart; frameEnd := ppu.io.pixel.frameEnd
  val completedFrames = RegInit(0.U(32.W))
  when(ppu.io.pixel.frameEnd) { completedFrames := completedFrames + 1.U }
  frames := completedFrames
  val nmiCount = RegInit(0.U(32.W))
  when(ppu.io.nmi && !RegNext(ppu.io.nmi, false.B)) { nmiCount := nmiCount + 1.U }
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
