package famisoc.apu

import chisel3._

/** Shared APU/audio path with a system-supplied CPU enable.
  * Enable must pulse every 12 master clocks, independently of CPU bus activity.
  * PCM has no backpressure: a consumer must accept each valid sample or use a FIFO.
  */
class ApuAudio(configurable: Boolean = false) extends Module {
  val power = if (configurable) Some(IO(Input(new famisoc.PowerOn))) else None
  val io = IO(new Bundle {
    val bus = new ApuBus
    val cpuEnable = Input(Bool())
    val irq = Output(Bool())
    val debug = Output(new ApuDebug)
    val mixed = Output(UInt(16.W))
    val pcmValid = Output(Bool())
    val pcm = Output(SInt(16.W))
    val dma = new DmcMemoryPort
  })
  val core = Module(new ApuCore(configurable))
  power.foreach(cfg => core.power.get := cfg)
  core.io.cpuEnable := io.cpuEnable
  core.io.bus <> io.bus
  io.dma <> core.io.dma
  io.debug := core.io.debug
  io.irq := core.io.irq
  val mixer = Module(new NonlinearMixer)
  mixer.io.pulse1 := core.io.debug.pulse1
  mixer.io.pulse2 := core.io.debug.pulse2
  mixer.io.triangle := core.io.debug.triangle
  mixer.io.noise := core.io.debug.noise
  mixer.io.dmc := core.io.debug.dmc
  io.mixed := mixer.io.level
  val pcm = Module(new Pcm48k)
  // DAC registers change only on cpuEnable. The synchronous mixer settles on
  // the following master clock, well before the next enable twelve clocks later.
  // Keep PCM's enable unchanged: it consumes the same pre-edge DAC value as the
  // original combinational mixer, including coincident APU writes and DMC ticks.
  pcm.io.cpuEnable := io.cpuEnable
  pcm.io.level := mixer.io.level
  io.pcmValid := pcm.io.valid
  io.pcm := pcm.io.sample
}

/** Standalone audio wrapper, retaining the original public interface. */
class ApuSynth extends Module {
  val io = IO(new Bundle {
    val bus = new ApuBus
    val cpuEnable = Output(Bool())
    val irq = Output(Bool())
    val debug = Output(new ApuDebug)
    val mixed = Output(UInt(16.W))
    val pcmValid = Output(Bool())
    val pcm = Output(SInt(16.W))
    val dma = new DmcMemoryPort
  })
  val timing = Module(new famisoc.NtscTiming)
  val audio = Module(new ApuAudio)
  io.cpuEnable := timing.io.cpuEnable
  audio.io.cpuEnable := io.cpuEnable
  audio.io.bus <> io.bus
  io.dma <> audio.io.dma
  io.irq := audio.io.irq
  io.debug := audio.io.debug
  io.mixed := audio.io.mixed
  io.pcmValid := audio.io.pcmValid
  io.pcm := audio.io.pcm
}
