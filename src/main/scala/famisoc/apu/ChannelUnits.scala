package famisoc.apu

import chisel3._
import chisel3.util._

object ApuTables {
  val lengths = Seq(10, 254, 20, 2, 40, 4, 80, 6, 160, 8, 60, 10, 14, 12, 26, 14,
    12, 16, 24, 18, 48, 20, 96, 22, 192, 24, 72, 26, 16, 28, 32, 30)
  val noisePeriods = Seq(4, 8, 16, 32, 64, 96, 128, 160, 202, 254, 380, 508, 762, 1016, 2034, 4068)
}

/** Register writes and frame strobes are consumed only on cpuEnable edges. */
class Envelope extends Module {
  val io = IO(new Bundle {
    val cpuEnable = Input(Bool())
    val quarter = Input(Bool())
    val start = Input(Bool())
    val loop = Input(Bool())
    val constant = Input(Bool())
    val period = Input(UInt(4.W))
    val volume = Output(UInt(4.W))
  })
  val restart = RegInit(false.B)
  val divider = RegInit(0.U(4.W))
  val decay = RegInit(0.U(4.W))
  when(io.cpuEnable) {
    when(io.quarter) {
      when(restart) {
        restart := false.B
        decay := 15.U
        divider := io.period
      }.elsewhen(divider === 0.U) {
        divider := io.period
        when(decay =/= 0.U) { decay := decay - 1.U }
          .elsewhen(io.loop) { decay := 15.U }
      }.otherwise { divider := divider - 1.U }
    }
    // A coincident write requests a restart on the following quarter frame.
    when(io.start) { restart := true.B }
  }
  io.volume := Mux(io.constant, io.period, decay)
}

class LengthCounter extends Module {
  val io = IO(new Bundle {
    val cpuEnable = Input(Bool())
    val half = Input(Bool())
    val halt = Input(Bool())
    val enabled = Input(Bool())
    val disable = Input(Bool())
    val load = Input(Bool())
    val index = Input(UInt(5.W))
    val count = Output(UInt(8.W))
  })
  val count = RegInit(0.U(8.W))
  val decrement = io.half && !io.halt && count =/= 0.U
  when(io.cpuEnable) {
    when(decrement) { count := count - 1.U }
    // A simultaneous decrement wins over reload of a nonzero counter.
    // A zero (or halted) counter can still be loaded on the half-frame edge.
    when(io.load && io.enabled && !decrement) {
      count := VecInit(ApuTables.lengths.map(_.U(8.W)))(io.index)
    }
    when(!io.enabled || io.disable) { count := 0.U }
  }
  io.count := count
}

class ChannelControl extends Bundle {
  val cpuEnable = Input(Bool())
  val apuTick = Input(Bool())
  val quarter = Input(Bool())
  val half = Input(Bool())
  val enabled = Input(Bool())
  val disable = Input(Bool())
  val write = Input(Bool())
  val register = Input(UInt(2.W))
  val data = Input(UInt(8.W))
  val dac = Output(UInt(4.W))
  val length = Output(UInt(8.W))
}

class Pulse(val first: Boolean) extends Module {
  val io = IO(new ChannelControl {
    val phase = Output(UInt(3.W))
    val period = Output(UInt(11.W))
    val envelope = Output(UInt(4.W))
  })
  val control = RegInit(0.U(8.W))
  val sweep = RegInit(0.U(8.W))
  val period = RegInit(0.U(11.W))
  val timer = RegInit(0.U(11.W))
  val phase = RegInit(0.U(3.W))
  val sweepDivider = RegInit(0.U(3.W))
  val sweepReload = RegInit(false.B)
  val highWrite = io.write && io.register === 3.U
  val length = Module(new LengthCounter)
  length.io.cpuEnable := io.cpuEnable
  length.io.half := io.half
  length.io.halt := control(5)
  length.io.enabled := io.enabled
  length.io.disable := io.disable
  length.io.load := highWrite
  length.io.index := io.data(7, 3)
  val envelope = Module(new Envelope)
  envelope.io.cpuEnable := io.cpuEnable
  envelope.io.quarter := io.quarter
  envelope.io.start := highWrite
  envelope.io.loop := control(5)
  envelope.io.constant := control(4)
  envelope.io.period := control(3, 0)

  val change = period >> sweep(2, 0)
  val positiveTarget = period +& change
  val subtract = change +& (if (first) 1.U else 0.U)
  val negativeTarget = Mux(subtract > period, 0.U, period - subtract)
  val target = Mux(sweep(3), negativeTarget, positiveTarget)
  val muted = period < 8.U || target > 2047.U

