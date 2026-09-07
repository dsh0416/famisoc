package famisoc.apu

import chisel3._
import chisel3.util._
import chisel3.util.experimental.loadMemoryFromFileInline
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}

object AudioTables {
  val scale = 32767.0
  val pulse: Seq[Int] = (0 to 30).map { p =>
    if (p == 0) 0 else math.round(scale * 95.88 / (8128.0 / p + 100)).toInt
  }
  // Quantize the three DAC conductances onto one calibrated axis.  This keeps
  // the nonlinear DMC bias interaction while reducing the hardware LUT from
  // 32768 to 981 entries.  Across all input combinations the worst Q15 error
  // against the published three-term equation is 137 (0.42% of full scale).
  val triangleWeight = 14
  val noiseWeight = 9
  val dmcWeight = 5
  val tndConductanceScale = 113200.0
  def tndIndex(triangle: Int, noise: Int, dmc: Int): Int =
    triangleWeight * triangle + noiseWeight * noise + dmcWeight * dmc
  val tndMaxIndex = tndIndex(15, 15, 127)
  val tnd: Seq[Int] = (0 to tndMaxIndex).map { index =>
    val conductance = index / tndConductanceScale
    if (conductance == 0) 0 else math.round(scale * 159.79 / (1.0 / conductance + 100)).toInt
  }
  val taps = 128
  val phases = 64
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

  // Materialized during elaboration; absolute paths also work in simulator workdirs.
  def firFile: String = {
    val path = Paths.get("generated", "rom", "pcm-fir.hex").toAbsolutePath.normalize()
    Files.createDirectories(path.getParent)
    val contents = fir.map(c => f"${c & 0xfffff}%05x").mkString("", "\n", "\n")
    Files.write(path, contents.getBytes(StandardCharsets.US_ASCII))
    path.toString.replace('\\', '/')
  }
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
  val tndIndex = (io.triangle * AudioTables.triangleWeight.U +&
    io.noise * AudioTables.noiseWeight.U +& io.dmc * AudioTables.dmcWeight.U)(9, 0)
  val tnd = VecInit(AudioTables.tnd.map(_.U(16.W)))(tndIndex)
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
  // 128 extra slots keep the captured window intact during the 128-cycle MAC.
  // Only two CIC writes can occur during that interval (one every 96 clocks).
  val history = SyncReadMem(256, UInt(16.W))
  val writePointer = RegInit(0.U(8.W))
  val historyCount = RegInit(0.U(8.W))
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
      history.write(writePointer, (d3 >> 9)(15, 0)) // CIC DC gain = 8^3.
      writePointer := writePointer + 1.U
      when(historyCount < AudioTables.taps.U) { historyCount := historyCount + 1.U }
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
  val calculatedRequestPhase = (nextAge * 88.U + 132.U - residue) / 132.U
  when(request) {
    // 96 master clocks/CIC sample, 64 fractional phases: 96*88/64=132.
    // The rounded expression can produce phase 64 immediately before the
    // next CIC sample.  Merge that endpoint into phase 63 so the 128-tap ROM
    // is exactly 8192 words and maps efficiently onto FPGA block RAM.
    requestPhase := Mux(calculatedRequestPhase >= AudioTables.phases.U,
      (AudioTables.phases - 1).U, calculatedRequestPhase)
  }
  val windowHead = Reg(UInt(8.W))
  val windowCount = Reg(UInt(8.W))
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
    windowHead := writePointer - 1.U
    windowCount := historyCount
    filterPhase := requestPhase
    tap := 0.U
    accumulator := 0.S
    busy := true.B
  }
  // Issue tap 0 at pending, then prefetch the following tap while consuming
  // the current one. Synchronous RAM/ROM latency does not extend PCM deadlines.
  val readEnable = pending || (busy && tap =/= (AudioTables.taps - 1).U)
  val readTap = Mux(pending, 0.U(7.W), tap + 1.U)
  val readHead = Mux(pending, writePointer - 1.U, windowHead)
  val readCount = Mux(pending, historyCount, windowCount)
  val readAddress = (readHead - readTap)(7, 0)
  val initialized = RegNext(readEnable && readTap < readCount, false.B)
  val storedSample = history.read(readAddress, readEnable)
  val sample = Mux(initialized, storedSample, 0.U(16.W))
  when(readEnable && readTap < readCount && decimate) {
    assert(readAddress =/= writePointer, "PCM history overwritten during MAC")
  }
  val coefficients = SyncReadMem(AudioTables.fir.size, SInt(20.W))
  loadMemoryFromFileInline(coefficients, AudioTables.firFile)
  val coefficient = coefficients.read(Cat(Mux(pending, requestPhase, filterPhase), readTap), readEnable)
  val product = Cat(0.U(1.W), sample).asSInt * coefficient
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
