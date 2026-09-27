package famisoc.apu

import chisel3._

/** NTSC CPU-cycle timeline. The first enabled edge after cold reset is cycle 1.
  * cpuPhase=false denotes a pulse-timer/APU edge for $4017 delay alignment.
  */
class FrameCounter extends Module {
  val io = IO(new Bundle {
    val cpuEnable = Input(Bool())
    val cpuPhase = Input(Bool())
    val write = Input(Bool())
    val data = Input(UInt(8.W))
    val readStatus = Input(Bool())
    val quarter = Output(Bool())
    val half = Output(Bool())
    val irq = Output(Bool())
    val status = Output(Bool())
  })
  val cycle = RegInit(0.U(16.W))
  val fiveStep = RegInit(false.B)
  val inhibit = RegInit(false.B)
  val irq = RegInit(false.B)
  val pendingMode = RegInit(false.B)
  val delay = RegInit(0.U(3.W))
  val previousTick = RegInit(false.B)
  val clearPending = RegInit(false.B)
  val applyWrite = delay === 1.U
  val half = cycle === 14912.U || Mux(fiveStep, cycle === 37280.U, cycle === 29828.U)
  val quarter = half || cycle === 7456.U || cycle === 22370.U
  // Adjacent quarter/half events share the hardware frame clock pulse.
  val immediate = applyWrite && pendingMode && !previousTick && !quarter
  io.quarter := io.cpuEnable && !reset.asBool && (quarter || immediate)
  io.half := io.cpuEnable && !reset.asBool && (half || immediate)
  val irqEvent = !fiveStep && cycle >= 29827.U && cycle <= 29829.U
  when(io.cpuEnable) {
    previousTick := io.quarter
    cycle := cycle + 1.U
    when(Mux(fiveStep, cycle === 37281.U, cycle === 29829.U)) { cycle := 0.U }
    when(io.readStatus) { clearPending := true.B }
    // The status read schedules an acknowledgement at the next put boundary.
    // Consecutive get/put reads therefore both observe the asserted flag.
    when(io.cpuPhase && (io.readStatus || clearPending)) { irq := false.B; clearPending := false.B }
    // Setting an IRQ on the read edge wins; another status read is required.
    when(irqEvent && !inhibit) { irq := true.B }
    when(delay =/= 0.U) { delay := delay - 1.U }
    when(applyWrite) { fiveStep := pendingMode; cycle := 0.U }
    when(io.write) {
      pendingMode := io.data(7)
      // Requests arrive at the end of M2. Count the intervening whole cycles;
      // the APU event must already be visible to a read on the reset cycle.
      delay := Mux(io.cpuPhase, 2.U, 3.U)
      inhibit := io.data(6)
      when(io.data(6)) { irq := false.B }
    }
  }
  val irqLine = chisel3.util.RegEnable(irq && !inhibit, false.B, io.cpuEnable)
  io.irq := irqLine && !inhibit
  // IRQ inhibition gates the CPU line, but the frame sequencer's internal
  // flag is still visible for the first two cycles of the three-cycle pulse.
  io.status := irq || (!fiveStep && cycle >= 29828.U && cycle <= 29829.U)
}
