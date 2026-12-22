package famisoc.apu

import chisel3._
import chisel3.util._

class DmcMemoryPort extends Bundle {
  val request = Output(Bool())
  val abort = Output(Bool())
  val address = Output(UInt(16.W))
  val accept = Input(Bool())
  val data = Input(UInt(8.W))
}

/** NTSC DMC: free-running divider/shifter, one-byte read buffer, memory
  * reader, loop/IRQ and the independent seven-bit output DAC. */
class Dmc extends Module {
  val io = IO(new Bundle {
    val cpuEnable = Input(Bool())
    val reloadOnReset = Input(Bool())
    val putCycle = Input(Bool())
    val bus = new ApuBus
    val memory = new DmcMemoryPort
    val active = Output(Bool())
    val irq = Output(Bool())
    val level = Output(UInt(7.W))
  })
  val control = RegInit(0.U(8.W))
  val sampleAddress = RegInit(0.U(8.W))
  val sampleLength = RegInit(0.U(8.W))
  val address = RegInit("hc000".U(16.W))
  val remaining = RegInit(0.U(12.W))
  val interrupt = RegInit(false.B)
  val buffer = RegInit(0.U(8.W))
  val full = RegInit(false.B)
  val shift = RegInit(0.U(8.W))
  val bits = RegInit(7.U(3.W))
  val silent = RegInit(true.B)
  val level = RegInit(0.U(7.W))
  val timer = RegInit(Mux(io.reloadOnReset, 0.U(8.W), 213.U(8.W)))
  val loadDelay = RegInit(0.U(3.W))
  val abortPending = RegInit(false.B)
  val abortPulse = RegInit(false.B)
  val extraFetch = RegInit(false.B)
  val requested = RegInit(false.B)
  val periods = VecInit(Seq(428,380,340,320,286,254,226,214,190,160,142,128,106,84,72,54).map(p => (p / 2 - 1).U(8.W)))
  def restart(): Unit = {
    address := Cat("b11".U(2.W), sampleAddress, 0.U(6.W))
    remaining := Cat(sampleLength, "b0001".U(4.W))
  }
  val requestReady = remaining =/= 0.U && !full && loadDelay === 0.U
  io.memory.request := requestReady || requested || abortPulse || extraFetch
  io.memory.abort := abortPulse
  io.memory.address := address
  when(io.cpuEnable) {
    abortPulse := false.B
    when(requestReady) { requested := true.B }
    when(loadDelay =/= 0.U) { loadDelay := loadDelay - 1.U }
    when(!io.putCycle) {
      when(timer === 0.U) {
        timer := periods(control(3, 0))
        when(!silent) {
          when(shift(0) && level <= 125.U) { level := level + 2.U }
            .elsewhen(!shift(0) && level >= 2.U) { level := level - 2.U }
        }
        shift := shift >> 1
        bits := bits - 1.U
        when(bits === 0.U) {
          abortPulse := abortPending
          abortPending := false.B
          silent := !full
          when(full) {
            shift := buffer; full := false.B
            // A newly enabled reader must still finish its $4015 load
            // delay, even when the old buffer empties on this output tick.
            when(remaining =/= 0.U && loadDelay === 0.U) { requested := true.B }
          }
        }
      }.otherwise { timer := timer - 1.U }
    }
    when(io.memory.accept) {
      requested := false.B
      extraFetch := false.B
      buffer := io.memory.data; full := true.B
      when(!io.putCycle && timer === 0.U && bits === 0.U) {
        shift := io.memory.data; silent := false.B; full := false.B
      }
      address := Mux(address === "hffff".U, "h8000".U, address + 1.U)
      when(remaining =/= 0.U) {
        remaining := remaining - 1.U
        when(remaining === 1.U) {
          when(control(6)) { restart() }
            .elsewhen(control(7)) { interrupt := true.B }
          when(!control(6) && bits === 0.U) {
            when(timer === 1.U) { abortPending := true.B }
            // Late 2A03G/H silicon can fetch the same final byte twice if
            // the sample ends on the output-unit reload APU cycle.
            when(timer === 0.U) { extraFetch := true.B; address := address }
          }
        }
      }
    }
    when(io.bus.write) {
      switch(io.bus.address) {
        is("h4010".U) { control := io.bus.writeData; when(!io.bus.writeData(7)) { interrupt := false.B } }
        is("h4011".U) { level := io.bus.writeData(6, 0) }
        is("h4012".U) { sampleAddress := io.bus.writeData }
        is("h4013".U) { sampleLength := io.bus.writeData }
        is("h4015".U) {
          interrupt := false.B
          when(!io.bus.writeData(4)) {
            remaining := 0.U
            when(remaining =/= 0.U && bits === 0.U &&
              Mux(io.putCycle, timer === 0.U, timer === 1.U)) { abortPending := true.B }
          }
            .elsewhen(remaining === 0.U) {
              restart()
              loadDelay := Mux(io.putCycle, 2.U, 3.U)
            }
        }
      }
    }
  }
  io.active := remaining =/= 0.U; io.irq := interrupt; io.level := level
  io.bus.readData := 0.U; io.bus.readMask := 0.U
}
