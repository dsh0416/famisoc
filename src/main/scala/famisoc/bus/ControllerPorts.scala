package famisoc.bus

import chisel3._
import chisel3.util._

/** Two standard 4021 serial pads. The OUT latch is sampled on APU get
  * cycles; a zero write alone never reloads the controller shift registers. */
class ControllerPorts extends Module {
  val io = IO(new Bundle {
    val bus = Flipped(new DevicePort)
    val cpuEnable = Input(Bool())
    val putCycle = Input(Bool())
    val nesMode = Input(Bool())
    val buttons = Input(Vec(2, UInt(8.W)))
  })
  val out = RegInit(false.B)
  val strobe = RegInit(false.B)
  val shift = RegInit(VecInit(Seq.fill(2)(0.U(8.W))))
  val selected = io.bus.address(0)
  when(io.bus.write) { out := io.bus.writeData(0) }
  when(io.cpuEnable && !io.putCycle) { strobe := Mux(io.bus.write, io.bus.writeData(0), out) }
  for (i <- 0 until 2) {
    // NES-001 clocks the pad on /OE release. Consecutive reads of the same
    // port (including DMA repeats) hold /OE low. Famicom clocks every read.
    val reading = io.bus.read && selected === i.U
    val wasReading = RegEnable(reading && !strobe, false.B, io.cpuEnable)
    val advance = Mux(io.nesMode, wasReading && !reading, reading)
    when(strobe) { shift(i) := io.buttons(i) }
      .elsewhen(io.cpuEnable && advance) { shift(i) := Cat(1.U(1.W), shift(i)(7, 1)) }
  }
  io.bus.readData := Mux(strobe, io.buttons(selected)(0), shift(selected)(0))
  io.bus.readMask := "h1f".U
}
