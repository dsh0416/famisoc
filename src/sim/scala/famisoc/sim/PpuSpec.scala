package famisoc.sim

import chisel3._
import chisel3.simulator.PeekPokeAPI
import chisel3.simulator.scalatest.ChiselSim
import famisoc.bus.DevicePort
import famisoc.ppu.{PpuCore, PpuDebug, PpuPixel}
import java.nio.ByteBuffer
import org.scalatest.flatspec.AnyFlatSpec

/** Test memory is kept inside the simulation model so a complete raster can be
  * advanced without one JVM/controller transaction per PPU dot.
  */
class PpuHarness(registerReadFixture: Boolean = false) extends Module {
  val io = IO(new Bundle {
    val enable = Input(Bool())
    val cpu = Flipped(new DevicePort)
    val nmi = Output(Bool())
    val pixel = Output(new PpuPixel)
    val debug = Output(new PpuDebug)
    val capturedFrames = Output(UInt(32.W))
    val rasterError = Output(Bool())
    val pixelAddress = Input(UInt(16.W))
    val pixelData = Output(UInt(6.W))
  })
  val ppu = Module(new PpuCore)
  ppu.io.enable := io.enable
  ppu.io.power := 0.U.asTypeOf(ppu.io.power)
  ppu.io.cpu.address := io.cpu.address
  ppu.io.cpu.writeData := io.cpu.writeData
  ppu.io.cpu.read := io.cpu.read
  ppu.io.cpu.readStart := io.cpu.readStart
  ppu.io.cpu.writeStart := io.cpu.writeStart
  ppu.io.cpu.write := io.cpu.write
  io.cpu.readData := ppu.io.cpu.readData
  io.cpu.readMask := ppu.io.cpu.readMask
  io.nmi := ppu.io.nmi
  io.pixel := ppu.io.pixel
  io.debug := ppu.io.debug

  val address = ppu.io.memory.address
  val pattern = Mux(address < "h2000".U && address(3, 0) < 8.U, "h80".U, 0.U)
  val fixture = if (registerReadFixture) {
    Mux(address === "h2000".U, "h36".U, Mux(address === "h2001".U, "h47".U, pattern))
  } else pattern
  ppu.io.memory.readData := fixture

  val pixels = Mem(256 * 240, UInt(6.W))
  val index = RegInit(0.U(16.W))
  val capturing = RegInit(false.B)
  val frames = RegInit(0.U(32.W))
  val badRaster = RegInit(false.B)
  val active = capturing || ppu.io.pixel.frameStart
  val writeIndex = Mux(ppu.io.pixel.frameStart, 0.U, index)
  when(ppu.io.pixel.valid && active) {
    when(ppu.io.pixel.x =/= writeIndex(7, 0) || ppu.io.pixel.y =/= writeIndex(15, 8)) {
      badRaster := true.B
    }
    pixels(writeIndex) := ppu.io.pixel.color
    index := writeIndex + 1.U
    capturing := true.B
    when(ppu.io.pixel.frameEnd) { frames := frames + 1.U; capturing := false.B }
  }
  io.capturedFrames := frames
  io.rasterError := badRaster
  io.pixelData := pixels(io.pixelAddress)
}

class PpuSpec extends AnyFlatSpec with ChiselSim with PeekPokeAPI {
  private val warmupDots = 261 * 341 + 2

  private def defaultPower(dut: PpuCore): Unit = {
    dut.io.power.softReset.poke(false)
    dut.io.power.flags.poke(0)
    dut.io.power.loadOam.poke(false)
    dut.io.power.loadPalette.poke(false)
    dut.io.power.address.poke(0)
    dut.io.power.data.poke(0)
  }

  private final class Bench(dut: PpuHarness) {
    dut.io.enable.poke(true)
    dut.io.cpu.address.poke(0x2000)
    dut.io.cpu.writeData.poke(0)
    dut.io.cpu.read.poke(false)
    dut.io.cpu.readStart.poke(false)
    dut.io.cpu.writeStart.poke(false)
    dut.io.cpu.write.poke(false)
    dut.io.pixelAddress.poke(0)
    dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
    dut.clock.step(warmupDots)

