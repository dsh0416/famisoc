package famisoc.sim

import chisel3._
import chisel3.util.Cat
import chisel3.simulator.scalatest.ChiselSim
import famisoc.cpu.Cpu6502
import org.scalatest.flatspec.AnyFlatSpec
import scala.collection.mutable.ArrayBuffer
import scala.io.Source

/** Simulation-only state injection avoids depending on other instructions to
  * set up the instruction under test. No test ports enter production RTL.
  */
class InstructionCpu extends Cpu6502 {
  // One simulator read per cycle keeps the complete corpus practical in CI.
  val observed = IO(Output(UInt(83.W)))
  observed := Cat(io.debug.pc, io.debug.a, io.debug.x, io.debug.y, io.debug.sp,
    io.debug.status, io.debug.sync, io.bus.valid, io.bus.write, io.bus.address, io.bus.writeData)
  val load = IO(Input(Bool()))
  val initial = IO(Input(new Bundle {
    val pc = UInt(16.W)
    val a = UInt(8.W); val x = UInt(8.W); val y = UInt(8.W)
    val s = UInt(8.W); val p = UInt(8.W)
  }))
  when(load) {
    pc := initial.pc; a := initial.a; x := initial.x; y := initial.y
    sp := initial.s; p := (initial.p | "h20".U) & "hef".U
    state := fetch
    nmiPending := false.B
  }
}

object OfficialOpcodes {
  // Independent manifest, deliberately not obtained from the DUT decoder.
  val hex: Seq[String] = """
    00 01 05 06 08 09 0a 0d 0e 10 11 15 16 18 19 1d 1e
    20 21 24 25 26 28 29 2a 2c 2d 2e 30 31 35 36 38 39 3d 3e
    40 41 45 46 48 49 4a 4c 4d 4e 50 51 55 56 58 59 5d 5e
    60 61 65 66 68 69 6a 6c 6d 6e 70 71 75 76 78 79 7d 7e
    81 84 85 86 88 8a 8c 8d 8e 90 91 94 95 96 98 99 9a 9d
    a0 a1 a2 a4 a5 a6 a8 a9 aa ac ad ae b0 b1 b4 b5 b6 b8 b9 ba bc bd be
    c0 c1 c4 c5 c6 c8 c9 ca cc cd ce d0 d1 d5 d6 d8 d9 dd de
    e0 e1 e4 e5 e6 e8 e9 ea ec ed ee f0 f1 f5 f6 f8 f9 fd fe
  """.trim.split("\\s+").toSeq
  require(hex.size == 151 && hex.distinct.size == 151)
}

