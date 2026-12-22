package famisoc.apu

import chisel3._
import chisel3.util._

class ApuBus extends Bundle {
  val address = Input(UInt(16.W))
  val write = Input(Bool())
  val read = Input(Bool())
  val writeData = Input(UInt(8.W))
  val readData = Output(UInt(8.W))
  // $4015 bit 5 is open bus; all bits are undriven for other addresses.
  val readMask = Output(UInt(8.W))
}

class ApuDebug extends Bundle {
  val pulse1 = UInt(4.W)
  val pulse2 = UInt(4.W)
  val triangle = UInt(4.W)
  val noise = UInt(4.W)
  val dmc = UInt(7.W)
  val lengths = Vec(4, UInt(8.W))
  val pulsePhases = Vec(2, UInt(3.W))
  val pulsePeriods = Vec(2, UInt(11.W))
  val envelopes = Vec(3, UInt(4.W))
  val trianglePhase = UInt(5.W)
  val triangleLinear = UInt(7.W)
  val noiseShift = UInt(15.W)
  val quarter = Bool()
  val half = Bool()
  val cpuPhase = Bool()
}

/** Four-channel digital 2A03 APU plus $4011 DAC, independent of instruction execution. */
class ApuCore(configurable: Boolean = false) extends Module {
  val power = if (configurable) Some(IO(Input(new famisoc.PowerOn))) else None
  val io = IO(new Bundle {
    val cpuEnable = Input(Bool())
    val bus = new ApuBus
    val irq = Output(Bool())
    val debug = Output(new ApuDebug)
    val dma = new DmcMemoryPort
  })
  val phase = RegInit(power.map(_.putFirst).getOrElse(false.B))
  val enables = RegInit(0.U(4.W))
  val dmc = Module(new Dmc)
  dmc.io.reloadOnReset := power.map(_.dmcReload).getOrElse(false.B)
  dmc.io.cpuEnable := io.cpuEnable; dmc.io.putCycle := phase
  dmc.io.bus.address := io.bus.address; dmc.io.bus.writeData := io.bus.writeData
  dmc.io.bus.write := io.bus.write; dmc.io.bus.read := false.B
  io.dma <> dmc.io.memory
  val statusWrite = io.bus.write && io.bus.address === "h4015".U
  when(io.cpuEnable) {
    phase := !phase
    when(statusWrite) { enables := io.bus.writeData(3, 0) }
  }
  val frame = Module(new FrameCounter)
  frame.io.cpuEnable := io.cpuEnable
  frame.io.cpuPhase := phase
  frame.io.write := io.bus.write && io.bus.address === "h4017".U
  frame.io.data := io.bus.writeData
  frame.io.readStatus := io.bus.read && io.bus.address === "h4015".U

  val pulse1 = Module(new Pulse(true))
  val pulse2 = Module(new Pulse(false))
  val triangle = Module(new Triangle)
  val noise = Module(new Noise)
  val channels = Seq(pulse1.io, pulse2.io, triangle.io, noise.io)
  for ((channel, i) <- channels.zipWithIndex) {
    channel.cpuEnable := io.cpuEnable
    channel.apuTick := !phase
    channel.quarter := frame.io.quarter
    channel.half := frame.io.half
    channel.enabled := enables(i)
    channel.disable := statusWrite && !io.bus.writeData(i)
    channel.write := io.bus.write && io.bus.address(15, 2) === (0x4000 / 4 + i).U
    channel.register := io.bus.address(1, 0)
    channel.data := io.bus.writeData
    io.debug.lengths(i) := channel.length
  }
  io.bus.readData := Cat(dmc.io.irq, frame.io.status, 0.U(1.W), dmc.io.active,
    noise.io.length =/= 0.U, triangle.io.length =/= 0.U,
    pulse2.io.length =/= 0.U, pulse1.io.length =/= 0.U)
  io.bus.readMask := Mux(io.bus.read && io.bus.address === "h4015".U, "hdf".U, 0.U)
  io.irq := frame.io.irq || dmc.io.irq
  io.debug.pulse1 := pulse1.io.dac
  io.debug.pulse2 := pulse2.io.dac
  io.debug.triangle := triangle.io.dac
  io.debug.noise := noise.io.dac
  io.debug.dmc := dmc.io.level
  io.debug.pulsePhases := VecInit(pulse1.io.phase, pulse2.io.phase)
  io.debug.pulsePeriods := VecInit(pulse1.io.period, pulse2.io.period)
  io.debug.envelopes := VecInit(pulse1.io.envelope, pulse2.io.envelope, noise.io.envelope)
  io.debug.trianglePhase := triangle.io.phase
  io.debug.triangleLinear := triangle.io.linear
  io.debug.noiseShift := noise.io.shift
  io.debug.quarter := frame.io.quarter
  io.debug.half := frame.io.half
  io.debug.cpuPhase := phase
}