    def cpuWrite(register: Int, data: Int): Unit = {
      dut.io.cpu.address.poke(0x2000 | (register & 7))
      dut.io.cpu.writeData.poke(data & 255)
      dut.io.cpu.write.poke(true); dut.clock.step(); dut.io.cpu.write.poke(false)
      dut.clock.step(3) // Allow the register/address synchronizers to settle.
    }
    def cpuRead(register: Int): Int = {
      dut.io.cpu.address.poke(0x2000 | (register & 7))
      dut.io.cpu.readStart.poke(true); dut.clock.step(); dut.io.cpu.readStart.poke(false)
      dut.io.cpu.read.poke(true)
      val result = dut.io.cpu.readData.peek().litValue.toInt
      dut.clock.step(); dut.io.cpu.read.poke(false); dut.clock.step(3)
      result
    }
    def address(value: Int): Unit = {
      cpuWrite(6, value >> 8); cpuWrite(6, value)
    }
    def data(value: Int): Unit = cpuWrite(7, value)
    def writeOam(values: Seq[Int]): Unit = {
      require(values.length == 256)
      cpuWrite(3, 0)
      values.foreach(cpuWrite(4, _))
    }
  }

  "PPU power-up" should "hold the four startup registers until pre-render and preserve RAM on reset" in {
    simulate(new PpuCore(preload = true)) { dut =>
      defaultPower(dut)
      val cpu = dut.io.cpu
      cpu.address.poke(0x2000); cpu.writeData.poke(0)
      cpu.read.poke(false); cpu.readStart.poke(false)
      cpu.write.poke(false); cpu.writeStart.poke(false)
      dut.io.memory.readData.poke(0)
      dut.io.enable.poke(false)
      dut.reset.poke(true)
      dut.io.power.flags.poke(0xa3)
      dut.io.power.loadOam.poke(true)
      for (i <- 0 until 256) {
        dut.io.power.loadPalette.poke(i < 32)
        dut.io.power.address.poke(i)
        dut.io.power.data.poke(255 - i)
        dut.clock.step()
      }
      dut.io.power.loadOam.poke(false)
      dut.clock.step(2)
      dut.reset.poke(false); dut.io.enable.poke(true)
      dut.io.debug.scanline.expect(0); dut.io.debug.dot.expect(0)
      dut.io.debug.status.expect(0xa0); dut.io.pixel.color.expect(63)

      def write(register: Int, value: Int): Unit = {
        cpu.address.poke(0x2000 | register); cpu.writeData.poke(value)
        cpu.writeStart.poke(true); dut.clock.step(); cpu.writeStart.poke(false)
        cpu.write.poke(true); dut.clock.step(); cpu.write.poke(false)
      }
      def address(v: Int): Unit = {
        write(6, v >> 8); write(6, v & 255); dut.clock.step(3)
        dut.io.debug.vramAddress.expect(v)
      }
      write(0, 0x80); write(1, 0x18); write(5, 0xaa); write(6, 0x20); write(6, 0x33)
      cpu.readData.expect(0x33) // Even ignored writes refresh the bus.
      dut.io.debug.control.expect(0); dut.io.debug.mask.expect(0)
      write(3, 2); cpu.address.poke(0x2004); dut.clock.step()
      cpu.readData.expect(0xe1) // Seed $fd with OAM attribute bits 2-4 absent.
      write(4, 0x41); write(3, 2)
      write(7, 0x55); dut.io.debug.vramAddress.expect(1)
      dut.clock.stepUntil(dut.io.debug.scanline, 261, 90000)
      dut.io.debug.dot.expect(0)
      write(0, 0x84) // start at dot 0, finish on the last locked dot
      dut.io.debug.control.expect(0)
      write(0, 0x80); dut.io.debug.control.expect(0x80)
      address(0x3f00); write(7, 0x2a); address(0x3f00)

      dut.io.enable.poke(false); dut.io.power.softReset.poke(true)
      dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
      dut.io.enable.poke(true)
      dut.io.debug.vramAddress.expect(0x3f00); dut.io.pixel.color.expect(0x2a)
      dut.io.debug.scanline.expect(0); dut.io.debug.dot.expect(0)
      cpu.address.poke(0x2004); dut.clock.step(); cpu.readData.expect(0x41)
      write(0, 0x90); dut.io.debug.control.expect(0)
      defaultPower(dut)
      dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
      dut.io.debug.vramAddress.expect(0); dut.io.pixel.color.expect(0)
    }
  }

