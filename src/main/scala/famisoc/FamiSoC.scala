package famisoc

import chisel3._

/** NTSC SoC timing shell; instruction execution and PPU are not connected yet.
  * The standalone audio implementation is available as apu.ApuSynth.
  *
  * The input clock is the NTSC master clock. All future logic stays in this
  * clock domain and advances on enables, rather than fabric-generated clocks.
  */
class FamiSoC extends Module {
  val io = IO(new Bundle {
    val cpuEnable = Output(Bool())
    val ppuEnable = Output(Bool())
    val apuEnable = Output(Bool())
  })

  private val masterPhase = RegInit(0.U(4.W))
  masterPhase := Mux(masterPhase === 11.U, 0.U, masterPhase + 1.U)

  // Reset defines a deterministic initial phase; pulses are sampled on edges.
  io.cpuEnable := !reset.asBool && masterPhase === 11.U
  io.ppuEnable := !reset.asBool && (
    masterPhase === 3.U || masterPhase === 7.U || masterPhase === 11.U
  )
  // APU logic observes every CPU cycle and implements channel-specific divides.
  io.apuEnable := io.cpuEnable
}
