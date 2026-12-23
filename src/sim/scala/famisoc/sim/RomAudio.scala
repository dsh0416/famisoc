package famisoc.sim

import chisel3._
import chisel3.simulator.{ChiselSim, PeekPokeAPI}
import java.nio.file.{Files, Path, Paths}
import scala.collection.mutable.ArrayBuffer

case class RomAudioResult(samples: Array[Short], frames: Long, nmis: Long, writes: Long, pc: Int)

object RomAudioRendering extends PeekPokeAPI {
  def render(dut: RomAudioHarness, sampleCount: Int, trace: Path): RomAudioResult = {
    require(sampleCount > 0 && sampleCount <= 48000 * 120, "Duration must be in (0,120] seconds")
    Option(trace.toAbsolutePath.getParent).foreach(Files.createDirectories(_))
    val csv = Files.newBufferedWriter(trace)
    try {
      csv.write("master_cycle,address,data\n")
      dut.pcmAddress.poke(0); dut.eventAddress.poke(0)
      dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
      val samples = ArrayBuffer.empty[Short]
      var eventRead = 0L
      var master = 0L
      val started = System.nanoTime()
      var reportAt = 48000
      val end = AudioClock.deadline(sampleCount) + 1
      while (master < end) {
        val step = math.min(262144L, end - master).toInt
        dut.clock.step(step); master += step
        require(!dut.jammed.peek().litToBoolean, f"CPU jammed at $$${dut.pc.peek().litValue.toInt}%04x")
        val produced = dut.pcmCount.peek().litValue.toLong
        require(produced - samples.size <= 4096, "PCM capture overflow")
        while (samples.size < produced) {
          dut.pcmAddress.poke(samples.size & 4095)
          var packed = dut.pcmData.peek().litValue
          for (_ <- 0 until math.min(32L, produced - samples.size).toInt) {
            samples += (packed & 65535).toShort; packed >>= 16
          }
        }
        val events = dut.eventCount.peek().litValue.toLong
        require(events - eventRead <= 4096, "APU trace capture overflow")
        while (eventRead < events) {
          dut.eventAddress.poke((eventRead & 4095).toInt)
          val event = dut.eventData.peek().litValue
          csv.write(f"${event >> 16},${0x4000 | ((event >> 8) & 255).toInt}%04x,${(event & 255).toInt}%02x\n")
          eventRead += 1
        }
        if (samples.size >= reportAt) {
          csv.flush()
          val elapsed = (System.nanoTime() - started) / 1e9
          println(f"RTL ${samples.size / 48000.0}%.2f s / wall $elapsed%.1f s; PC=$$${dut.pc.peek().litValue.toInt}%04x, APU writes=$eventRead")
          reportAt += 48000
        }
      }
      require(samples.size == sampleCount, s"PCM count ${samples.size}, expected $sampleCount")
      RomAudioResult(samples.toArray, dut.frames.peek().litValue.toLong, dut.nmis.peek().litValue.toLong,
        eventRead, dut.pc.peek().litValue.toInt)
    } finally csv.close()
  }
}

object RomAudio extends ChiselSim {
  implicit private val fastCompilation: svsim.CommonSettingsModifications = AudioSimulation.optimizeForSpeed
  private val usage = "RomAudio <game.nes> [--seconds 10] [--out generated/audio/rom.wav] [--no-play] | --play-wav <file.wav> | --self-test"
  def main(args: Array[String]): Unit = {
    if (args.toSeq == Seq("--self-test")) {
      println("OpenAL live-stream test: synthetic 440 Hz tone, NOT ROM/APU audio")
      val samples = Array.tabulate[Short](24000)(i =>
        (4000 * math.sin(2 * math.Pi * 440 * i / 48000) * math.min(1.0, math.min(i, 23999 - i) / 480.0)).toInt.toShort)
      val stream = new PcmStream
      try { samples.grouped(800).foreach(chunk => stream.submit(chunk)); stream.finish() }
      finally stream.close()
      return
    }
    if (args.length == 2 && args(0) == "--play-wav") {
      PcmPlayback.play(PcmWave.read(Paths.get(args(1)))); return
    }
    require(args.nonEmpty && !args(0).startsWith("--"), usage)
    var seconds = 10.0; var play = true
    var output = Paths.get("generated/audio/rom.wav")
    var i = 1
    while (i < args.length) {
      args(i) match {
        case "--no-play" => play = false
        case "--seconds" if i + 1 < args.length => i += 1; seconds = args(i).toDouble
        case "--out" if i + 1 < args.length => i += 1; output = Paths.get(args(i))
        case _ => throw new IllegalArgumentException(usage)
      }
      i += 1
    }
    require(seconds.isFinite && seconds > 0 && seconds <= 120, "Duration must be in (0,120] seconds")
    val sampleCount = math.round(seconds * 48000).toInt
    require(sampleCount > 0, "Duration is shorter than one sample")
    val input = Paths.get(args(0)).toAbsolutePath.normalize()
    val trace = Paths.get(output.toString + ".apu.csv")
    require(input != output.toAbsolutePath.normalize() && input != trace.toAbsolutePath.normalize(), "Output must not overwrite ROM")
    val rom = CartridgeImage.read(input)
    require(rom.mapper == 0, "RomAudio only supports NROM with its PPU stub. Use FastRomAudio for banked cartridges.")
    println(f"NROM: PRG=${rom.prg.length}, CHR=${rom.chr.length}, CRC32=${rom.crc32}%08X")
    println("Audio-only diagnostic: PPU VBlank/NMI stub, no rendering or buttons. Pre-rendering before playback; not real-time emulation.")
    simulate(new RomAudioHarness(rom, Paths.get("generated/rom-audio")),
      settings = AudioSimulation.fastSettings[RomAudioHarness]) { dut =>
      val result = RomAudioRendering.render(dut, sampleCount, trace)
      PcmWave.write(output, result.samples)
      val peak = result.samples.iterator.map(s => math.abs(s.toInt)).max
      val nonzero = result.samples.count(_ != 0)
      println(f"WAV: ${output.toAbsolutePath}; frames=${result.frames}, NMI=${result.nmis}, APU writes=${result.writes}, PC=$$${result.pc}%04X, peak=$peak, nonzero=$nonzero")
      if (peak == 0) println("ROM output is silent in this interval. Playback cannot create title music; inspect the APU trace and PPU-stub limitations.")
    }
    // Release the RTL process before opening the audio device; WAV survives device failures.
    if (play) PcmPlayback.play(PcmWave.read(output))
  }
}
