package famisoc.sim

import chisel3.simulator.scalatest.ChiselSim
import famisoc.cpu.{AluOp, Cpu6502, CpuAlu, OamDma}
import org.scalatest.flatspec.AnyFlatSpec

class CpuSpec extends AnyFlatSpec with ChiselSim {
  "2A03 ALU" should "perform binary arithmetic regardless of the CPU decimal flag" in {
    simulate(new CpuAlu) { dut =>
      def check(op: Int, left: Int, right: Int, carry: Boolean, result: Int, carryOut: Boolean, overflow: Boolean): Unit = {
        dut.io.operation.poke(op); dut.io.left.poke(left); dut.io.right.poke(right); dut.io.carryIn.poke(carry)
        dut.io.result.expect(result); dut.io.carry.expect(carryOut); dut.io.overflow.expect(overflow)
      }
      check(4, 0x50, 0x50, false, 0xa0, false, true)
      check(4, 0xff, 0x00, true, 0x00, true, false)
      check(5, 0x00, 0x01, true, 0xff, false, false)
      check(5, 0x80, 0x01, true, 0x7f, true, true)
      check(8, 0, 0x80, true, 0x01, true, false)
      check(9, 0, 0x01, true, 0x80, true, false)
    }
  }

  "6502 core" should "reset, execute documented instructions, use the stack, and expose bus writes" in {
    simulate(new Cpu6502) { dut =>
      val memory = Array.fill(65536)(0xea)
      memory(0xfffc) = 0x00; memory(0xfffd) = 0x80
      val program = Seq(
        0xa9,0x10,       // LDA #$10
        0x69,0x05,       // ADC #$05
        0x85,0x20,       // STA $20
        0xa2,0x03,       // LDX #$03
        0xe8,            // INX
        0xe6,0x20,       // INC $20
        0xa5,0x20,       // LDA $20
        0xc9,0x16,       // CMP #$16
        0xd0,0x02,       // BNE (not taken)
        0x20,0x20,0x80,  // JSR $8020
        0xea,0xea)
      program.indices.foreach(i => memory(0x8000 + i) = program(i))
      Seq(0x48, 0xa9, 0x7f, 0x68, 0x60).indices.foreach(i =>
        memory(0x8020 + i) = Seq(0x48, 0xa9, 0x7f, 0x68, 0x60)(i))
      dut.io.irq.poke(false); dut.io.nmi.poke(false); dut.io.bus.prepare.poke(true); dut.io.bus.accept.poke(true)
      dut.io.dmaHalt.poke(false)
      dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
      var writes = Vector.empty[(Int, Int)]
      var cycles = 0
      while (cycles < 100 && !(dut.io.debug.sync.peek().litToBoolean && dut.io.debug.pc.peek().litValue == 0x8015)) {
        val address = dut.io.bus.address.peek().litValue.toInt
        dut.io.bus.readData.poke(memory(address))
        if (dut.io.bus.write.peek().litToBoolean) {
          val value = dut.io.bus.writeData.peek().litValue.toInt
          memory(address) = value; writes :+= address -> value
        }
        dut.clock.step(); cycles += 1
      }
      assert(cycles < 100, "program did not return from subroutine")
      dut.io.debug.a.expect(0x16); dut.io.debug.x.expect(4)
      assert(memory(0x20) == 0x16)
      assert(writes.contains(0x20 -> 0x15) && writes.contains(0x20 -> 0x16))
      assert(writes.exists(_._1 == 0x01fd), "JSR must push its return address")
    }
  }

  "OAM DMA" should "take 513 or 514 cycles and copy every byte to $2004" in {
    for ((odd, expectedCycles) <- Seq(false -> 513, true -> 514)) {
      simulate(new OamDma) { dut =>
        dut.io.bus.prepare.poke(true); dut.io.bus.accept.poke(true); dut.io.bus.readData.poke(0)
        dut.io.page.poke(2); dut.io.cpuCycleOdd.poke(odd); dut.io.haltAddress.poke(0x8123)
        dut.io.haltWrite.poke(false)
        dut.io.start.poke(false); dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
        dut.io.start.poke(true); dut.clock.step(); dut.io.start.poke(false)
        var cycles = 0; var writes = Vector.empty[Int]
        while (dut.io.active.peek().litToBoolean && cycles < 520) {
          dut.io.cpuCycleOdd.poke(if (cycles % 2 == 0) !odd else odd)
          val address = dut.io.bus.address.peek().litValue.toInt
          dut.io.bus.readData.poke(address & 0xff)
          if (dut.io.bus.write.peek().litToBoolean) {
            dut.io.bus.address.expect(0x2004); writes :+= dut.io.bus.writeData.peek().litValue.toInt
          }
          dut.clock.step(); cycles += 1
        }
        assert(cycles == expectedCycles)
        assert(writes == (0 until 256).toVector)
      }
    }
  }
}
