package famisoc.apu

import chisel3._
import chisel3.util._

object AudioTables {
  val scale = 32767.0
  val pulse: Seq[Int] = (0 to 30).map { p =>
    if (p == 0) 0 else math.round(scale * 95.88 / (8128.0 / p + 100)).toInt
  }
  // Full 15-bit address LUT: no 3*T + 2*N + D approximation.
  val tnd: Seq[Int] = (0 until 32768).map { address =>
    val triangle = (address >> 11) & 15
    val noise = (address >> 7) & 15
    val dmc = address & 127
    val conductance = triangle / 8227.0 + noise / 12241.0 + dmc / 22638.0
    if (conductance == 0) 0 else math.round(scale * 159.79 / (1.0 / conductance + 100)).toInt
  }
  val taps = 128
  val phases = 65
  val coefficientBits = 18
  val coefficientScale = 1 << coefficientBits
  val intermediateRate = (236250000.0 / 11.0) / 12.0 / 8.0
  val cutoffHz = 18000.0
  // Fractional delay includes a small negative phase when a PCM deadline lands
  // just before the most recent CIC sample. Round each phase to unity DC gain.
  val fir: Seq[Int] = (0 until phases).flatMap { phase =>
    val fraction = (phase - 1) / 64.0
    val unscaled = (0 until taps).map { k =>
      val x = k + fraction - (taps - 1) / 2.0
      val cutoff = cutoffHz / intermediateRate
      val sinc = if (math.abs(x) < 1e-12) 2 * cutoff
        else math.sin(2 * math.Pi * cutoff * x) / (math.Pi * x)
      val window = 0.42 - 0.5 * math.cos(2 * math.Pi * k / (taps - 1)) +
        0.08 * math.cos(4 * math.Pi * k / (taps - 1))
      sinc * window
    }
    val gain = unscaled.sum
    val quantized = unscaled.map(c => math.round(c / gain * coefficientScale).toInt).toArray
    quantized(taps / 2) += coefficientScale - quantized.sum
    quantized.toSeq
  }
  val highPassAlpha = math.round(math.exp(-2 * math.Pi * 90.0 / 48000) * (1 << 20)).toInt
}

/** Published NES nonlinear DAC model, rounded to a positive Q15 full-scale value. */
class NonlinearMixer extends Module {
  val io = IO(new Bundle {
    val pulse1 = Input(UInt(4.W))
    val pulse2 = Input(UInt(4.W))
    val triangle = Input(UInt(4.W))
    val noise = Input(UInt(4.W))
    val dmc = Input(UInt(7.W))
    val level = Output(UInt(16.W))
  })
  val pulse = VecInit(AudioTables.pulse.map(_.U(16.W)))(io.pulse1 +& io.pulse2)
  val tnd = VecInit(AudioTables.tnd.map(_.U(16.W)))(Cat(io.triangle, io.noise, io.dmc))
  io.level := pulse + tnd
}

/** NTSC master clock -> 48 kHz PCM, independent of APU register logic.
  *
  * CIC3 /8 at CPU rate removes ultrasonic images before a 128-tap Blackman
  * fractional-delay FIR. One shared MAC runs at the master clock. A phase
  * accumulator schedules exact rational 48 kHz deadlines, followed by a fixed
  * processing latency. A 90 Hz DC blocker produces signed, saturated PCM.
  */
class Pcm48k extends Module {
  val io = IO(new Bundle {
    val cpuEnable = Input(Bool()) // exactly one in twelve master clocks
    val level = Input(UInt(16.W))
    val valid = Output(Bool())
    val sample = Output(SInt(16.W))
  })
  val i1 = RegInit(0.U(32.W))
  val i2 = RegInit(0.U(32.W))
  val i3 = RegInit(0.U(32.W))
  val z1 = RegInit(0.U(32.W))
  val z2 = RegInit(0.U(32.W))
  val z3 = RegInit(0.U(32.W))
  val divide = RegInit(0.U(3.W))
  val history = RegInit(VecInit(Seq.fill(AudioTables.taps)(0.U(16.W))))
  val decimate = io.cpuEnable && divide === 7.U
  when(io.cpuEnable) {
    val n1 = (i1 + io.level)(31, 0)
    val n2 = (i2 + n1)(31, 0)
    val n3 = (i3 + n2)(31, 0)
    i1 := n1; i2 := n2; i3 := n3
    divide := divide + 1.U
    when(decimate) {
      val d1 = (n3 - z1)(31, 0)
      val d2 = (d1 - z2)(31, 0)
      val d3 = (d2 - z3)(31, 0)
      z1 := n3; z2 := d1; z3 := d2
      history(0) := (d3 >> 9)(15, 0) // CIC DC gain = 8^3.
      for (k <- 1 until AudioTables.taps) { history(k) := history(k - 1) }
    }
  }

  // 48,000 / (236,250,000/11) = 88/39,375, without rounded clock constants.
  val ratePhase = RegInit(0.U(16.W))
  val nextRatePhase = ratePhase +& 88.U
  val request = nextRatePhase >= 39375.U
  val residue = nextRatePhase - 39375.U
  ratePhase := Mux(request, residue, nextRatePhase)
  val age = RegInit(0.U(7.W))
  val nextAge = Mux(decimate, 0.U, age + 1.U)
  age := nextAge
  val pending = RegNext(request, false.B)
  val requestPhase = RegInit(0.U(7.W))
  when(request) {
    // 96 master clocks/CIC sample, 64 fractional phases: 96*88/64=132.
    requestPhase := (nextAge * 88.U + 132.U - residue) / 132.U
  }
  val snapshot = Reg(Vec(AudioTables.taps, UInt(16.W)))
  val filterPhase = RegInit(0.U(7.W))
  val tap = RegInit(0.U(7.W))
  val busy = RegInit(false.B)
  val accumulator = RegInit(0.S(48.W))
  val previousInput = RegInit(0.S(40.W))
  val dcState = RegInit(0.S(40.W))
  val pcm = RegInit(0.S(16.W))
  val valid = RegInit(false.B)
  valid := false.B
  when(pending) {
    assert(!busy, "PCM MAC missed a sample deadline")
    assert(requestPhase < AudioTables.phases.U, "PCM phase out of range")
    snapshot := history
    filterPhase := requestPhase
    tap := 0.U
    accumulator := 0.S
    busy := true.B
  }
  val coefficient = VecInit(AudioTables.fir.map(_.S(20.W)))(Cat(filterPhase, tap))
  val product = Cat(0.U(1.W), snapshot(tap)).asSInt * coefficient
  val sum = accumulator + product
  when(busy) {
    accumulator := sum
    tap := tap + 1.U
    when(tap === (AudioTables.taps - 1).U) {
      val filtered = (sum + (1 << (AudioTables.coefficientBits - 1)).S) >> AudioTables.coefficientBits
      val inputQ8 = filtered << 8
      val dcNext = inputQ8 - previousInput + ((dcState * AudioTables.highPassAlpha.S(21.W)) >> 20)
      val output = dcNext >> 8
      previousInput := inputQ8
      dcState := dcNext
      pcm := Mux(output > 32767.S, 32767.S, Mux(output < (-32768).S, (-32768).S, output))
      valid := true.B
      busy := false.B
    }
  }
  io.valid := valid
  io.sample := pcm
}
