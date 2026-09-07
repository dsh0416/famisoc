package famisoc.sim

import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.flatspec.AnyFlatSpec

class PcmSpec extends AnyFlatSpec with ChiselSim {
  "PCM RTL" should "preserve exact deadlines, remove DC and reject out-of-band input" in {
    simulate(new PcmHarness, settings = AudioSimulation.settings[PcmHarness]) { dut =>
      val captures = scala.collection.mutable.ArrayBuffer.empty[Vector[Short]]
      def measure(frequency: Double): Double = {
        dut.stimulus.poke(0); dut.capture.pcmAddress.poke(0); dut.capture.dacAddress.poke(0)
        dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
        val reader = new CaptureReader(dut, dut.capture, false)
        val end = AudioClock.deadline(3000) + 1
        val batchSize = PcmHarness.batchSize
        var cpu = 0L
        while (reader.master < end) {
          val bytes = new Array[Byte](batchSize * 2)
          for (i <- 0 until batchSize) {
            val input = 16384 + (if (frequency == 0) 0 else
              10000 * math.sin(2 * math.Pi * frequency * (cpu + i) / (19687500.0 / 11)))
            val level = math.round(input).toInt
            bytes(bytes.length - 1 - 2 * i) = level.toByte
            bytes(bytes.length - 2 - 2 * i) = (level >> 8).toByte
          }
          dut.stimulus.poke(BigInt(1, bytes))
          reader.runTo(math.min(end, reader.master + batchSize * 12))
          cpu += batchSize
        }
        reader.drain(); assert(reader.samples.size == 3000)
        captures += reader.samples.toVector
        val settled = reader.samples.drop(1500).map(_.toDouble)
        val mean = settled.sum / settled.size
        val rms = math.sqrt(settled.map(s => s * s).sum / settled.size)
        if (frequency == 0) assert(math.abs(mean) <= 2 && rms <= 2, "DC blocker did not settle")
        println(s"PCM input $frequency Hz: RMS=$rms, mean=$mean")
        rms
      }
      measure(0)
      val pass = measure(1000); val stop = measure(30000)
      val rejection = 20 * math.log10(math.max(stop, 0.0001) / pass)
      assert(pass >= 6800 && pass <= 7200, s"1 kHz RMS $pass")
      assert(rejection <= -45, s"30 kHz rejection $rejection dB")
      // The next request occurs 317/318 clocks after the last captured sample.
      // Reset during its MAC, with a full, wrapped RAM containing the 30 kHz tone.
      dut.clock.step(330)
      measure(0)
      assert(captures.last == captures.head, "PCM reset leaked old RAM contents or an in-flight sample")
      info(s"Exact 48 kHz deadlines and 129-master-clock latency; 1 kHz RMS=$pass, 30 kHz rejection=$rejection dB")
    }
  }
}
