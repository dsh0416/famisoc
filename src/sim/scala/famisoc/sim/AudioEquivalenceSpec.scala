package famisoc.sim

import chisel3._
import chisel3.util._
import chisel3.simulator.scalatest.ChiselSim
import famisoc.apu._
import org.scalatest.flatspec.AnyFlatSpec

/** The pre-ROM mixer implementation, kept independent of NonlinearMixer. */
class LegacyCombinationalMixer extends Module {
  val io = IO(new Bundle {
    val levels = Input(UInt(23.W))
    val level = Output(UInt(16.W))
  })
  val pulse1 = io.levels(3, 0)
  val pulse2 = io.levels(7, 4)
  val triangle = io.levels(11, 8)
  val noise = io.levels(15, 12)
  val dmc = io.levels(22, 16)
  val pulse = VecInit(AudioTables.pulse.map(_.U(16.W)))(pulse1 +& pulse2)
  val index = (triangle * AudioTables.triangleWeight.U +&
    noise * AudioTables.noiseWeight.U +& dmc * AudioTables.dmcWeight.U)(9, 0)
  val tnd = VecInit(AudioTables.tnd.map(_.U(16.W)))(index)
  io.level := pulse + tnd
}

/** Exercise the public one-clock contract and sampling at the native/core cadences.
  * This deliberately has no PCM filter: its rational clock requires cadence 12.
  */
class MixerCadenceEquivalence(cadence: Int) extends Module {
  require(cadence >= 2)
  val io = IO(new Bundle {
    val samples = Output(UInt(32.W))
    val level = Output(UInt(16.W))
  })
  val phase = RegInit(0.U(log2Ceil(cadence).W))
  val enable = phase === (cadence - 1).U
  phase := Mux(enable, 0.U, phase + 1.U)
  // x^23 + x^18 + 1 drives varied combinations of all five channel inputs.
  val levels = RegInit(1.U(23.W))
  val samples = RegInit(0.U(32.W))
  when(enable) {
    levels := Cat(levels(21, 0), levels(22) ^ levels(17))
    samples := samples + 1.U
  }
  val mixer = Module(new NonlinearMixer)
  mixer.io.pulse1 := levels(3, 0); mixer.io.pulse2 := levels(7, 4)
  mixer.io.triangle := levels(11, 8); mixer.io.noise := levels(15, 12)
  mixer.io.dmc := levels(22, 16)
  val reference = Module(new LegacyCombinationalMixer)
  reference.io.levels := levels
  val expected = RegNext(reference.io.level, 0.U(16.W))
  val initialized = RegNext(!reset.asBool, false.B)
  when(initialized) {
    assert(mixer.io.level === expected, "mixer did not preserve exactly one master-clock latency")
    when(enable) {
      assert(mixer.io.level === reference.io.level, "mixer changed the level consumed at a CPU edge")
    }
  }
  io.samples := samples
  io.level := mixer.io.level
}

/** Real ApuAudio versus its old combinational mixer feeding an independent PCM.
  * Both see exactly the same APU DACs, including register and DMC DMA events.
  * Assertions run every master clock, without host polling each PCM deadline.
  */
