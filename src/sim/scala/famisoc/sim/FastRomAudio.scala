package famisoc.sim

import chisel3._
import chisel3.util._
import chisel3.util.experimental.loadMemoryFromFileInline
import chisel3.simulator.{ChiselSim, PeekPokeAPI}
import famisoc.apu.{ApuBus, ApuCore, NonlinearMixer}
import famisoc.bus.{CpuPort, DevicePort}
import famisoc.cpu.{Cpu6502, OamDma}
import famisoc.ppu.PpuCore
import java.awt.image.BufferedImage
import java.nio.file.{Files, Path, Paths}
import javax.imageio.ImageIO
import scala.collection.mutable.ArrayBuffer

/** VBlank/NMI-only PPU substitute advanced by three dots per CPU cycle. */
class FastAudioPpuStub extends Module {
  val io = IO(new Bundle {
    val bus = Flipped(new famisoc.bus.DevicePort)
    val cpuEnable = Input(Bool())
    val nmi = Output(Bool())
    val frames = Output(UInt(32.W))
  })
  private val dotsPerFrame = 341 * 262
  private val setVblank = 341 * 241 + 1
  private val clearVblank = 341 * 261 + 1
  val phase = RegInit(0.U(17.W))
  val frames = RegInit(0.U(32.W))
  val blank = RegInit(false.B); val control = RegInit(0.U(8.W)); val latch = RegInit(0.U(8.W))
  val advanced = phase + 3.U
  when(io.cpuEnable) {
    when(advanced >= dotsPerFrame.U) { phase := advanced - dotsPerFrame.U; frames := frames + 1.U }
      .otherwise { phase := advanced }
    // Events in [phase, phase+3); neither interval crosses frame wrap.
    when(phase <= setVblank.U && advanced > setVblank.U) { blank := true.B }
    when(phase <= clearVblank.U && advanced > clearVblank.U) { blank := false.B }
  }
  val status = Cat(blank, 0.U(2.W), latch(4, 0))
  io.bus.readData := Mux(io.bus.address(2, 0) === 2.U, status, latch)
  io.bus.readMask := "hff".U
  when(io.bus.write) {
    latch := io.bus.writeData
    when(io.bus.address(2, 0) === 0.U) { control := io.bus.writeData }
  }
  when(io.bus.read && io.bus.address(2, 0) === 2.U) { blank := false.B; latch := status }
  io.nmi := blank && control(7); io.frames := frames
}

/** Simulator-only version of the production address map. It replaces the
  * FPGA-oriented synchronous CPU RAM and prepare/accept gap with an asynchronous
  * RAM read and one accepted request per simulator clock. */
class FastCpuBus extends Module {
  val io = IO(new Bundle {
    val cpuEnable = Input(Bool())
    val cpu = new CpuPort
    val apu = Flipped(new ApuBus)
    val ppu = new DevicePort
    val controllers = new DevicePort
    val cartridge = new DevicePort
    val oamDmaWrite = Output(Bool())
    val oamDmaPage = Output(UInt(8.W))
  })
  val accepted = io.cpu.valid && io.cpuEnable && !reset.asBool
  val read = accepted && !io.cpu.write
  val write = accepted && io.cpu.write
  val ramSelected = io.cpu.address < "h2000".U
  val ppuSelected = io.cpu.address >= "h2000".U && io.cpu.address < "h4000".U
  val statusSelected = io.cpu.address === "h4015".U
  val controllerSelected = io.cpu.address === "h4016".U || io.cpu.address === "h4017".U
  val cartridgeSelected = io.cpu.address >= "h4020".U

  io.cpu.prepare := accepted
  io.cpu.accept := accepted
  io.apu.address := io.cpu.address
  io.apu.writeData := io.cpu.writeData
  io.apu.read := read && statusSelected
  io.apu.write := write && (((io.cpu.address >= "h4000".U && io.cpu.address <= "h4013".U) ||
    statusSelected || io.cpu.address === "h4017".U))
  for (port <- Seq(io.ppu, io.controllers, io.cartridge)) {
    port.address := io.cpu.address
    port.writeData := io.cpu.writeData
  }
  io.ppu.address := "h2000".U | io.cpu.address(2, 0)
  io.ppu.read := read && ppuSelected
  io.ppu.write := write && ppuSelected
  io.controllers.read := read && controllerSelected
  io.controllers.write := write && io.cpu.address === "h4016".U
  io.cartridge.read := read && cartridgeSelected
  io.cartridge.write := write && cartridgeSelected
  io.oamDmaWrite := write && io.cpu.address === "h4014".U
  io.oamDmaPage := io.cpu.writeData

