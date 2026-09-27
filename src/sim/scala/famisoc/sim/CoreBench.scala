package famisoc.sim

import chisel3._
import chisel3.simulator.PeekPokeAPI

class CoreBench(val dut: ObservedApu) extends PeekPokeAPI {
  def value(signal: UInt): Int = signal.peek().litValue.toInt
  def cycle: Int = value(dut.elapsed)
  def check(ok: Boolean, message: String): Unit =
    assert(ok, s"$message at CPU cycle $cycle")
  def tick(): Unit = dut.clock.step()
  def run(n: Int): Unit = if (n > 0) dut.clock.step(n)
  def until(target: Int): Unit = { val n = target - cycle; require(n >= 0); run(n) }
  def reset(): Unit = {
    dut.io.cpuEnable.poke(true)
    dut.io.dma.accept.poke(false); dut.io.dma.data.poke(0)
    dut.io.bus.write.poke(false); dut.io.bus.read.poke(false)
    dut.io.bus.address.poke(0); dut.io.bus.writeData.poke(0)
    dut.reset.poke(true); run(2); dut.reset.poke(false)
  }
  def write(address: Int, data: Int): Unit = {
    dut.io.bus.address.poke(address); dut.io.bus.writeData.poke(data)
    dut.io.bus.write.poke(true); tick(); dut.io.bus.write.poke(false)
  }
  def read(): Int = {
    dut.io.bus.address.poke(0x4015); dut.io.bus.read.poke(true)
    dut.io.bus.readMask.expect(0xdf)
    val result = value(dut.io.bus.readData)
    tick(); dut.io.bus.read.poke(false); result
  }
  def fiveStep(): Unit = { write(0x4017, 0xc0); run(4) }
  def quarters: Seq[Int] = {
    val n = value(dut.quarterCount); require(n <= 32)
    (0 until n).map(i => value(dut.quarterTimes(i)))
  }
  def halves: Seq[Int] = {
    val n = value(dut.halfCount); require(n <= 32)
    (0 until n).map(i => value(dut.halfTimes(i)))
  }
  def waitFor(signal: UInt, expected: Int, limit: Int): Unit = {
    dut.clock.stepUntil(signal, expected, limit)
    signal.expect(expected)
  }
  def nextQuarter(): Unit = waitFor(dut.quarterCount, value(dut.quarterCount) + 1, 8000)
}
