package famisoc

import circt.stage.ChiselStage
import famisoc.apu._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class ApuSpec extends AnyFlatSpec with Matchers {
  "ApuCore" should "elaborate independently of CPU execution and PCM" in {
    val rtl = ChiselStage.emitCHIRRTL(new ApuCore)
    rtl should include("module ApuCore")
    rtl should include("readMask")
  }

  "The PCM FIR" should "preserve DC and reject frequencies beyond the output Nyquist limit" in {
    for (coefficients <- AudioTables.fir.grouped(AudioTables.taps)) {
      coefficients.sum shouldBe AudioTables.coefficientScale
      for (hz <- Seq(24000.0, 30000.0, 48000.0, 80000.0)) {
        val w = 2 * math.Pi * hz / AudioTables.intermediateRate
        val real = coefficients.zipWithIndex.map { case (c, k) => c * math.cos(w * k) }.sum
        val imag = coefficients.zipWithIndex.map { case (c, k) => c * math.sin(w * k) }.sum
        val gain = math.hypot(real, imag) / AudioTables.coefficientScale
        withClue(s"FIR response at $hz Hz: ") { gain should be < 0.001 }
      }
    }
  }

  "The nonlinear mixer" should "retain DMC bias coupling and fit its output range" in {
    AudioTables.pulse.head shouldBe 0
    AudioTables.tnd.head shouldBe 0
    AudioTables.pulse.max + AudioTables.tnd.max should be <= 32767
    val triangleGainAtZero = AudioTables.tnd(15 << 11) - AudioTables.tnd(0)
    val triangleGainAtMax = AudioTables.tnd((15 << 11) | 127) - AudioTables.tnd(127)
    triangleGainAtMax should be < triangleGainAtZero
  }
}