  val ram = Mem(2048, UInt(8.W))
  when(write && ramSelected) { ram(io.cpu.address(10, 0)) := io.cpu.writeData }
  val data = WireDefault(0.U(8.W)); val mask = WireDefault(0.U(8.W))
  when(read) {
    when(ramSelected) { data := ram(io.cpu.address(10, 0)); mask := "hff".U }
      .elsewhen(ppuSelected) { data := io.ppu.readData; mask := io.ppu.readMask }
      .elsewhen(statusSelected) { data := io.apu.readData; mask := io.apu.readMask }
      .elsewhen(controllerSelected) { data := io.controllers.readData; mask := io.controllers.readMask }
      .elsewhen(cartridgeSelected) { data := io.cartridge.readData; mask := io.cartridge.readMask }
  }
  val held = RegInit(0.U(8.W)); val merged = (data & mask) | (held & ~mask)
  io.cpu.readData := merged
  when(write) { held := io.cpu.writeData }
    .elsewhen(read && !statusSelected) { held := merged }
}

/** Simulation-only clock-compressed SoC. One PPU dot takes one simulator
  * clock instead of four NTSC master clocks. CPU, DMA, APU channels and
  * nonlinear mixer are the production RTL modules; FastCpuBus preserves the
  * address map while substituting an asynchronous simulation RAM.
  */
class FastRomAudioHarness(prgSize: Int, prgHexFile: String, chrHexFile: String, verticalMirroring: Boolean) extends Module {
  require(prgSize == 16384 || prgSize == 32768)
  val sampleAddress = IO(Input(UInt(12.W)))
  val sampleData = IO(Output(UInt(8192.W)))
  val sampleCount = IO(Output(UInt(32.W)))
  val eventAddress = IO(Input(UInt(12.W)))
  val eventData = IO(Output(UInt(80.W)))
  val eventCount = IO(Output(UInt(32.W)))
  val pc = IO(Output(UInt(16.W))); val jammed = IO(Output(Bool()))
  val frames = IO(Output(UInt(32.W))); val nmis = IO(Output(UInt(32.W)))
  val frameAddress = IO(Input(UInt(8.W)))
  val frameData = IO(Output(UInt((256 * 9).W)))

  // One simulation clock is one PPU dot; CPU/APU advance every third dot.
  val cpuPhase = RegInit(0.U(2.W))
  cpuPhase := Mux(cpuPhase === 2.U, 0.U, cpuPhase + 1.U)
  val cpuEnable = cpuPhase === 2.U && !reset.asBool
  val cpu = Module(new Cpu6502); val dma = Module(new OamDma); val bus = Module(new FastCpuBus)
  val apu = Module(new ApuCore); val mixer = Module(new NonlinearMixer); val ppu = Module(new PpuCore)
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
  val selectedPad = bus.io.controllers.address(0)
  when(bus.io.controllers.write) { strobe := bus.io.controllers.writeData(0); padIndex.foreach(_ := 0.U) }
  when(bus.io.controllers.read && !strobe && padIndex(selectedPad) < 8.U) { padIndex(selectedPad) := padIndex(selectedPad) + 1.U }
  bus.io.controllers.readData := Mux(padIndex(selectedPad) === 8.U && !strobe, 1.U, 0.U)
  bus.io.controllers.readMask := "h1f".U
  val rom = Mem(prgSize, UInt(8.W)); loadMemoryFromFileInline(rom, prgHexFile.replace('\\', '/'))
  bus.io.cartridge.readData := rom(bus.io.cartridge.address(log2Ceil(prgSize) - 1, 0))
  bus.io.cartridge.readMask := Mux(bus.io.cartridge.address >= "h8000".U, "hff".U, 0.U)

