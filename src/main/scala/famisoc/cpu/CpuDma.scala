package famisoc.cpu

import chisel3._
import chisel3.util._
import famisoc.bus.CpuPort
import famisoc.apu.DmcMemoryPort

/** Shared CPU/OAM/DMC arbitration. Only reads may be halted; DMC gets have
  * priority over OAM gets, while halt/dummy/alignment cycles can overlap OAM. */
class CpuDma extends Module {
  val io = IO(new Bundle {
    val cpu = new CpuPort
    val bus = Flipped(new CpuPort)
    val dmc = Flipped(new DmcMemoryPort)
    val oamReadData = Input(UInt(8.W))
    val cpuEnable = Input(Bool())
    val putCycle = Input(Bool())
    val oamStart = Input(Bool())
    val oamPage = Input(UInt(8.W))
    val active = Output(Bool())
  })
  val oam = Module(new OamDma)
  oam.io.start := io.oamStart; oam.io.page := io.oamPage
  oam.io.cpuCycleOdd := io.putCycle
  oam.io.haltAddress := io.cpu.address; oam.io.haltWrite := io.cpu.write
  val Seq(idle, dummy, get) = Enum(3)
  val state = RegInit(idle)
  val halt = state === idle && io.dmc.request && !io.cpu.write
  val dmcActive = state =/= idle || halt
  val dmcRead = state === get && !io.putCycle
  val oamActive = oam.io.active
  val oamReadAlignment = oamActive && oam.io.readCycle && io.putCycle
  io.bus.valid := io.cpu.valid || oamActive || dmcActive
  io.bus.write := !dmcRead && oamActive && oam.io.bus.write || (!dmcActive && !oamActive && io.cpu.write)
  io.bus.address := Mux(dmcRead, io.dmc.address,
    Mux(oamActive && !oamReadAlignment, oam.io.bus.address, io.cpu.address))
  io.bus.writeData := Mux(oamActive, oam.io.bus.writeData, io.cpu.writeData)
  io.cpu.readData := io.bus.readData
  io.cpu.prepare := io.bus.prepare && !oamActive && !dmcActive
  io.cpu.accept := io.bus.accept && !oamActive && !dmcActive
  oam.io.bus.readData := io.oamReadData
  oam.io.bus.prepare := io.bus.prepare && oamActive && !dmcRead && !oamReadAlignment
  oam.io.bus.accept := io.bus.accept && oamActive && !dmcRead && !oamReadAlignment
  io.dmc.data := io.bus.readData; io.dmc.accept := io.bus.accept && dmcRead
  when(io.cpuEnable) {
    when(halt && !io.dmc.abort) { state := dummy }
    when(state === dummy) { state := get }
    when(dmcRead) { state := idle }
  }
  io.active := oamActive || dmcActive
}