class CpuInstructionSpec extends AnyFlatSpec with ChiselSim {
  "2A03 official instructions" should "match independent state and bus traces for all 151 opcodes" in {
    simulate(new InstructionCpu) { dut =>
      dut.load.poke(false)
      dut.initial.pc.poke(0); dut.initial.a.poke(0); dut.initial.x.poke(0)
      dut.initial.y.poke(0); dut.initial.s.poke(0); dut.initial.p.poke(0x24)
      dut.io.irq.poke(false); dut.io.nmi.poke(false)
      dut.io.dmaHalt.poke(false)
      dut.io.bus.prepare.poke(false); dut.io.bus.accept.poke(false); dut.io.bus.readData.poke(0)
      dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
      val errors = ArrayBuffer.empty[String]
      var failed = 0
      var total = 0
      val failingOpcodes = scala.collection.mutable.Set.empty[String]
      val cyclesSeen = scala.collection.mutable.Map.empty[String, Set[Int]]
      val decimalSeen = scala.collection.mutable.Set.empty[String]

      for (opcode <- OfficialOpcodes.hex) {
        val source = Source.fromResource(s"cpu/nes6502/$opcode.jsonl")
        val tests = try source.getLines().filter(_.nonEmpty).map(ujson.read(_)).toVector finally source.close()
        assert(tests.size == 64, s"$opcode: missing offline vectors")
        for ((test, index) <- (tests ++ CpuEdgeVectors.forOpcode(opcode)).zipWithIndex) {
          total += 1
          val before = test("initial"); val after = test("final")
          val cycles = test("cycles").arr.toVector
          val ram = scala.collection.mutable.Map.empty[Int, Int]
          before("ram").arr.foreach { pair => ram(pair(0).num.toInt) = pair(1).num.toInt }
          assert(ram(before("pc").num.toInt) == Integer.parseInt(opcode, 16))
          cyclesSeen(opcode) = cyclesSeen.getOrElse(opcode, Set.empty) + cycles.size
          if ((before("p").num.toInt & 8) != 0) decimalSeen += opcode
          dut.io.bus.accept.poke(false)
          dut.initial.pc.poke(before("pc").num.toInt); dut.initial.a.poke(before("a").num.toInt)
          dut.initial.x.poke(before("x").num.toInt); dut.initial.y.poke(before("y").num.toInt)
          dut.initial.s.poke(before("s").num.toInt); dut.initial.p.poke(before("p").num.toInt)
          dut.load.poke(true); dut.clock.step(); dut.load.poke(false)
          val problems = ArrayBuffer.empty[String]
          def check(ok: Boolean, message: => String): Unit = if (!ok) problems += message
          for ((cycle, step) <- cycles.zipWithIndex) {
            val observed = dut.observed.peek().litValue
            val address = ((observed >> 8) & 0xffff).toInt
            val write = observed.testBit(24)
            val expectedAddress = cycle(0).num.toInt
            val expectedData = cycle(1).num.toInt
            val expectedWrite = cycle(2).str == "write"
            check(observed.testBit(25), s"cycle $step: bus invalid")
            check(observed.testBit(26) == (step == 0), s"cycle $step: early/late instruction boundary")
            check(address == expectedAddress && write == expectedWrite,
              f"cycle $step: ${if (write) "W" else "R"} $$$address%04x, expected ${if (expectedWrite) "W" else "R"} $$$expectedAddress%04x")
            if (write) {
              val value = (observed & 255).toInt
              check(value == expectedData, f"cycle $step: write $$$value%02x expected $$$expectedData%02x")
              ram(address) = value
              dut.io.bus.readData.poke(0)
            } else {
              check(ram.contains(address), f"cycle $step: read unspecified RAM $$$address%04x")
              dut.io.bus.readData.poke(ram.getOrElse(address, 0))
              check(ram.getOrElse(address, 0) == expectedData, s"cycle $step: read value differs from trace")
            }
            dut.io.bus.accept.poke(true); dut.clock.step()
          }
          val finalObserved = dut.observed.peek().litValue
          check(finalObserved.testBit(26), "instruction did not finish at expected cycle count")
          for ((name, shift) <- Seq("pc" -> 67, "a" -> 59, "x" -> 51, "y" -> 43, "s" -> 35, "p" -> 27)) {
            val actual = ((finalObserved >> shift) & (if (name == "pc") 0xffff else 0xff)).toInt
            // B is a push-time marker, U is hardwired high; neither is a stored flag.
            val expected = if (name == "p") (after(name).num.toInt | 0x20) & 0xef else after(name).num.toInt
            check(actual == expected, f"$name=$actual%04x expected $expected%04x")
          }
          after("ram").arr.foreach { pair =>
            val address = pair(0).num.toInt; val value = pair(1).num.toInt
            check(ram.get(address).contains(value), f"RAM $$$address%04x differs after instruction")
          }
          if (problems.nonEmpty) {
            failed += 1
            if (!failingOpcodes.contains(opcode)) errors += s"opcode $opcode vector $index (${test("name").str}): ${problems.mkString("; ")}"
            failingOpcodes += opcode
          }
        }
      }
      // Guard that the pinned sample really exercises branch outcomes and
      // indexed read penalties, rather than silently losing this coverage.
      for (op <- Seq("10", "30", "50", "70", "90", "b0", "d0", "f0"))
        assert(cyclesSeen(op) == Set(2, 3, 4), s"$op: branch outcome coverage missing")
      for (op <- Seq("bd", "b9", "be", "bc")) assert(cyclesSeen(op) == Set(4, 5))
      assert(cyclesSeen("b1") == Set(5, 6))
      assert(Seq("69", "e9").forall(decimalSeen.contains), "D=1 arithmetic cases missing")
      info(s"Checked $total independent instruction vectors over ${OfficialOpcodes.hex.size} official opcodes")
      assert(failed == 0, s"$failed/$total instruction vectors failed:\n${errors.mkString("\n")}")
    }
  }
}
