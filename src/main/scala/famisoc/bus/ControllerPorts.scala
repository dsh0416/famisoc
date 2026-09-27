package famisoc.bus

import chisel3._
import chisel3.util._

/** Two standard Famicom serial pads. The OUT latch is sampled on APU get
  * cycles; a zero write alone never reloads the controller shift registers. */
class ControllerPorts extends Module {
  val io = IO(new Bundle {
    val bus = Flipped(new DevicePort)
    val cpuEnable = Input(Bool())
    val putCycle = Input(Bool())
    val buttons = Input(Vec(2, UInt(8.W)))
  })
  val out = RegInit(false.B)
  val strobe = RegInit(false.B)
  val index = RegInit(VecInit(Seq.fill(2)(0.U(4.W))))
  val latch = RegInit(VecInit(Seq.fill(2)(0.U(8.W))))
  val selected = io.bus.address(0)
  when(io.bus.write) { out := io.bus.writeData(0) }
  when(io.cpuEnable && !io.putCycle) { strobe := Mux(io.bus.write, io.bus.writeData(0), out) }
  when(strobe) { latch := io.buttons; index.foreach(_ := 0.U) }
  when(io.bus.read && !strobe && index(selected) < 8.U) { index(selected) := index(selected) + 1.U }
  io.bus.readData := Mux(strobe, io.buttons(selected)(0),
    Mux(index(selected) === 8.U, true.B, latch(selected)(index(selected)(2, 0))))
  io.bus.readMask := "h1f".U
}
