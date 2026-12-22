package famisoc.sim

import chisel3._
import chisel3.util._
import famisoc.apu.{ApuCore, NonlinearMixer}
import famisoc.bus.ControllerPorts
import famisoc.cart.{NromChr, NromPrg}
import famisoc.cpu.{Cpu6502, CpuDma}
import famisoc.ppu.PpuCore

/** The native CPU side can fold the two idle dots preceding a CPU cycle
  * when the host guarantees stable inputs up to and including M2. */
class SplitCpuConsole extends Module {
  val load = IO(Input(Bool()))
  val loadAddress = IO(Input(UInt(15.W)))
  val loadData = IO(Input(UInt(8.W)))
  val prg32 = IO(Input(Bool()))
  val prgRamMask = IO(Input(UInt(13.W)))
  val buttons1 = IO(Input(UInt(8.W)))
  val buttons2 = IO(Input(UInt(8.W)))
  val inspectCpuAddress = IO(Input(UInt(11.W)))
  val inspectCpuData = IO(Output(UInt(8.W)))
  val ppuAddress = IO(Output(UInt(16.W)))
  val ppuWriteData = IO(Output(UInt(8.W)))
  val ppuReadStart = IO(Output(Bool()))
  val ppuWriteStart = IO(Output(Bool()))
  val ppuRead = IO(Output(Bool()))
  val ppuWrite = IO(Output(Bool()))
  val ppuReadData = IO(Input(UInt(8.W)))
  val ppuReadMask = IO(Input(UInt(8.W)))
  val ppuNmi = IO(Input(Bool()))
  val requestFold = IO(Input(Bool()))
  val folded = IO(Output(Bool()))
  val pc = IO(Output(UInt(16.W)))
  val cpuState = IO(Output(UInt(48.W)))
  val jammed = IO(Output(Bool()))
  val cpuCycles = IO(Output(UInt(64.W)))
  val apuWrite = IO(Output(Bool()))
  val apuAddress = IO(Output(UInt(16.W)))
  val apuData = IO(Output(UInt(8.W)))
  val sampleValid = IO(Output(Bool()))
  val sampleRecord = IO(Output(UInt(32.W)))

  val power = IO(Input(new famisoc.PowerOn))
  val (first, prepare, cpuEnable) = famisoc.CpuPhase(true.B, reset.asBool, power.dotOffset, power.lateStrobe, folded)
  val cpu = Module(new Cpu6502(configurable = true))
  val dma = Module(new CpuDma)
  val bus = Module(new FastCpuBus(inspector = true, dmaDecoder = true))
  val apu = Module(new ApuCore(configurable = true))
  // CPU, APU and DMA change bus state at the accepted cycle. A PPU
  // transaction also needs its early strobe, and an NMI transition must
  // reach the CPU edge latch before interrupt polling at M2.
  val touchesPpu = dma.io.bus.valid && dma.io.bus.address(15, 13) === 1.U
  val previousNmi = RegNext(ppuNmi, false.B)
  folded := requestFold && first && !touchesPpu && ppuNmi === previousNmi
  cpu.power.get := power
  cpu.sampleNmi.get := true.B
  apu.power.get := power
  bus.power.get := power
  val cycleOdd = apu.io.debug.cpuPhase
  bus.io.cpuEnable := cpuEnable
  bus.io.cpuPrepare := prepare
  bus.io.inspectAddress.get := inspectCpuAddress
  inspectCpuData := bus.io.inspectData.get
  dma.io.cpu <> cpu.io.bus
  bus.io.cpu <> dma.io.bus
  cpu.io.dmaHalt := dma.io.active
  bus.io.rawCpuAddress.get := cpu.io.bus.address
  dma.io.oamReadData := bus.io.dmaReadData
  dma.io.dmc <> apu.io.dma
  dma.io.cpuEnable := cpuEnable
  dma.io.putCycle := cycleOdd
  dma.io.oamStart := bus.io.oamDmaWrite
  dma.io.oamPage := bus.io.oamDmaPage
  val prg = new NromPrg(bus.io.cartridge, prg32, prgRamMask)
  cpu.io.irq := apu.io.irq || prg.irq
  cpu.io.nmi := ppuNmi
  bus.io.apu <> apu.io.bus
  apu.io.cpuEnable := cpuEnable