class AudioEquivalenceHarness extends Module {
  val io = IO(new Bundle {
    val bus = new ApuBus
    val dmaReady = Input(Bool())
    val dmaPending = Output(Bool())
    val dmaTransfers = Output(UInt(32.W))
    val masterCycles = Output(UInt(32.W))
    val pcmSamples = Output(UInt(32.W))
    val nonzeroSamples = Output(UInt(32.W))
    val changes = Output(Vec(5, UInt(32.W)))
    val sawIrq = Output(Bool())
    val mixed = Output(UInt(16.W))
  })
  val timing = Module(new famisoc.NtscTiming)
  val audio = Module(new ApuAudio)
  audio.io.cpuEnable := timing.io.cpuEnable
  audio.io.bus <> io.bus
  val master = RegInit(0.U(32.W))
  val cpuCycles = RegInit(0.U(32.W))
  master := master + 1.U
  when(timing.io.cpuEnable) { cpuCycles := cpuCycles + 1.U }
  // Deterministic variable-delay DMA completion; every accepted transfer is
  // a CPU edge, and the byte pattern exercises both rising/falling DMC steps.
  val dmaAccept = io.dmaReady && timing.io.cpuEnable &&
    audio.io.dma.request && cpuCycles(1, 0) === 2.U
  audio.io.dma.accept := dmaAccept
  audio.io.dma.data := audio.io.dma.address(7, 0) ^ cpuCycles(7, 0) ^ "ha5".U
  val transfers = RegInit(0.U(32.W))
  when(dmaAccept) { transfers := transfers + 1.U }
  io.dmaPending := audio.io.dma.request
  io.dmaTransfers := transfers
  io.masterCycles := master

  val levels = Cat(audio.io.debug.dmc, audio.io.debug.noise,
    audio.io.debug.triangle, audio.io.debug.pulse2, audio.io.debug.pulse1)
  val referenceMixer = Module(new LegacyCombinationalMixer)
  referenceMixer.io.levels := levels
  val referencePcm = Module(new Pcm48k)
  referencePcm.io.cpuEnable := timing.io.cpuEnable
  referencePcm.io.level := referenceMixer.io.level
  val previousLevels = RegNext(levels, 0.U(23.W))
  val expectedMixed = RegNext(referenceMixer.io.level, 0.U(16.W))
  val previousEnable = RegNext(timing.io.cpuEnable, false.B)
  val initialized = RegNext(!reset.asBool, false.B)
  val changes = RegInit(VecInit(Seq.fill(5)(0.U(32.W))))
  val ranges = Seq((3, 0), (7, 4), (11, 8), (15, 12), (22, 16))
  when(initialized) {
    assert(audio.io.mixed === expectedMixed, "integrated mixed output lost its one-clock contract")
    when(!previousEnable) {
      assert(levels === previousLevels, "APU DAC changed between CPU-enable edges")
    }
    when(timing.io.cpuEnable) {
      assert(audio.io.mixed === referenceMixer.io.level, "PCM input differs on CPU sampling edge")
    }
    for (((hi, lo), channel) <- ranges.zipWithIndex) {
      when(levels(hi, lo) =/= previousLevels(hi, lo)) { changes(channel) := changes(channel) + 1.U }
    }
  }
  assert(audio.io.pcmValid === referencePcm.io.valid, "synchronous mixer moved a PCM deadline")
  when(referencePcm.io.valid) {
    assert(audio.io.pcm === referencePcm.io.sample, "synchronous mixer changed a PCM sample")
  }
  val samples = RegInit(0.U(32.W))
  val nonzero = RegInit(0.U(32.W))
  val sawIrq = RegInit(false.B)
  when(audio.io.pcmValid) {
    samples := samples + 1.U
    when(audio.io.pcm =/= 0.S) { nonzero := nonzero + 1.U }
  }
  when(audio.io.irq) { sawIrq := true.B }
  io.pcmSamples := samples; io.nonzeroSamples := nonzero
  io.changes := changes; io.sawIrq := sawIrq; io.mixed := audio.io.mixed
}

class AudioEquivalenceSpec extends AnyFlatSpec with ChiselSim {
  for (cadence <- Seq(3, 12)) {
    "Synchronous nonlinear mixer" should s"preserve the CPU sample at cadence $cadence and reset its pipeline" in {
      simulate(new MixerCadenceEquivalence(cadence),
        settings = AudioSimulation.settings[MixerCadenceEquivalence]) { dut =>
        def restart(): Unit = {
          dut.reset.poke(true); dut.clock.step(2)
          dut.io.level.expect(0)
          dut.reset.poke(false)
        }
        restart()
        dut.clock.step(cadence * 65536)
        dut.io.samples.expect(65536)
        restart()
        dut.clock.step(cadence * 1024)
        dut.io.samples.expect(1024)
      }
    }
  }