  val chr = Mem(8192, UInt(8.W)); loadMemoryFromFileInline(chr, chrHexFile.replace('\\', '/'))
  val ciram = Mem(2048, UInt(8.W))
  val ppuAddress = ppu.io.memory.address
  val ciramA10 = if (verticalMirroring) ppuAddress(10) else ppuAddress(11)
  val ciramAddress = Cat(ciramA10, ppuAddress(9, 0))
  ppu.io.memory.readData := Mux(ppuAddress < "h2000".U, chr(ppuAddress(12, 0)), ciram(ciramAddress))
  when(ppu.io.memory.write && ppuAddress >= "h2000".U) {
    ciram(ciramAddress) := ppu.io.memory.writeData
  }

  // The host reads this only immediately after advancing to a frame boundary.
  val framePixels = Mem(256 * 240, UInt(9.W))
  val completedFrames = RegInit(0.U(32.W))
  when(ppu.io.pixel.valid) {
    framePixels(Cat(ppu.io.pixel.y, ppu.io.pixel.x)) := Cat(ppu.io.pixel.emphasis, ppu.io.pixel.color)
    when(ppu.io.pixel.frameEnd) { completedFrames := completedFrames + 1.U }
  }
  frameData := VecInit((0 until 256).map(x => framePixels(Cat(frameAddress, x.U(8.W))))).asUInt

  mixer.io.pulse1 := apu.io.debug.pulse1; mixer.io.pulse2 := apu.io.debug.pulse2
  mixer.io.triangle := apu.io.debug.triangle; mixer.io.noise := apu.io.debug.noise; mixer.io.dmc := apu.io.debug.dmc
  // 48 kHz / NTSC CPU clock = 352 / 13125. Store box-filter sums and counts;
  // division and the DC blocker run once per output sample on the host.
  val ratePhase = RegInit(0.U(14.W)); val levelSum = RegInit(0.U(22.W)); val levelCount = RegInit(0.U(6.W))
  val samples = Mem(4096, UInt(32.W)); val samplesWritten = RegInit(0.U(32.W))
  val nextRate = ratePhase + 352.U; val nextSum = levelSum + mixer.io.level; val nextCount = levelCount + 1.U
  when(cpuEnable) {
    when(nextRate >= 13125.U) {
      ratePhase := nextRate - 13125.U
      samples(samplesWritten(11, 0)) := Cat(nextCount, 0.U(4.W), nextSum)
      samplesWritten := samplesWritten + 1.U; levelSum := 0.U; levelCount := 0.U
    }.otherwise { ratePhase := nextRate; levelSum := nextSum; levelCount := nextCount }
  }
  sampleCount := samplesWritten
  // One wide transfer amortizes the command/acknowledgement overhead of the
  // ChiselSim control pipe. Total transferred bytes stay the same.
  sampleData := VecInit((0 until 256).map(i => samples((sampleAddress + i.U)(11, 0)))).asUInt

  val cpuCycles = RegInit(0.U(64.W)); when(cpuEnable) { cpuCycles := cpuCycles + 1.U }
  val events = Mem(4096, UInt(80.W)); val writes = RegInit(0.U(32.W))
  when(apu.io.bus.write) {
    events(writes(11, 0)) := Cat(cpuCycles, apu.io.bus.address(7, 0), apu.io.bus.writeData)
    writes := writes + 1.U
  }
  eventCount := writes; eventData := events(eventAddress)
  val nmiCount = RegInit(0.U(32.W)); when(ppu.io.nmi && !RegNext(ppu.io.nmi, false.B)) { nmiCount := nmiCount + 1.U }
  frames := completedFrames; nmis := nmiCount; pc := cpu.io.debug.pc; jammed := cpu.io.debug.jammed
}