  when(io.cpuEnable) {
    when(io.apuTick) {
      when(timer === 0.U) {
        timer := period
        phase := phase + 1.U
      }.otherwise { timer := timer - 1.U }
    }
    when(io.half) {
      when(sweepDivider === 0.U && sweep(7) && sweep(2, 0) =/= 0.U && !muted) {
        period := target(10, 0)
      }
      when(sweepDivider === 0.U || sweepReload) {
        sweepDivider := sweep(6, 4)
        sweepReload := false.B
      }.otherwise { sweepDivider := sweepDivider - 1.U }
    }
    when(io.write) {
      switch(io.register) {
        is(0.U) { control := io.data }
        is(1.U) { sweep := io.data; sweepReload := true.B }
        is(2.U) { period := Cat(period(10, 8), io.data) }
        is(3.U) {
          period := Cat(io.data(2, 0), period(7, 0))
          phase := 0.U // Writing high does NOT reset the timer divider.
        }
      }
    }
  }
  // Bit zero is the first step: 01000000, 01100000, 01111000, 10011111.
  val duty = VecInit(Seq(0x02, 0x06, 0x1e, 0xf9).map(_.U(8.W)))(control(7, 6))
  io.dac := Mux(length.io.count =/= 0.U && !muted && duty(phase), envelope.io.volume, 0.U)
  io.length := length.io.count
  io.phase := phase
  io.period := period
  io.envelope := envelope.io.volume
}

class Triangle extends Module {
  val io = IO(new ChannelControl {
    val phase = Output(UInt(5.W))
    val linear = Output(UInt(7.W))
  })
  val control = RegInit(0.U(8.W))
  val period = RegInit(0.U(11.W))
  val timer = RegInit(0.U(11.W))
  val phase = RegInit(0.U(5.W))
  val linear = RegInit(0.U(7.W))
  val reload = RegInit(false.B)
  val highWrite = io.write && io.register === 3.U
  val length = Module(new LengthCounter)
  length.io.cpuEnable := io.cpuEnable
  length.io.half := io.half
  length.io.halt := control(7)
  length.io.enabled := io.enabled
  length.io.disable := io.disable
  length.io.load := highWrite
  length.io.index := io.data(7, 3)
  when(io.cpuEnable) {
    when(timer === 0.U) {
      timer := period
      when(length.io.count =/= 0.U && linear =/= 0.U) { phase := phase + 1.U }
    }.otherwise { timer := timer - 1.U }
    when(io.quarter) {
      when(reload) { linear := control(6, 0) }
        .elsewhen(linear =/= 0.U) { linear := linear - 1.U }
      when(!control(7)) { reload := false.B }
    }
    when(io.write) {
      switch(io.register) {
        is(0.U) { control := io.data }
        is(2.U) { period := Cat(period(10, 8), io.data) }
        is(3.U) {
          period := Cat(io.data(2, 0), period(7, 0))
          reload := true.B // Preserve both sequence phase and timer.
        }
      }
    }
  }
  // Preserve the held 4-bit DAC level even when either counter becomes zero.
  // Periods 0 and 1 run the real ultrasonic staircase, with no digital mute.
  io.dac := Mux(phase(4), phase(3, 0), 15.U - phase(3, 0))
  io.length := length.io.count
  io.linear := linear
  io.phase := phase
}

class Noise extends Module {
  val io = IO(new ChannelControl {
    val shift = Output(UInt(15.W))
    val envelope = Output(UInt(4.W))
  })
  val control = RegInit(0.U(8.W))
  val modePeriod = RegInit(0.U(8.W))
  val timer = RegInit(0.U(12.W))
  val shift = RegInit(1.U(15.W))
  val highWrite = io.write && io.register === 3.U
  val length = Module(new LengthCounter)
  length.io.cpuEnable := io.cpuEnable
  length.io.half := io.half
  length.io.halt := control(5)
  length.io.enabled := io.enabled
  length.io.disable := io.disable
  length.io.load := highWrite
  length.io.index := io.data(7, 3)
  val envelope = Module(new Envelope)
  envelope.io.cpuEnable := io.cpuEnable
  envelope.io.quarter := io.quarter
  envelope.io.start := highWrite
  envelope.io.loop := control(5)
  envelope.io.constant := control(4)
  envelope.io.period := control(3, 0)
  when(io.cpuEnable) {
    when(timer === 0.U) {
      timer := VecInit(ApuTables.noisePeriods.map(p => (p - 1).U(12.W)))(modePeriod(3, 0))
      shift := Cat(shift(0) ^ Mux(modePeriod(7), shift(6), shift(1)), shift(14, 1))
    }.otherwise { timer := timer - 1.U }
    when(io.write) {
      when(io.register === 0.U) { control := io.data }
      when(io.register === 2.U) { modePeriod := io.data }
    }
  }
  io.dac := Mux(length.io.count =/= 0.U && !shift(0), envelope.io.volume, 0.U)
  io.length := length.io.count
  io.shift := shift
  io.envelope := envelope.io.volume
}