  "Integrated APU audio" should "keep every PCM sample and deadline with channel writes, DMA and warm resets" in {
    simulate(new AudioEquivalenceHarness,
      settings = AudioSimulation.settings[AudioEquivalenceHarness]) { dut =>
      def restart(): Unit = {
        dut.io.bus.address.poke(0); dut.io.bus.writeData.poke(0)
        dut.io.bus.write.poke(false); dut.io.bus.read.poke(false)
        dut.io.dmaReady.poke(true)
        dut.reset.poke(true); dut.clock.step(2)
        dut.io.mixed.expect(0)
        dut.reset.poke(false)
      }
      def advance(cycles: Int): Unit = dut.clock.step(cycles * 12)
      def write(address: Int, data: Int): Unit = {
        dut.io.bus.address.poke(address); dut.io.bus.writeData.poke(data)
        dut.io.bus.write.poke(true); advance(1); dut.io.bus.write.poke(false)
      }
      def startChannels(): Unit = {
        write(0x4015, 0x0f)
        for ((base, period) <- Seq((0x4000, 8), (0x4004, 17))) {
          write(base, 0xbf); write(base + 1, 8)
          write(base + 2, period); write(base + 3, 0x08)
        }
        write(0x4008, 0x81); write(0x400a, 3); write(0x400b, 0x08)
        write(0x400c, 0x3f); write(0x400e, 0); write(0x400f, 0x08)
        write(0x4017, 0xc0) // Immediate quarter/half events start triangle/envelopes.
        write(0x4010, 0x8f); write(0x4011, 64)
        write(0x4012, 0xff); write(0x4013, 4) // 65 bytes cross $ffff -> $8000.
        write(0x4015, 0x1f)
      }
      restart(); startChannels(); advance(1000)
      // A write outside cpuEnable must not change the DAC, even for $4011.
      dut.io.bus.address.poke(0x4011); dut.io.bus.writeData.poke(127)
      dut.io.bus.write.poke(true); dut.clock.step(1)
      dut.io.bus.write.poke(false); dut.clock.step(11)
      for (level <- Seq(0, 127, 1, 126, 64)) write(0x4011, level)
      advance(34000)
      assert(dut.io.dmaTransfers.peek().litValue >= 65, "DMC sample did not complete")
      dut.io.sawIrq.expect(true)
      for (channel <- 0 until 5)
        assert(dut.io.changes(channel).peek().litValue > 10, s"channel $channel was not exercised")
      assert(dut.io.pcmSamples.peek().litValue > 900, "too few PCM deadlines checked")
      assert(dut.io.nonzeroSamples.peek().litValue > 800, "PCM comparison was mostly silent")

      // Change envelope/mode/length behavior, then leave DMA pending for reset.
      write(0x4000, 0x20); write(0x4003, 0x08)
      write(0x400c, 0x23); write(0x400e, 0x83); write(0x400f, 0x08)
      write(0x4017, 0); advance(30000)
      write(0x4015, 0); advance(100)
      dut.io.dmaReady.poke(false)
      write(0x4010, 0x4f); write(0x4013, 0); write(0x4015, 0x1f)
      advance(100); dut.io.dmaPending.expect(true)
      // Reset 30 clocks into the next PCM request, while its FIR MAC is busy.
      val current = dut.io.masterCycles.peek().litValue.toLong
      val nextRequest = ((current * 88 / 39375 + 1) * 39375 + 87) / 88
      dut.clock.step((nextRequest + 30 - current).toInt)
      restart(); startChannels(); advance(35000)
      assert(dut.io.pcmSamples.peek().litValue > 900)
      assert(dut.io.nonzeroSamples.peek().litValue > 800)
      assert(dut.io.dmaTransfers.peek().litValue >= 65)
      info("Every PCM value/deadline matched the old mixer through all five DACs, DMA and an in-flight warm reset")
    }
  }
}
