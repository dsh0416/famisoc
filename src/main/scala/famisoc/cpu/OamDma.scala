package famisoc.cpu

import chisel3._
import chisel3.util._
import famisoc.bus.CpuPort

/** NES $4014 sprite DMA bus master. It starts on the cycle following the
  * register write, spends one halt cycle plus an alignment cycle when needed,
  * then alternates 256 source reads with writes to PPU OAMDATA ($2004).
  */
class OamDma extends Module {
  val io = IO(new Bundle {
    val start = Input(Bool())
    val page = Input(UInt(8.W))
    val cpuCycleOdd = Input(Bool())
    val haltAddress = Input(UInt(16.W))
    val bus = Flipped(new CpuPort)
    val active = Output(Bool())
  })

  val Seq(idle, halt, align, read, write) = chisel3.util.Enum(5)
  val state = RegInit(idle)
  val sourcePage = RegInit(0.U(8.W))
  val index = RegInit(0.U(8.W))
  val data = RegInit(0.U(8.W))
  val needsAlign = RegInit(false.B)

  io.active := state =/= idle
  io.bus.valid := state =/= idle
  io.bus.write := state === write
  io.bus.address := Mux(state === write, "h2004".U,
    Mux(state === halt || state === align, io.haltAddress, Cat(sourcePage, index)))
  io.bus.writeData := data

  when(io.start && state === idle) {
    sourcePage := io.page
    index := 0.U
    needsAlign := io.cpuCycleOdd
    state := halt
  }

  when(io.bus.accept && state =/= idle) {
    switch(state) {
      is(halt) { state := Mux(needsAlign, align, read) }
      is(align) { state := read }
      is(read) { data := io.bus.readData; state := write }
      is(write) {
        index := index + 1.U
        state := Mux(index === "hff".U, idle, read)
      }
    }
  }
}