  "PPU registers" should "implement status, OAM, PPUDATA buffering and palette mirrors" in {
    simulate(new PpuHarness(registerReadFixture = true)) { dut =>
      val bench = new Bench(dut)
      bench.cpuWrite(3, 0x42); bench.cpuWrite(4, 0xa5); bench.cpuWrite(3, 0x42)
      assert(bench.cpuRead(4) == 0xa1) // OAM attribute bits 2-4 are not stored.

      bench.address(0x2000)
      assert(bench.cpuRead(7) == 0)
      assert(bench.cpuRead(7) == 0x36)
      assert(bench.cpuRead(7) == 0x47)

      bench.address(0x3f10); bench.data(0x2a)
      bench.address(0x3f00)
      assert((bench.cpuRead(7) & 0x3f) == 0x2a)

      bench.cpuWrite(0, 0x80)
      dut.io.enable.poke(true)
      dut.clock.stepUntil(dut.io.nmi, 1, 90000)
      assert((dut.io.debug.status.peek().litValue.toInt & 0x80) != 0)
      assert((bench.cpuRead(2) & 0x80) != 0)
      dut.io.nmi.expect(false)
    }
  }

  "PPU open-bus decay" should "refresh only driven groups and count enabled dots exactly" in {
    simulate(new PpuCore) { dut =>
      val decayDots = 1786840
      defaultPower(dut)
      dut.io.memory.readData.poke(0xff)
      def resetPpu(): Unit = {
        dut.io.enable.poke(true)
        dut.io.cpu.address.poke(0x2000); dut.io.cpu.writeData.poke(0)
        dut.io.cpu.read.poke(false); dut.io.cpu.readStart.poke(false)
        dut.io.cpu.write.poke(false); dut.io.cpu.writeStart.poke(false)
        dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
        dut.clock.step(warmupDots)
      }
      def write(register: Int, value: Int): Unit = {
        dut.io.cpu.address.poke(0x2000 | register); dut.io.cpu.writeData.poke(value)
        dut.io.cpu.write.poke(true); dut.clock.step(); dut.io.cpu.write.poke(false)
      }
      def address(value: Int): Unit = {
        write(6, value >> 8); write(6, value & 255); dut.clock.step(3)
      }
      def read(register: Int, expected: Int, start: Boolean = false): Unit = {
        dut.io.cpu.address.poke(0x2000 | register)
        if (start) {
          dut.io.cpu.readStart.poke(true); dut.clock.step(); dut.io.cpu.readStart.poke(false)
        }
        dut.io.cpu.read.poke(true); dut.io.cpu.readData.expect(expected)
        dut.clock.step(); dut.io.cpu.read.poke(false)
      }
      def expectBus(value: Int): Unit = {
        // Observe a write-only register without issuing a refreshing read.
        dut.io.cpu.address.poke(0x2000); dut.io.cpu.readData.expect(value)
      }

      withClue("writes refresh every bit; disabled dots do not age the latch: ") {
        resetPpu()
        dut.io.enable.poke(false)
        write(2, 0xff) // Writes to the read-only status register still drive the latch.
        dut.clock.step(32); expectBus(0xff)
        dut.io.enable.poke(true); dut.clock.step(decayDots - 1); expectBus(0xff)
        dut.clock.step(); expectBus(0)
        dut.clock.step(3); expectBus(0) // Expired counters saturate instead of wrapping.
      }

      withClue("palette reads refresh bits 0-5 but retain the age of bits 6-7: ") {
        resetPpu()
        address(0x3f00); write(7, 0x3f); address(0x3f00)
        write(2, 0xff); dut.clock.step(decayDots - 16)
        read(7, 0xff) // Upper bits come from open bus, not palette RAM.
        dut.clock.step(14); expectBus(0xff)
        dut.clock.step(); expectBus(0x3f)
        dut.clock.step(decayDots - 16); expectBus(0x3f)
        dut.clock.step(); expectBus(0)
      }

      withClue("status reads refresh bits 5-7 but retain the age of bits 0-4: ") {
        resetPpu()
        // More than eight sprites with Y=0 set overflow on scanline zero.
        // Keep background disabled so sprite-zero hit remains clear.
        write(3, 0)
        for (_ <- 0 until 256) write(4, 0)
        write(1, 0x10)
        dut.clock.stepUntil(dut.io.debug.scanline, 241, 90000)
        dut.clock.step(2)
        write(1, 0); dut.clock.step() // Preserve overflow/vblank while stopping rendering.
        write(2, 0xff); dut.clock.step(16)
        read(2, 0xbf, start = true)
        dut.clock.step(decayDots - 19); expectBus(0xbf)
        dut.clock.step(); expectBus(0xa0)
        dut.clock.step(17); expectBus(0xa0)
        dut.clock.step(); expectBus(0)
      }

      for (register <- Seq(4, 7)) {
        withClue(s"register $register reads refresh all eight bits: ") {
          resetPpu()
          if (register == 4) {
            write(3, 0); write(4, 0xff); write(3, 0); dut.clock.step()
          } else {
            address(0x2000); read(7, 0); dut.clock.step(3)
          }
          write(2, 0xff); dut.clock.step(decayDots - 16)
          read(register, 0xff)
          dut.clock.step(decayDots - 1); expectBus(0xff)
          dut.clock.step(); expectBus(0)
        }
      }
    }
  }