  ppuAddress := bus.io.ppu.address
  ppuWriteData := bus.io.ppu.writeData
  ppuReadStart := bus.io.ppu.readStart
  ppuWriteStart := bus.io.ppu.writeStart
  ppuRead := bus.io.ppu.read
  ppuWrite := bus.io.ppu.write
  bus.io.ppu.readData := ppuReadData
  bus.io.ppu.readMask := ppuReadMask

  val controllers = Module(new ControllerPorts)
  controllers.io.nesMode := power.nesMode
  controllers.io.bus <> bus.io.controllers
  controllers.io.cpuEnable := cpuEnable
  controllers.io.putCycle := cycleOdd
  controllers.io.buttons := VecInit(buttons1, buttons2)
  when(load && reset.asBool) { prg.load(loadAddress, loadData) }

  val cycles = RegInit(0.U(64.W))
  when(cpuEnable) { cycles := cycles + 1.U }
  cpuCycles := cycles
  pc := cpu.io.debug.pc
  jammed := cpu.io.debug.jammed
  cpuState := Cat(cpu.io.debug.opcode, cpu.io.debug.status, cpu.io.debug.sp,
    cpu.io.debug.y, cpu.io.debug.x, cpu.io.debug.a)
  apuWrite := apu.io.bus.write
  apuAddress := apu.io.bus.address
  apuData := apu.io.bus.writeData

  // At M2, the normal one-dot lookup already contains the channel levels
  // from the preceding CPU cycle. They are stable across the two idle dots.
  val mixer = Module(new NonlinearMixer(combinational = true))
  mixer.io.pulse1 := apu.io.debug.pulse1
  mixer.io.pulse2 := apu.io.debug.pulse2
  mixer.io.triangle := apu.io.debug.triangle
  mixer.io.noise := apu.io.debug.noise
  mixer.io.dmc := apu.io.debug.dmc
  val ratePhase = RegInit(0.U(14.W))
  val levelSum = RegInit(0.U(22.W))
  val levelCount = RegInit(0.U(6.W))
  val nextRate = ratePhase + 352.U
  val nextSum = levelSum + mixer.io.level
  val nextCount = levelCount + 1.U
  sampleValid := cpuEnable && nextRate >= 13125.U
  sampleRecord := Cat(nextCount, 0.U(4.W), nextSum)
  when(cpuEnable) {
    when(nextRate >= 13125.U) {
      ratePhase := nextRate - 13125.U
      levelSum := 0.U
      levelCount := 0.U
    }.otherwise {
      ratePhase := nextRate
      levelSum := nextSum
      levelCount := nextCount
    }
  }
}

/** PPU-side counterpart. CHR and CIRAM stay local so each background and
  * sprite fetch uses the same memory port and dot timing as NativeConsole. */
class SplitPpuConsole extends Module {
  val load = IO(Input(Bool()))
  val loadAddress = IO(Input(UInt(15.W)))
  val loadData = IO(Input(UInt(8.W)))
  val vertical = IO(Input(Bool()))
  val chrRam = IO(Input(Bool()))
  val inspectAddress = IO(Input(UInt(14.W)))
  val inspectData = IO(Output(UInt(8.W)))
  val ppuAddress = IO(Input(UInt(16.W)))
  val ppuWriteData = IO(Input(UInt(8.W)))
  val ppuReadStart = IO(Input(Bool()))
  val ppuWriteStart = IO(Input(Bool()))
  val ppuRead = IO(Input(Bool()))
  val ppuWrite = IO(Input(Bool()))
  val ppuReadData = IO(Output(UInt(8.W)))
  val ppuReadMask = IO(Output(UInt(8.W)))
  val ppuNmi = IO(Output(Bool()))
  val dot = IO(Output(UInt(9.W)))
  val scanline = IO(Output(UInt(9.W)))
  val ppuState = IO(Output(UInt(64.W)))
  val pixelValid = IO(Output(Bool()))
  val pixelX = IO(Output(UInt(8.W)))
  val pixelY = IO(Output(UInt(8.W)))
  val pixel = IO(Output(UInt(9.W)))
  val frameStart = IO(Output(Bool()))
  val frameEnd = IO(Output(Bool()))
  val frames = IO(Output(UInt(32.W)))
  val nmis = IO(Output(UInt(32.W)))

