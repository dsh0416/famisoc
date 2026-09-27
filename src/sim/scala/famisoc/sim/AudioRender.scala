package famisoc.sim

import chisel3._
import chisel3.simulator.{ChiselSim, PeekPokeAPI}
import famisoc.apu.AudioTables
import java.nio.{ByteBuffer, ByteOrder}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import scala.collection.mutable.ArrayBuffer

object AudioClock {
  def deadline(sample: Long): Long = (sample * 39375 + 87) / 88 + 129
}

/** Read the simulation-only capture RAMs, checking that batching lost no data. */
class CaptureReader(dut: Module, port: CapturePort, checkMixer: Boolean,
                    dac: String => Unit = _ => ()) extends PeekPokeAPI {
  var master = 0L
  val samples = ArrayBuffer.empty[Short]
  private var dacRead = 0L
  private def levels(bits: BigInt): Seq[Int] =
    Seq(0, 4, 8, 12).map(i => ((bits >> i) & 15).toInt) :+ ((bits >> 16) & 127).toInt
  def drain(): Unit = {
    val count = port.pcmCount.peek().litValue.toLong
    require(count - samples.size <= 1024, "PCM capture overflow")
    while (samples.size < count) {
      port.pcmAddress.poke(samples.size & 1023)
      var packed = port.pcmData.peek().litValue
      for (_ <- 0 until math.min(CapturePort.readBatch.toLong, count - samples.size).toInt) {
        val bits = packed & ((BigInt(1) << 119) - 1); packed >>= 119
        val timestamp = (bits >> 55).toLong
        assert(timestamp == AudioClock.deadline(samples.size.toLong + 1), s"PCM deadline at $timestamp")
        if (checkMixer) {
          val v = levels(bits >> 32); val p = v(0) + v(1)
          val expected = (if (p == 0) 0L else math.round(32767 * 95.88 / (8128.0 / p + 100))) +
            AudioTables.tnd(AudioTables.tndIndex(v(2), v(3), v(4)))
          assert(((bits >> 16) & 65535).toLong == expected, s"nonlinear mixer at $timestamp")
        }
        samples += (bits & 65535).toShort
      }
    }
    val dc = port.dacCount.peek().litValue.toLong
    require(dc - dacRead <= 8192, "DAC capture overflow")
    while (dacRead < dc) {
      port.dacAddress.poke((dacRead & 8191).toInt)
      var packed = port.dacData.peek().litValue
      for (_ <- 0 until math.min(CapturePort.readBatch.toLong, dc - dacRead).toInt) {
        val bits = packed & ((BigInt(1) << 167) - 1); packed >>= 167
        val timestamp = bits >> 103
        val cpu = (bits >> 39) & ((BigInt(1) << 64) - 1)
        if (checkMixer) {
          val v = levels(bits >> 16)
          val expected = AudioTables.pulse(v(0) + v(1)) +
            AudioTables.tnd(AudioTables.tndIndex(v(2), v(3), v(4)))
          assert((bits & 65535).toInt == expected, s"DAC trace mixer at $timestamp")
          assert(timestamp == cpu * 12, s"DAC event timestamp shifted at $timestamp")
        }
        dac((Seq(timestamp.toString, cpu.toString) ++ levels(bits >> 16).map(_.toString) :+
          (bits & 65535).toString).mkString(","))
        dacRead += 1
      }
    }
  }
  def step(n: Int): Unit = { require(n >= 0 && n <= 65536); if (n > 0) dut.clock.step(n); master += n }
  def runTo(target: Long): Unit = {
    require(target >= master, "event exceeds requested duration or is out of order")
    while (master < target) { step(math.min(target - master, 65536).toInt); drain() }
  }
}

case class BusEvent(cycle: Long, op: String, address: Int, data: Int, mask: Int = 255)

object BusEvents {
  def read(path: Path): Seq[BusEvent] = {
    import scala.jdk.CollectionConverters._
    var previous = 0L
    Files.readAllLines(path).asScala.zipWithIndex.collect {
      case (line, index) if line.trim.nonEmpty && !line.trim.startsWith("#") =>
        val fields = line.split(",", -1).map(_.trim)
        require(fields.length == 4 || fields.length == 5, s"${path}:${index + 1}: invalid field count")
        val op = fields(1)
        require(op == "R" || (op == "W" && fields.length == 4), "expected R or W event")
        val cycle = fields(0).toLong
        require(cycle > previous && cycle <= Long.MaxValue / 12, "cycles must strictly increase from 1")
        previous = cycle
        def hex(i: Int, max: Int): Int = {
          val v = Integer.parseInt(fields(i), 16); require(v >= 0 && v <= max, "hex field out of range"); v
        }
        BusEvent(cycle, op, hex(2, 65535), hex(3, 255), if (fields.length == 5) hex(4, 255) else 255)
    }.toSeq
  }
  def demo: Seq[BusEvent] = {
    val events = ArrayBuffer.empty[BusEvent]
    var master = 0L
    def write(a: Int, d: Int): Unit = { master = (master / 12 + 1) * 12; events += BusEvent(master / 12, "W", a, d) }
    def playTo(n: Int): Unit = { master = AudioClock.deadline(n) }
    def pulse(base: Int, duty: Int, volume: Int, hz: Double): Unit = {
      val period = math.round((19687500.0 / 11) / (16 * hz) - 1).toInt
      write(base, (duty << 6) | 0x30 | volume); write(base + 1, 8)
      write(base + 2, period & 255); write(base + 3, (period >> 8) & 7)
    }
    def triangle(hz: Double): Unit = {
      val period = math.round((19687500.0 / 11) / (32 * hz) - 1).toInt
      write(0x4008, 255); write(0x400a, period & 255); write(0x400b, (period >> 8) & 7)
    }
    write(0x4017, 0xc0)
    write(0x4015, 1); pulse(0x4000, 0, 12, 440); playTo(7200)
    write(0x4015, 2); pulse(0x4004, 2, 12, 660); playTo(14400)
    write(0x4015, 4); triangle(220); playTo(21600)
    write(0x4015, 8); write(0x400c, 0x38); write(0x400e, 6); write(0x400f, 0); playTo(28800)
    write(0x4015, 15); pulse(0x4000, 1, 10, 440); pulse(0x4004, 2, 8, 660)
    triangle(220); write(0x400c, 0x34); write(0x400f, 0); playTo(38400)
    write(0x4011, 64); playTo(43200); write(0x4011, 127)
    events.toSeq
  }
}