  "PPU background renderer" should "emit one ordered 256x240 palette-index frame" in {
    simulate(new PpuHarness) { dut =>
      val bench = new Bench(dut)
      bench.address(0x3f00); bench.data(0x0f); bench.data(0x21)
      bench.cpuWrite(0, 0)
      bench.cpuWrite(5, 0); bench.cpuWrite(5, 0)
      bench.cpuWrite(1, 0x0a) // background plus leftmost eight pixels
      dut.io.enable.poke(true)
      dut.clock.stepUntil(dut.io.capturedFrames, 2, 100000)
      dut.io.rasterError.expect(false)
      for (y <- 0 until 240; x <- Seq(0, 1, 8)) {
        dut.io.pixelAddress.poke(y * 256 + x)
        dut.io.pixelData.expect(if (x == 1) 0x0f else 0x21)
      }
    }
  }

  "PPU sprite evaluation" should "retain the odd-dot OAM byte across master clock gaps" in {
    simulate(new PpuHarness) { dut =>
      val bench = new Bench(dut)
      bench.cpuWrite(3, 0); bench.cpuWrite(4, 0x5a); bench.cpuWrite(3, 0)
      bench.cpuWrite(1, 0x10)
      dut.clock.stepUntil(dut.io.debug.scanline, 0, 341)
      dut.clock.step(65)
      dut.io.cpu.address.poke(0x2004)
      dut.io.debug.dot.expect(65)
      dut.clock.step() // Issue primary OAM read.
      dut.io.enable.poke(false); dut.clock.step(3)
      dut.io.enable.poke(true); dut.clock.step() // Dot 66 latches the result.
      dut.io.cpu.readData.expect(0x5a)
    }
  }

  "PPU sprite renderer" should "compose OAM sprites with clipping, priority and status flags" in {
    simulate(new PpuHarness) { dut =>
      val bench = new Bench(dut)
      bench.address(0x3f00); bench.data(0x0f)
      bench.address(0x3f01); bench.data(0x21)
      bench.address(0x3f11); bench.data(0x16)

      val oam = Array.fill(256)(0)
      for (i <- 0 until 64) { oam(i * 4) = 0xf0 }
      // Y=0 selects scanline one. Y=$ff must not wrap onto scanline zero.
      // Nine sprites on scanline one exercise overflow. Sprite zero is behind
      // the opaque background; sprites one and two verify normal and X-flipped
      // foreground output respectively.
      for (i <- 0 until 9) {
        oam(i * 4) = 0
        oam(i * 4 + 1) = 0
        oam(i * 4 + 2) = 0
        oam(i * 4 + 3) = 100 + i
      }
      oam(2) = 0x20; oam(3) = 0
      oam(7) = 4
      oam(10) = 0x40; oam(11) = 16
      bench.writeOam(oam.toSeq)

      bench.cpuWrite(0, 0)
      bench.cpuWrite(5, 0); bench.cpuWrite(5, 0)
      bench.cpuWrite(1, 0x1e) // background/sprites and both left-edge enables
      dut.io.enable.poke(true)
      dut.clock.stepUntil(dut.io.capturedFrames, 3, 200000)
      dut.io.rasterError.expect(false)

      dut.io.pixelAddress.poke(256)
      dut.io.pixelData.expect(0x21) // sprite zero is behind the background
      dut.io.pixelAddress.poke(260)
      dut.io.pixelData.expect(0x16)
      dut.io.pixelAddress.poke(272)
      dut.io.pixelData.expect(0x21) // flipped sprite starts transparent
      dut.io.pixelAddress.poke(279)
      dut.io.pixelData.expect(0x16)
      assert((dut.io.debug.status.peek().litValue.toInt & 0x60) == 0x60)
    }
  }

