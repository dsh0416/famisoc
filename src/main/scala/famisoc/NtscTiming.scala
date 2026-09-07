package famisoc

import chisel3._

/** Common master-clock enables, independent of CPU requests or future stalls. */
class NtscTiming extends Module {
  val io = IO(new Bundle {
    val cpuEnable = Output(Bool())
    val cpuPrepare = Output(Bool())
    val ppuEnable = Output(Bool())
    val apuEnable = Output(Bool())
  })
  val phase = RegInit(0.U(4.W))
  phase := Mux(phase === 11.U, 0.U, phase + 1.U)
  io.cpuEnable := !reset.asBool && phase === 11.U
  io.cpuPrepare := !reset.asBool && phase === 5.U
  io.ppuEnable := !reset.asBool && (phase === 3.U || phase === 7.U || phase === 11.U)
  io.apuEnable := io.cpuEnable
}
