package famisoc

import chisel3._

/** Shared CPU phase machine. Raw master clock and compressed simulation both
  * sample PPU strobes on a dot edge. The split backend may retire one whole
  * cycle at once when no PPU transaction or interrupt can intervene. */
object CpuPhase {
  def apply(dot: Bool, reset: Bool, offset: UInt, late: Bool, fold: Bool = false.B): (Bool, Bool, Bool) = {
    val phase = RegInit(0.U(2.W))
    val delay = RegInit(offset)
    val active = !reset && delay === 0.U
    val first = active && phase === 0.U
    val prepare = active && dot && phase === late.asUInt
    val accept = active && dot && (phase === 2.U || fold)
    when(dot) {
      when(delay =/= 0.U) { delay := delay - 1.U }
        .otherwise { phase := Mux(accept, 0.U, phase + 1.U) }
    }
    (first, prepare, accept)
  }
}

class NtscTiming(configurable: Boolean = false) extends Module {
  val io = IO(new Bundle {
    val cpuEnable = Output(Bool())
    val cpuPrepare = Output(Bool())
    val ppuEnable = Output(Bool())
    val apuEnable = Output(Bool())
    val power = if (configurable) Some(Input(new PowerOn)) else None
  })
  val power = io.power.getOrElse(PowerOn.defaults)
  // On a Famicom, holding RESET does not stop the raster or its divider.
  val resetPpu = reset.asBool && power.resetPpu
  val subdot = withReset(resetPpu) { RegInit(0.U(2.W)) }
  subdot := subdot + 1.U
  io.ppuEnable := !resetPpu && subdot === 3.U
  val (_, prepare, accept) = CpuPhase(io.ppuEnable, reset.asBool, power.dotOffset, power.lateStrobe)
  io.cpuPrepare := prepare
  io.cpuEnable := accept
  io.apuEnable := accept
}
