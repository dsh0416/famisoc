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
import java.nio.{ByteBuffer, ByteOrder}
import java.nio.channels.FileChannel
import java.nio.file.{Files, Path, Paths}
import java.nio.file.StandardOpenOption.READ
import javax.imageio.ImageIO
import scala.collection.mutable.ArrayBuffer

/** Benchmark-only copy of the former file-streaming JVM worker; never used by the desktop. */
object LegacySimulatorBenchmark extends ChiselSim with PeekPokeAPI {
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

  private def readRawPcm(path: Path, count: Int, blocker: DcBlocker): Array[Short] = {
      require(count >= 0 && count <= 4096, "Live PCM capture overflow")
      if (count == 0) return Array.emptyShortArray
      val bytes = ByteBuffer.allocate(count * 4).order(ByteOrder.LITTLE_ENDIAN)
      val channel = FileChannel.open(path, READ)
      try while (bytes.hasRemaining) require(channel.read(bytes) >= 0, "Truncated live PCM stream")
      finally channel.close()
      bytes.flip()
      Array.fill(count) {
        val record = bytes.getInt() & 0xffffffffL
        val samples = ((record >> 26) & 63).toInt
        require(samples > 0)
        blocker(record & 0x3ffffffL, samples)
      }
  }

  def main(args: Array[String]): Unit = {
    require(args.length >= 5 && args(1) == "--seconds" && args(3) == "--out",
      "LegacySimulatorBenchmark <game.nes> --seconds N --out session-path")
    val seconds = args(2).toDouble
    require(seconds.isFinite && seconds >= 0 && seconds <= 120, "Seconds must be 0 (continuous) or in (0,120]")
    val warmup = 2.0
    var sampleLimit = math.round((seconds + warmup) * 48000)
    val rom = NromImage.read(Paths.get(args(0)))
    val output = Paths.get(args(4)).toAbsolutePath
    val directory = output.getParent
    Files.createDirectories(directory)
    val hexDirectory = Paths.get("generated/rom-live")
    val prgHex = rom.writePrgHex(hexDirectory); val chrHex = rom.writeChrHex(hexDirectory)
    println(f"NROM: PRG=${rom.prg.length}, CHR=${rom.chr.length}, CRC32=${rom.crc32}%08X")
    val modelThreads = sys.env.getOrElse("FAMISOC_VERILATOR_THREADS", "1")
    val profile = sys.env.get("FAMISOC_PROFILE").contains("1")
    println(s"Building live Verilator model; threads=$modelThreads")

    simulate(new FastRomAudioHarness(rom.prg.length, prgHex.toString, chrHex.toString, rom.vertical,
      frameDumpDirectory = Some(directory.toString), prgRamSize = rom.prgRamSize, chrRam = rom.chrRam),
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
      var measuredAt = 0L; var measuredSamples = 0L
      val frameTimes = ArrayBuffer.empty[Double]
      var stepSeconds = 0.0; var pcmSeconds = 0.0; var frameSeconds = 0.0; var traceSeconds = 0.0
      try while (samplesRead < sampleLimit) {
        if (measuredAt == 0L && samplesRead >= warmup * 48000) {
          measuredAt = System.nanoTime(); measuredSamples = samplesRead
          sampleLimit = measuredSamples + math.round(seconds * 48000)
        }
        val stepStarted = System.nanoTime()
        val nextFrame = dut.frames.peek().litValue + 1
        dut.clock.stepUntil(dut.frames, nextFrame, 341 * 262 + 2)
        require(!dut.jammed.peek().litToBoolean, f"CPU jammed at $$${dut.pc.peek().litValue.toInt}%04x")
        frames += 1

        val pcmStarted = System.nanoTime()
        // The file length is the commit point. It can trail sampleCount by one
        // edge when a PCM sample and frame boundary coincide.
        val samplePath = directory.resolve(f"audio-$frames%08d.pcm")
        val committed = if (Files.exists(samplePath)) Files.size(samplePath) / 4 else 0L
        val end = math.min(samplesRead + committed, sampleLimit)
        val pcm = readRawPcm(samplePath, (end - samplesRead).toInt, blocker)
        Files.deleteIfExists(samplePath)
        samplesRead = end
        val frameStarted = System.nanoTime()
        val frameName = f"frame-$frames%08d.ppu"
        require(Files.size(directory.resolve(frameName)) == 256 * 240 * 2, "Incomplete PPU frame stream")
        println(s"FRAME $frames $frameName")
        if (pcm.nonEmpty) {
          val audioName = f"audio-$frames%08d.wav"
          PcmWave.write(directory.resolve(audioName), pcm)
          println(s"AUDIO $frames $audioName")
        }

        val traceStarted = System.nanoTime()
        val written = dut.eventCount.peek().litValue.toLong
        require(written - eventsRead <= 4096, "APU trace capture overflow")
        while (eventsRead < written) {
          dut.eventAddress.poke(eventsRead & 4095); val event = dut.eventData.peek().litValue
          trace.write(f"${event >> 16},${0x4000 | ((event >> 8) & 255).toInt}%04x,${(event & 255).toInt}%02x\n")
          eventsRead += 1
        }
        if (frames % 60 == 0) trace.flush()
        val workFinished = System.nanoTime()
        val emulated = samplesRead.toDouble / 48000.0
        val elapsed = (System.nanoTime() - startedAt) / 1e9
        println(f"LIVE frame=$frames emulated=$emulated%.3f wall=$elapsed%.3f speed=${if (elapsed == 0) 0 else emulated / elapsed}%.3fx PC=$$${dut.pc.peek().litValue.toInt}%04x")
        if (profile) println(f"PROFILE frame=$frames step=${(pcmStarted - stepStarted) / 1e6}%.2fms pcm=${(frameStarted - pcmStarted) / 1e6}%.2fms frame=${(traceStarted - frameStarted) / 1e6}%.2fms trace=${(workFinished - traceStarted) / 1e6}%.2fms")
        System.out.flush()

        if (measuredAt != 0L) {
          frameTimes += (System.nanoTime() - stepStarted) / 1e6
          stepSeconds += (pcmStarted - stepStarted) / 1e9
          pcmSeconds += (frameStarted - pcmStarted) / 1e9
          frameSeconds += (traceStarted - frameStarted) / 1e9
          traceSeconds += (workFinished - traceStarted) / 1e9
        }
      } finally trace.close()
      val wall = (System.nanoTime() - measuredAt) / 1e9
      val sim = (samplesRead - measuredSamples) / 48000.0
      val sorted = frameTimes.sorted
      val p50 = sorted(sorted.length / 2); val p95 = sorted(math.min(sorted.length - 1, sorted.length * 95 / 100))
      println(f"LEGACY_BENCH sim_s=$sim%.6f wall_s=$wall%.6f speed=${sim / wall}%.6f frame_p50_ms=$p50%.3f frame_p95_ms=$p95%.3f step_s=$stepSeconds%.6f pcm_s=$pcmSeconds%.6f frame_s=$frameSeconds%.6f trace_s=$traceSeconds%.6f")
    }
  }
}

