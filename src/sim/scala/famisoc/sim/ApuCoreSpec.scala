package famisoc.sim

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.flatspec.AnyFlatSpec

class ApuCoreSpec extends AnyFlatSpec with ChiselSim {
  "ApuCore RTL" should "preserve all frame, channel, register-race and bus contracts" in {
    simulate(new ObservedApu) { dut =>
      val b = new CoreBench(dut)
      import b.{value, cycle, check, tick, run => advance, until, reset, write, read, fiveStep, quarters, halves, waitFor, nextQuarter}
      val d = dut.io.debug
      reset(); until(29827); dut.io.irq.expect(false)
      tick(); dut.io.irq.expect(false) // Status precedes the CPU IRQ line.
      tick(); dut.io.irq.expect(true)
      check((read() & 0x40) != 0, "status sees IRQ"); dut.io.irq.expect(true)
      read(); dut.io.irq.expect(true); read(); tick(); dut.io.irq.expect(false)
      check(quarters == Seq(7457, 14913, 22371, 29829), "4-step quarters")
      check(halves == Seq(14913, 29829), "4-step halves")
      for (offset <- Seq(0, 1)) {
        reset(); advance(offset); write(0x4017, 0xc0)
        val applied = 4 // Reset is applied at the next get/put-aligned APU edge.
        until(applied - 1); check(quarters.isEmpty, "$4017 applied early")
        tick(); check(quarters == Seq(applied), "$4017 3/4-cycle delay")
        until(applied + 37282)
        check(quarters == Seq(0, 7457, 14913, 22371, 37281).map(_ + applied), "5-step quarters")
        check(halves == Seq(0, 14913, 37281).map(_ + applied), "5-step halves")
        dut.io.irq.expect(false)
      }
      reset(); until(7454); write(0x4017, 0xc0); until(7458)
      check(quarters == Seq(7457) && halves.isEmpty, "adjacent frame-clock suppression")
      reset(); until(29828); write(0x4017, 0x40); dut.io.irq.expect(false)
      advance(30000); dut.io.irq.expect(false)
      info("frame timelines, IRQ acknowledgement/inhibit and $4017 collisions passed")

      reset(); write(0x4015, 1); write(0x4000, 0x3f)
      write(0x4001, 8); write(0x4002, 8); write(0x4003, 0)
      for ((mask, duty) <- Seq(0x02, 0x06, 0x1e, 0xf9).zipWithIndex) {
        write(0x4000, (duty << 6) | 0x3f)
        var previous = value(d.pulsePhases(0)); var last = -1; var changes = 0
        for (_ <- 0 until 162) {
          tick(); val phase = value(d.pulsePhases(0))
          d.pulse1.expect(if (((mask >> phase) & 1) != 0) 15 else 0)
          if (phase != previous) {
            if (last >= 0) check(cycle - last == 18, "pulse 2*(period+1) timer")
            check(phase == ((previous + 1) & 7), "pulse phase order")
            previous = phase; last = cycle; changes += 1
          }
        }
        check(changes >= 8, "pulse duty coverage")
      }
      waitFor(d.pulsePhases(0), (value(d.pulsePhases(0)) + 1) & 7, 18)
      val edge = cycle
      advance(2); write(0x4003, 0); d.pulsePhases(0).expect(0)
      until(edge + 17); d.pulsePhases(0).expect(0)
      tick(); d.pulsePhases(0).expect(1)
      reset(); write(0x4015, 3)
      for (base <- Seq(0x4000, 0x4004)) {
        write(base, 0x3f); write(base + 1, 0x89); write(base + 2, 100); write(base + 3, 0)
      }
      fiveStep(); d.pulsePeriods(0).expect(49); d.pulsePeriods(1).expect(50)
      write(0x4001, 0); write(0x4002, 0); write(0x4003, 4); advance(20); d.pulse1.expect(0)
      write(0x4001, 8); write(0x4002, 7); write(0x4003, 0); advance(20); d.pulse1.expect(0)
      info("pulse duty, timer preservation, sweep differences and muting passed")

      reset(); write(0x4015, 1); write(0x4000, 0x1f); write(0x4003, 3 << 3)
      d.lengths(0).expect(2)
      until(14912); write(0x4003, 1 << 3); d.lengths(0).expect(1)
      until(29829); d.lengths(0).expect(0)
      reset(); write(0x4015, 1); until(14912); write(0x4003, 1 << 3); d.lengths(0).expect(254)
      write(0x4015, 0); d.lengths(0).expect(0)
      write(0x4003, 0); d.lengths(0).expect(0)
      write(0x4015, 1); d.lengths(0).expect(0)
      reset(); write(0x4015, 1); write(0x4000, 0x20); write(0x4003, 0)
      d.envelopes(0).expect(0); until(7457); d.envelopes(0).expect(15)
      until(14913); d.envelopes(0).expect(14)
      for (_ <- 0 until 14) nextQuarter()
      d.envelopes(0).expect(0); nextQuarter(); d.envelopes(0).expect(15)
      write(0x4000, 0x37); d.envelopes(0).expect(7)
      reset(); write(0x4015, 1); write(0x4000, 0x23); write(0x4003, 0); until(7457)
      for (frame <- 1 to 4) { nextQuarter(); d.envelopes(0).expect(if (frame < 4) 15 else 14) }
      info("length reload races, enable semantics and envelope divider/loop passed")

      reset(); write(0x4015, 4); write(0x4008, 0x81)
      write(0x400a, 3); write(0x400b, 0); fiveStep(); d.triangleLinear.expect(1)
      var previous = value(d.trianglePhase); var last = -1
      val visited = scala.collection.mutable.Set.empty[Int]
      for (_ <- 0 until 132) {
        tick(); val phase = value(d.trianglePhase)
        d.triangle.expect(if (phase < 16) 15 - phase else phase - 16)
        if (phase != previous) {
          if (last >= 0) check(cycle - last == 4, "triangle CPU-rate timer")
          check(phase == ((previous + 1) & 31), "triangle phase order")
          visited += phase; previous = phase; last = cycle
        }
      }
      check(visited.size == 32, "triangle all 32 steps")
      write(0x4015, 0); val held = value(d.triangle); advance(200); d.triangle.expect(held)
      reset(); write(0x4015, 4); write(0x4008, 1); write(0x400a, 0); write(0x400b, 0)
      until(7457); d.triangleLinear.expect(1)
      val phase = value(d.trianglePhase); tick(); d.trianglePhase.expect((phase + 1) & 31)
      until(14913); d.triangleLinear.expect(0)
      val stopped = value(d.triangle); advance(100); d.triangle.expect(stopped)
      write(0x400b, 0); d.triangle.expect(stopped)
      info("triangle staircase, double endpoints, phase preservation, hold and ultrasonic period passed")

      val periods = Seq(4, 8, 16, 32, 64, 96, 128, 160, 202, 254, 380, 508, 762, 1016, 2034, 4068)
      for (mode <- Seq(0, 1)) {
        reset(); write(0x4015, 8); write(0x400c, 0x3f); write(0x400f, 0)
        for ((period, index) <- periods.zipWithIndex) {
          write(0x400e, (mode << 7) | index)
          def next(old: Int): Int = (old >> 1) | (((old ^ (old >> (if (mode == 1) 6 else 1))) & 1) << 14)
          waitFor(d.noiseShift, next(value(d.noiseShift)), 4068)
          for (_ <- 0 until 19) {
            val old = value(d.noiseShift)
            check(old != 0, "noise must not lock at zero")
            d.noise.expect(if ((old & 1) == 1) 0 else 15)
            advance(period - 1); d.noiseShift.expect(old)
            tick(); d.noiseShift.expect(next(old))
          }
        }
      }
      reset(); write(0x4011, 0xff); d.dmc.expect(127)
      write(0x4015, 0); d.dmc.expect(127); check((read() & 0x90) == 0, "DMC status remains clear")
      dut.io.bus.address.poke(0x4000); dut.io.bus.read.poke(true); dut.io.bus.readMask.expect(0)
      dut.io.bus.read.poke(false)
      val noise = value(d.noiseShift)
      dut.io.cpuEnable.poke(false); write(0x4011, 0); advance(20)
      d.dmc.expect(127); d.noiseShift.expect(noise)
      info("noise both modes/all periods, DAC/status and cpuEnable gating passed")
    }
  }
}
