package famisoc.bus

import chisel3._
import chisel3.util.RegEnable

/** 2 KiB synchronous RAM with one read and one write port, suitable for BRAM
  * inference. Contents are not reset. Same-address simultaneous read/write is
  * unsupported; the CPU bus schedules these operations in separate phases.
  */
class CpuRam extends Module {
  val io = IO(new Bundle {
    val readEnable = Input(Bool())
    val readAddress = Input(UInt(11.W))
    val readData = Output(UInt(8.W))
    val writeEnable = Input(Bool())
    val writeAddress = Input(UInt(11.W))
    val writeData = Input(UInt(8.W))
  })
  val memory = SyncReadMem(2048, UInt(8.W))
  val reading = io.readEnable && !reset.asBool
  val result = memory.read(io.readAddress, reading)
  when(io.writeEnable && !reset.asBool) { memory.write(io.writeAddress, io.writeData) }
  // SyncReadMem does not promise a stable output on disabled read cycles.
  // Bypass the hold register during the response cycle, then retain that byte.
  val responding = RegNext(reading, false.B)
  val held = RegEnable(result, responding)
  io.readData := Mux(responding, result, held)
}