object FastRomAudioRendering extends PeekPokeAPI {
  def render(dut: FastRomAudioHarness, count: Int, trace: Path): RomAudioResult = {
    require(count > 0 && count <= 48000 * 120)
    Option(trace.toAbsolutePath.getParent).foreach(Files.createDirectories(_))
    val csv = Files.newBufferedWriter(trace)
    try {
      csv.write("cpu_cycle,address,data\n")
      dut.sampleAddress.poke(0); dut.eventAddress.poke(0); dut.frameAddress.poke(0)
      dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
      val raw = ArrayBuffer.empty[Double]; var eventsRead = 0L
      val started = System.nanoTime(); var reportAt = 48000
      while (raw.size < count) {
        // Avoid running tens of thousands of extra CPU cycles in the final
        // batch: state/trace counters should describe the requested duration.
        val clocksNeeded = math.ceil((count - raw.size) * 13125.0 / 352.0).toLong
        dut.clock.step(math.max(1L, math.min(65536L, clocksNeeded)).toInt)
        require(!dut.jammed.peek().litToBoolean, f"CPU jammed at $$${dut.pc.peek().litValue.toInt}%04x")
        val produced = dut.sampleCount.peek().litValue.toLong
        require(produced - raw.size <= 4096, "Fast audio capture overflow")
        while (raw.size < math.min(produced, count)) {
          dut.sampleAddress.poke(raw.size & 4095); var packed = dut.sampleData.peek().litValue
          for (_ <- 0 until math.min(256L, math.min(produced, count) - raw.size).toInt) {
            val record = packed & 0xffffffffL; packed >>= 32
            val n = ((record >> 26) & 63).toInt; val sum = (record & 0x3ffffff).toLong
            require(n > 0); raw += sum.toDouble / n
          }
        }
        val written = dut.eventCount.peek().litValue.toLong
        require(written - eventsRead <= 4096, "APU trace capture overflow")
        while (eventsRead < written) {
          dut.eventAddress.poke((eventsRead & 4095).toInt); val event = dut.eventData.peek().litValue
          csv.write(f"${event >> 16},${0x4000 | ((event >> 8) & 255).toInt}%04x,${(event & 255).toInt}%02x\n")
          eventsRead += 1
        }
        if (raw.size >= reportAt) {
          csv.flush(); val elapsed = (System.nanoTime() - started) / 1e9
          println(f"FAST RTL ${raw.size / 48000.0}%.2f s / wall $elapsed%.2f s; PC=$$${dut.pc.peek().litValue.toInt}%04x, APU writes=$eventsRead")
          reportAt += 48000
        }
      }
      // Same 90 Hz one-pole DC blocker intent as Pcm48k, using host doubles.
      val alpha = math.exp(-2 * math.Pi * 90.0 / 48000.0)
      var previous = 0.0; var dc = 0.0
      val pcm = raw.iterator.map { input =>
        dc = input - previous + alpha * dc; previous = input
        math.max(Short.MinValue, math.min(Short.MaxValue, math.round(dc).toInt)).toShort
      }.toArray
      RomAudioResult(pcm, dut.frames.peek().litValue.toLong, dut.nmis.peek().litValue.toLong,
        eventsRead, dut.pc.peek().litValue.toInt)
    } finally csv.close()
  }
}

object FastRomAudio extends ChiselSim {
  implicit private val fastCompilation: svsim.CommonSettingsModifications = AudioSimulation.optimizeForSpeed
  def main(args: Array[String]): Unit = {
    require(args.length >= 5 && args(1) == "--seconds" && args(3) == "--out",
      "FastRomAudio <game.nes> --seconds N --out file.wav [--no-play]")
    val seconds = args(2).toDouble; require(seconds.isFinite && seconds > 0 && seconds <= 120)
    val count = math.round(seconds * 48000).toInt
    val rom = NromImage.read(Paths.get(args(0))); val output = Paths.get(args(4))
    val hexDirectory = Paths.get("generated/rom-audio-fast")
    val prgHex = rom.writePrgHex(hexDirectory); val chrHex = rom.writeChrHex(hexDirectory)
    println(f"NROM: PRG=${rom.prg.length}, CHR=${rom.chr.length}, CRC32=${rom.crc32}%08X")
    val modelThreads = sys.env.getOrElse("FAMISOC_VERILATOR_THREADS", "1")
    println(s"Fast simulator: production CPU/APU/PPU/mixer RTL; one clock per PPU dot; Verilator model threads=$modelThreads; host 48 kHz/RGB conversion.")
    simulate(new FastRomAudioHarness(rom.prg.length, prgHex.toString, chrHex.toString, rom.vertical), settings = AudioSimulation.fastSettings[FastRomAudioHarness]) { dut =>
      val result = FastRomAudioRendering.render(dut, count, Paths.get(output.toString + ".apu.csv"))
      PcmWave.write(output, result.samples)
      val framePath = output.resolveSibling("frame.png")
      PpuFrameCapture.writeNext(dut, framePath)
      val peak = result.samples.iterator.map(s => math.abs(s.toInt)).max
      println(f"WAV: ${output.toAbsolutePath}; frames=${result.frames}, NMI=${result.nmis}, APU writes=${result.writes}, PC=$$${result.pc}%04X, peak=$peak")
      println(s"FRAME ${framePath.toAbsolutePath}")
    }
    if (!args.contains("--no-play")) PcmPlayback.play(PcmWave.read(output))
  }
}