object AudioRendering extends PeekPokeAPI {
  def render(dut: AudioHarness, events: Seq[BusEvent], count: Int, stem: Path): Vector[Short] = {
    require(count > 0 && count <= (Int.MaxValue - 44) / 2, "invalid sample count")
    val end = AudioClock.deadline(count) + 1
    require(events.lastOption.forall(_.cycle * 12 <= end), "trace exceeds requested PCM duration")
    Option(stem.toAbsolutePath.getParent).foreach(Files.createDirectories(_))
    val trace = Files.newBufferedWriter(Paths.get(stem.toString + "-dac.csv"), StandardCharsets.UTF_8)
    try {
      trace.write("master_cycle,cpu_cycle,pulse1,pulse2,triangle,noise,dmc,mixed\n")
      dut.io.bus.write.poke(false); dut.io.bus.read.poke(false)
      dut.io.bus.address.poke(0); dut.io.bus.writeData.poke(0)
      dut.capture.pcmAddress.poke(0); dut.capture.dacAddress.poke(0)
      dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
      val reader = new CaptureReader(dut, dut.capture, true, line => { trace.write(line); trace.write("\n") })
      events.foreach { event =>
        reader.runTo(event.cycle * 12 - 1)
        dut.io.bus.address.poke(event.address)
        if (event.op == "W") { dut.io.bus.writeData.poke(event.data); dut.io.bus.write.poke(true) }
        else {
          dut.io.bus.read.poke(true)
          val mask = dut.io.bus.readMask.peek().litValue.toInt & event.mask
          assert((dut.io.bus.readData.peek().litValue.toInt & mask) == (event.data & mask),
            s"status mismatch at CPU cycle ${event.cycle}")
        }
        reader.runTo(event.cycle * 12)
        dut.io.bus.write.poke(false); dut.io.bus.read.poke(false)
      }
      reader.runTo(end)
      // A DAC event is captured two clocks after its CPU edge: one for the
      // mixer ROM, one for the recorder. Drain through that latency so events
      // at or before end are included; later DAC events are not captured yet.
      // The next PCM deadline is hundreds of clocks away, preserving count.
      reader.runTo(end + 2)
      assert(reader.samples.size == count)
      val pcm = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
      reader.samples.foreach(pcm.putShort)
      Files.write(Paths.get(stem.toString + ".s16le"), pcm.array())
      val wav = ByteBuffer.allocate(44 + pcm.capacity()).order(ByteOrder.LITTLE_ENDIAN)
      def tag(s: String): Unit = { wav.put(s.getBytes(StandardCharsets.US_ASCII)); () }
      tag("RIFF"); wav.putInt(36 + pcm.capacity()); tag("WAVE"); tag("fmt ")
      wav.putInt(16); wav.putShort(1.toShort); wav.putShort(1.toShort)
      wav.putInt(48000); wav.putInt(96000); wav.putShort(2.toShort); wav.putShort(16.toShort)
      tag("data"); wav.putInt(pcm.capacity()); wav.put(pcm.array())
      Files.write(Paths.get(stem.toString + ".wav"), wav.array())
      println(s"Rendered $count signed 48 kHz PCM samples to $stem.wav")
      reader.samples.toVector
    } finally trace.close()
  }
}

/** Optional positional arguments: trace.csv sample-count output-stem. */
object AudioRender extends ChiselSim {
  def main(args: Array[String]): Unit = {
    require(args.length <= 3, "usage: AudioRender [trace.csv [sample-count [output-stem]]]")
    val events = if (args.isEmpty) BusEvents.demo else BusEvents.read(Paths.get(args(0)))
    val count = if (args.length > 1) args(1).toInt else 48000
    val stem = if (args.length > 2) args(2) else if (args.isEmpty) "generated/audio/apu-demo" else "generated/audio/trace"
    simulate(new AudioHarness, settings = AudioSimulation.settings[AudioHarness]) { dut =>
      dut.io.dma.accept.poke(false); dut.io.dma.data.poke(0)
      AudioRendering.render(dut, events, count, Paths.get(stem))
    }
  }
}
