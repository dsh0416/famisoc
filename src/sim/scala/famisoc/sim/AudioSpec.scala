package famisoc.sim

import chisel3.simulator.scalatest.ChiselSim
import famisoc.apu.AudioTables
import java.nio.{ByteBuffer, ByteOrder}
import java.nio.file.{Files, Paths}
import org.scalatest.flatspec.AnyFlatSpec
import scala.jdk.CollectionConverters._

class AudioSpec extends AnyFlatSpec with ChiselSim {
  "Integrated APU audio" should "render the demo and replay cycle-stamped register events" in {
    simulate(new AudioHarness, settings = AudioSimulation.settings[AudioHarness]) { dut =>
      dut.io.dma.accept.poke(false); dut.io.dma.data.poke(0)
      val demo = AudioRendering.render(dut, BusEvents.demo, 48000, Paths.get("generated/audio/apu-demo"))
      assert(demo.exists(_ != 0), "silent demo")
      assert(!demo.exists(s => s == Short.MinValue || s == Short.MaxValue), "clipped demo")
      val wav = Files.readAllBytes(Paths.get("generated/audio/apu-demo.wav"))
      val header = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
      assert(wav.length == 96044 && header.getInt(4) == 96036 && header.getInt(40) == 96000)
      assert(header.getInt(24) == 48000 && header.getShort(22) == 1 && header.getShort(34) == 16)
      assert(wav.drop(44).sameElements(Files.readAllBytes(Paths.get("generated/audio/apu-demo.s16le"))))
      val triangle = AudioRendering.render(dut, BusEvents.read(Paths.get("examples/triangle.csv")),
        48000, Paths.get("generated/audio/trace-triangle"))
      assert(triangle.take(20000).exists(_ != 0), "silent triangle")
      assert(triangle.takeRight(1000).forall(s => math.abs(s.toInt) <= 2), "held DAC must settle after DC removal")
    }
  }

  it should "flush the final DAC event without adding PCM samples or shifting its timestamp" in {
    simulate(new AudioHarness, settings = AudioSimulation.settings[AudioHarness]) { dut =>
      dut.io.dma.accept.poke(false); dut.io.dma.data.poke(0)
      val count = 25
      val end = AudioClock.deadline(count) + 1
      val finalCpu = 943L
      assert(end == finalCpu * 12 + 1)
      val stem = Paths.get("generated/audio/final-dac-event")
      val samples = AudioRendering.render(dut,
        Seq(BusEvent(finalCpu, "W", 0x4011, 127)), count, stem)
      assert(samples.size == count)
      assert(Files.size(Paths.get(stem.toString + ".s16le")) == count * 2)
      val rows = Files.readAllLines(Paths.get(stem.toString + "-dac.csv")).asScala
        .drop(1).map(_.split(","))
      assert(rows.forall(_(0).toLong <= end), "captured a DAC event outside the requested duration")
      val last = rows.last
      assert(last(0).toLong == finalCpu * 12 && last(1).toLong == finalCpu)
      assert(last(6).toInt == 127, "final $4011 write was lost while draining the mixer pipeline")
      assert(last(7).toInt == AudioTables.tnd(AudioTables.tndIndex(15, 0, 127)))
    }
  }
}