object PpuFrameCapture extends PeekPokeAPI {
  def readRgb(dut: FastRomAudioHarness): Array[Int] = {
    val pixels = new Array[Int](256 * 240)
    for (y <- 0 until 240) {
      dut.frameAddress.poke(y)
      var packed = dut.frameData.peek().litValue
      for (x <- 0 until 256) {
        val value = (packed & 0x1ff).toInt; packed >>= 9
        pixels(y * 256 + x) = NesPalette(value & 63, value >> 6)
      }
    }
    pixels
  }

  def writeRgb(dut: FastRomAudioHarness, path: Path): Unit = {
    val bytes = new Array[Byte](256 * 240 * 3)
    readRgb(dut).zipWithIndex.foreach { case (rgb, index) =>
      bytes(index * 3) = (rgb >> 16).toByte
      bytes(index * 3 + 1) = (rgb >> 8).toByte
      bytes(index * 3 + 2) = rgb.toByte
    }
    Files.write(path, bytes)
  }

  def writeNext(dut: FastRomAudioHarness, path: Path): Unit = {
    val next = dut.frames.peek().litValue + 1
    dut.clock.stepUntil(dut.frames, next, 341 * 262 + 2)
    val image = new BufferedImage(256, 240, BufferedImage.TYPE_INT_RGB)
    image.setRGB(0, 0, 256, 240, readRgb(dut), 0, 256)
    Option(path.toAbsolutePath.getParent).foreach(Files.createDirectories(_))
    require(ImageIO.write(image, "png", path.toFile), "PNG writer unavailable")
  }
}

/** Incremental worker protocol for the desktop simulator. It advances exactly
  * one complete PPU frame at a time, emits that frame and its newly generated
  * PCM, and never runs ahead of emulated time. Cancellation is handled by the
  * worker process watcher so no polling is inserted into RTL cycles.
  */
object FastRomLive extends ChiselSim with PeekPokeAPI {
  implicit private val fastCompilation: svsim.CommonSettingsModifications = AudioSimulation.optimizeForSpeed

  private final class DcBlocker {
    private val alpha = math.exp(-2 * math.Pi * 90.0 / 48000.0)
    private var previous = 0.0
    private var dc = 0.0
    def apply(sum: Long, count: Int): Short = {
      val input = sum.toDouble / count
      dc = input - previous + alpha * dc; previous = input
      math.max(Short.MinValue, math.min(Short.MaxValue, math.round(dc).toInt)).toShort
    }
  }

  private def readPcm(dut: FastRomAudioHarness, from: Long, until: Long, blocker: DcBlocker): Array[Short] = {
    require(until >= from && until - from <= 4096, "Live PCM capture overflow")
    val result = ArrayBuffer.empty[Short]
    var position = from
    while (position < until) {
      dut.sampleAddress.poke(position & 4095); var packed = dut.sampleData.peek().litValue
      for (_ <- 0 until math.min(256L, until - position).toInt) {
        val record = packed & 0xffffffffL; packed >>= 32
        val count = ((record >> 26) & 63).toInt
        require(count > 0)
        result += blocker((record & 0x3ffffffL).toLong, count)
        position += 1
      }
    }
    result.toArray
  }

