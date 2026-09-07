package famisoc.apu

import chisel3._

/** Standalone master-clock APU. Bus transactions are sampled on cpuEnable.
  * PCM has no backpressure: a consumer must accept each valid sample or use a FIFO.
  */
class ApuSynth extends Module {
  val io = IO(new Bundle {
    val bus = new ApuBus
    val cpuEnable = Output(Bool())
    val irq = Output(Bool())
    val debug = Output(new ApuDebug)
    val mixed = Output(UInt(16.W))
    val pcmValid = Output(Bool())
    val pcm = Output(SInt(16.W))
  })
  val divider = RegInit(0.U(4.W))
  divider := Mux(divider === 11.U, 0.U, divider + 1.U)
  io.cpuEnable := divider === 11.U && !reset.asBool
  val core = Module(new ApuCore)
  core.io.cpuEnable := io.cpuEnable
  core.io.bus <> io.bus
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
  pcm.io.cpuEnable := io.cpuEnable
  pcm.io.level := mixer.io.level
  io.pcmValid := pcm.io.valid
  io.pcm := pcm.io.sample
}
