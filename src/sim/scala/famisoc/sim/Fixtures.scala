package famisoc.sim

import chisel3._
import chisel3.util._
import famisoc.apu._

/** Observers live only in the simulation configuration, never in production RTL. */
class ObservedApu extends ApuCore {
  val elapsed = IO(Output(UInt(32.W)))
  val quarterCount = IO(Output(UInt(32.W)))
  val halfCount = IO(Output(UInt(32.W)))
  val quarterTimes = IO(Output(Vec(32, UInt(32.W))))
  val halfTimes = IO(Output(Vec(32, UInt(32.W))))
  val cycles = RegInit(0.U(32.W))
  val quarters = RegInit(0.U(32.W))
  val halves = RegInit(0.U(32.W))
  val qt = Reg(Vec(32, UInt(32.W)))
  val ht = Reg(Vec(32, UInt(32.W)))
  when(io.cpuEnable) { cycles := cycles + 1.U }
  when(io.debug.quarter) { qt(quarters(4, 0)) := cycles + 1.U; quarters := quarters + 1.U }
  when(io.debug.half) { ht(halves(4, 0)) := cycles + 1.U; halves := halves + 1.U }
  elapsed := cycles; quarterCount := quarters; halfCount := halves
  quarterTimes := qt; halfTimes := ht
}

object CapturePort { val readBatch = 16 }

class CapturePort extends Bundle {
  val pcmAddress = Input(UInt(10.W))
  val pcmData = Output(UInt((119 * CapturePort.readBatch).W))
  val pcmCount = Output(UInt(32.W))
  val dacAddress = Input(UInt(13.W))
  val dacData = Output(UInt((167 * CapturePort.readBatch).W))
  val dacCount = Output(UInt(32.W))
}

/** Circular capture RAM lets Scala step 65k clocks between reads. No clock
  * gating or backpressure is applied to the DUT. Readers detect ring overflow.
  */
class SampleCapture(mixedLatency: Int = 0) extends Module {
  require(mixedLatency == 0 || mixedLatency == 1)
  val io = IO(new Bundle {
    val cpuEnable = Input(Bool())
    val valid = Input(Bool())
    val pcm = Input(SInt(16.W))
    val levels = Input(UInt(23.W))
    val mixed = Input(UInt(16.W))
    val port = new CapturePort
  })
  val cycles = RegInit(0.U(64.W))
  val cpuCycles = RegInit(0.U(64.W))
  cycles := cycles + 1.U
  when(io.cpuEnable) { cpuCycles := cpuCycles + 1.U }
  val pcmMemory = Mem(1024, UInt(119.W))
  val dacMemory = Mem(8192, UInt(167.W))
  val pcmCount = RegInit(0.U(32.W))
  val dacCount = RegInit(0.U(32.W))
  val lastLevels = RegInit(0.U(23.W))
  val seenDac = RegInit(false.B)
  // Align the level fields with the mixer's registered lookup. Keep the DAC
  // timestamp at its original APU edge, even though its record is stored later.
  val mixedLevels = if (mixedLatency == 1) RegNext(io.levels, 0.U) else io.levels
  val afterCpu = RegNext(io.cpuEnable, false.B)
  val dacReady = if (mixedLatency == 1) RegNext(afterCpu, false.B) else afterCpu
  // The output registers are visible one edge after their event. 'cycles'
  // therefore contains the original post-edge timestamp, with no +1 offset.
  when(io.valid) {
    pcmMemory(pcmCount(9, 0)) := Cat(cycles, mixedLevels, io.mixed, io.pcm.asUInt)
    pcmCount := pcmCount + 1.U
  }
  when(dacReady && (!seenDac || lastLevels =/= mixedLevels)) {
    dacMemory(dacCount(12, 0)) := Cat(cycles - mixedLatency.U, cpuCycles, mixedLevels, io.mixed)
    dacCount := dacCount + 1.U
    seenDac := true.B
    lastLevels := mixedLevels
  }
  io.port.pcmCount := pcmCount; io.port.dacCount := dacCount
  // Consecutive records are packed least-significant first, wrapping in each ring.
  io.port.pcmData := VecInit((0 until CapturePort.readBatch).map(i =>
    pcmMemory((io.port.pcmAddress + i.U)(9, 0)))).asUInt
  io.port.dacData := VecInit((0 until CapturePort.readBatch).map(i =>
    dacMemory((io.port.dacAddress + i.U)(12, 0)))).asUInt
}

class AudioHarness extends ApuSynth {
  val capture = IO(new CapturePort)
  val recorder = Module(new SampleCapture(mixedLatency = 1))
  recorder.io.cpuEnable := io.cpuEnable
  recorder.io.valid := io.pcmValid
  recorder.io.pcm := io.pcm
  recorder.io.levels := Cat(io.debug.dmc, io.debug.noise, io.debug.triangle, io.debug.pulse2, io.debug.pulse1)
  recorder.io.mixed := io.mixed
  capture <> recorder.io.port
}

object PcmHarness { val batchSize = 256 }

class PcmHarness extends Module {
  // One host transaction supplies a block of CPU samples, least-significant first.
  val stimulus = IO(Input(UInt((PcmHarness.batchSize * 16).W)))
  val capture = IO(new CapturePort)
  val divide = RegInit(0.U(4.W))
  divide := Mux(divide === 11.U, 0.U, divide + 1.U)
  val enable = divide === 11.U
  val index = RegInit(0.U(log2Ceil(PcmHarness.batchSize).W))
  when(enable) { index := index + 1.U }
  val level = (stimulus >> Cat(index, 0.U(4.W)))(15, 0)
  val pcm = Module(new Pcm48k)
  pcm.io.cpuEnable := enable
  pcm.io.level := level
  val recorder = Module(new SampleCapture)
  recorder.io.cpuEnable := enable
  recorder.io.valid := pcm.io.valid
  recorder.io.pcm := pcm.io.sample
  recorder.io.levels := 0.U
  recorder.io.mixed := level
  capture <> recorder.io.port
}