  "PPU palette selectors" should "preserve every physical entry, CPU aliases and reset values" in {
    simulate(new PpuCore(inspector = true)) { dut =>
      defaultPower(dut)
      dut.io.enable.poke(true)
      dut.io.cpu.address.poke(0x2000); dut.io.cpu.writeData.poke(0)
      dut.io.cpu.read.poke(false); dut.io.cpu.readStart.poke(false); dut.io.cpu.writeStart.poke(false); dut.io.cpu.write.poke(false)
      dut.io.memory.readData.poke(0); dut.io.inspectAddress.get.poke(0)
      dut.reset.poke(true); dut.io.power.loadPalette.poke(true)
      for (i <- 0 until 32) { dut.io.power.address.poke(i); dut.clock.step() }
      dut.io.power.loadPalette.poke(false); dut.reset.poke(false)
      dut.clock.step(warmupDots)
      def write(register: Int, value: Int): Unit = {
        dut.io.cpu.address.poke(0x2000 + register); dut.io.cpu.writeData.poke(value)
        dut.io.cpu.write.poke(true); dut.clock.step(); dut.io.cpu.write.poke(false)
        dut.clock.step(3)
      }
      def address(index: Int): Unit = { write(6, 0x3f); write(6, index) }
      def physical(index: Int): Int = if ((index & 0x13) == 0x10) index & 15 else index
      val expected = Array.fill(32)(0)
      for (index <- 0 until 32) {
        val value = (index * 7 + 3) & 63
        address(index); write(7, value)
        expected(physical(index)) = value
      }
      for (index <- 0 until 32) {
        dut.io.inspectAddress.get.poke(index)
        dut.io.inspectData.get.expect(expected(index))
        address(index); dut.io.cpu.address.poke(0x2007); dut.io.cpu.read.poke(true)
        assert((dut.io.cpu.readData.peek().litValue.toInt & 63) == expected(physical(index)))
        dut.clock.step(); dut.io.cpu.read.poke(false)
      }
      dut.io.power.softReset.poke(true)
      dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
      for (index <- 0 until 32) {
        dut.io.inspectAddress.get.poke(index); dut.io.inspectData.get.expect(expected(index))
      }
    }
  }

  "PPU framebuffer writer" should "publish only a complete converted raster" in {
    val framebuffer = new FrameBuffer
    val writer = new PpuFrameWriter(framebuffer)
    assert(writer.accept(valid = true, 7, 7, 1, 0, frameStart = false, frameEnd = false).isEmpty)
    var published = Option.empty[Long]
    for (y <- 0 until 240; x <- 0 until 256) {
      published = writer.accept(valid = true, x, y, if (x == 0) 1 else 0, 0,
        frameStart = x == 0 && y == 0, frameEnd = x == 255 && y == 239).orElse(published)
    }
    assert(published.contains(1L))
    val rgba = ByteBuffer.allocate(framebuffer.byteSize)
    assert(framebuffer.copyLatest(0, rgba) == 1)
    val blue = NesPalette(1)
    assert((rgba.get(0) & 255) == (blue >> 16))
    assert((rgba.get(1) & 255) == ((blue >> 8) & 255))
    assert((rgba.get(2) & 255) == (blue & 255))
    assert((rgba.get(4) & 255) == 0x66)
  }
}