  def main(args: Array[String]): Unit = {
    require(args.length >= 5 && args(1) == "--seconds" && args(3) == "--out",
      "FastRomLive <game.nes> --seconds N --out session-path")
    val seconds = args(2).toDouble
    require(seconds.isFinite && seconds >= 0 && seconds <= 120, "Seconds must be 0 (continuous) or in (0,120]")
    val sampleLimit = if (seconds == 0) Long.MaxValue else math.round(seconds * 48000)
    val rom = NromImage.read(Paths.get(args(0)))
    val output = Paths.get(args(4)).toAbsolutePath
    val directory = output.getParent
    Files.createDirectories(directory)
    val hexDirectory = Paths.get("generated/rom-live")
    val prgHex = rom.writePrgHex(hexDirectory); val chrHex = rom.writeChrHex(hexDirectory)
    println(f"NROM: PRG=${rom.prg.length}, CHR=${rom.chr.length}, CRC32=${rom.crc32}%08X")
    val modelThreads = sys.env.getOrElse("FAMISOC_VERILATOR_THREADS", "1")
    println(s"Building live Verilator model; threads=$modelThreads")

    simulate(new FastRomAudioHarness(rom.prg.length, prgHex.toString, chrHex.toString, rom.vertical),
      settings = AudioSimulation.fastSettings[FastRomAudioHarness]) { dut =>
      dut.sampleAddress.poke(0); dut.eventAddress.poke(0); dut.frameAddress.poke(0)
      dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
      println("LIVE_START one PPU dot per simulator clock; no cycle/frame skipping; pacing at no more than 1x")
      System.out.flush()
      val blocker = new DcBlocker
      val trace = Files.newBufferedWriter(directory.resolve("live.apu.csv"))
      trace.write("cpu_cycle,address,data\n")
      var samplesRead = 0L; var eventsRead = 0L; var frames = 0L
      val startedAt = System.nanoTime()
      try while (samplesRead < sampleLimit) {
        val nextFrame = dut.frames.peek().litValue + 1
        dut.clock.stepUntil(dut.frames, nextFrame, 341 * 262 + 2)
        require(!dut.jammed.peek().litToBoolean, f"CPU jammed at $$${dut.pc.peek().litValue.toInt}%04x")
        frames += 1

        val produced = dut.sampleCount.peek().litValue.toLong
        val end = math.min(produced, sampleLimit)
        val pcm = readPcm(dut, samplesRead, end, blocker)
        samplesRead = end
        val frameName = f"frame-$frames%08d.rgb"
        PpuFrameCapture.writeRgb(dut, directory.resolve(frameName))
        println(s"FRAME $frames $frameName")
        if (pcm.nonEmpty) {
          val audioName = f"audio-$frames%08d.wav"
          PcmWave.write(directory.resolve(audioName), pcm)
          println(s"AUDIO $frames $audioName")
        }

        val written = dut.eventCount.peek().litValue.toLong
        require(written - eventsRead <= 4096, "APU trace capture overflow")
        while (eventsRead < written) {
          dut.eventAddress.poke(eventsRead & 4095); val event = dut.eventData.peek().litValue
          trace.write(f"${event >> 16},${0x4000 | ((event >> 8) & 255).toInt}%04x,${(event & 255).toInt}%02x\n")
          eventsRead += 1
        }
        trace.flush()
        val emulated = samplesRead.toDouble / 48000.0
        val elapsed = (System.nanoTime() - startedAt) / 1e9
        println(f"LIVE frame=$frames emulated=$emulated%.3f wall=$elapsed%.3f speed=${if (elapsed == 0) 0 else emulated / elapsed}%.3fx PC=$$${dut.pc.peek().litValue.toInt}%04x")
        System.out.flush()

        val aheadNanos = startedAt + (emulated * 1e9).toLong - System.nanoTime()
        if (aheadNanos > 0) Thread.sleep(aheadNanos / 1000000L, (aheadNanos % 1000000L).toInt)
      } finally trace.close()
      println(s"LIVE_DONE frames=$frames samples=$samplesRead")
    }
  }
}