  val softReset = IO(Input(Bool()))
  val powerFlags = IO(Input(UInt(8.W)))
  val loadOam = IO(Input(Bool()))
  val loadPalette = IO(Input(Bool()))
  val ppu = Module(new PpuCore(inspector = true))
  ppu.io.power.softReset := softReset
  ppu.io.power.flags := powerFlags
  ppu.io.power.loadOam := loadOam
  ppu.io.power.loadPalette := loadPalette
  ppu.io.power.address := loadAddress(7, 0)
  ppu.io.power.data := loadData
  ppu.io.enable := !reset.asBool
  ppu.io.cpu.address := ppuAddress
  ppu.io.cpu.writeData := ppuWriteData
  ppu.io.cpu.readStart := ppuReadStart
  ppu.io.cpu.writeStart := ppuWriteStart
  ppu.io.cpu.read := ppuRead
  ppu.io.cpu.write := ppuWrite
  ppuReadData := ppu.io.cpu.readData
  ppuReadMask := ppu.io.cpu.readMask
  ppuNmi := ppu.io.nmi

  val chr = new NromChr(ppu.io.memory, chrRam && !reset.asBool, vertical)
  when(load && reset.asBool) { chr.load(loadAddress, loadData) }
  ppu.io.inspectAddress.get := Mux(inspectAddress(1, 0) === 0.U,
    Cat(0.U(1.W), inspectAddress(3, 0)), inspectAddress(4, 0))
  inspectData := Mux(inspectAddress < "h3f00".U, chr.read(inspectAddress), ppu.io.inspectData.get)

  dot := ppu.io.debug.dot
  scanline := ppu.io.debug.scanline
  ppuState := Cat(ppu.io.debug.status, ppu.io.debug.mask, ppu.io.debug.control,
    ppu.io.debug.vramAddress, ppu.io.debug.dot, ppu.io.debug.scanline)
  pixelValid := ppu.io.pixel.valid && !reset.asBool
  pixelX := ppu.io.pixel.x
  pixelY := ppu.io.pixel.y
  pixel := Cat(ppu.io.pixel.emphasis, ppu.io.pixel.color)
  frameStart := ppu.io.pixel.frameStart
  frameEnd := ppu.io.pixel.frameEnd
  val completedFrames = RegInit(0.U(32.W))
  when(ppu.io.pixel.frameEnd) { completedFrames := completedFrames + 1.U }
  frames := completedFrames
  val nmiCount = RegInit(0.U(32.W))
  when(ppu.io.nmi && !RegNext(ppu.io.nmi, false.B)) { nmiCount := nmiCount + 1.U }
  nmis := nmiCount
}

object GenerateNativeSplit extends App {
  val directory = args.headOption.getOrElse("generated/native")
  val options = Array("-disable-all-randomization", "-strip-debug-info")
  _root_.circt.stage.ChiselStage.emitSystemVerilogFile(new SplitCpuConsole,
    args = Array("--target-dir", directory + "/cpu"), firtoolOpts = options)
  _root_.circt.stage.ChiselStage.emitSystemVerilogFile(new SplitPpuConsole,
    args = Array("--target-dir", directory + "/ppu"), firtoolOpts = options)
}
