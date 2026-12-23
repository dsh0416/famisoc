package famisoc.sim

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import java.nio.file.{Files, Paths}
import javax.imageio.ImageIO
import org.scalatest.flatspec.AnyFlatSpec

object AudioTestRom {
  // Match the Zig fixtures. Clear the power-on flag and poll two VBlanks
  // before writing registers protected by the PPU warm-up interval.
  val startup = Seq(0x78, 0xd8, 0xa2, 0xff, 0x9a, 0x2c, 2, 0x20,
    0x2c, 2, 0x20, 0x10, 0xfb, 0x2c, 2, 0x20, 0x10, 0xfb)
  val loopOffset = startup.length + 5

  /** Original tiny test program, no commercial ROM data. NMI starts a pulse. */
  def bytes(banks: Int = 1, nes2: Boolean = true): Array[Byte] = {
    val image = Array.fill[Byte](16 + banks * 16384 + 8192)(0)
    Seq(0x4e, 0x45, 0x53, 0x1a, banks, 1, 0, if (nes2) 8 else 0).zipWithIndex.foreach {
      case (b, i) => image(i) = b.toByte
    }
    def put(offset: Int, code: Int*): Unit = code.zipWithIndex.foreach { case (b, i) => image(16 + offset + i) = b.toByte }
    val page = if (banks == 1) 0xc0 else 0x80
    put(0, startup: _*)
    put(startup.length, 0xa9, 0x80, 0x8d, 0x00, 0x20, 0x4c, loopOffset, page)
    put(0x100, 0x48, 0xa9, 0x01, 0x8d, 0x15, 0x40,
      0xa9, 0xbf, 0x8d, 0x00, 0x40, 0xa9, 0x08, 0x8d, 0x01, 0x40,
      0xa9, 0xfd, 0x8d, 0x02, 0x40, 0xa9, 0x08, 0x8d, 0x03, 0x40, 0x68, 0x40)
    put(banks * 16384 - 6, 0x00, page + 1, 0x00, page, 0x00, page + 1)
    image
  }
}

class RomImageSpec extends AnyFlatSpec {
  "NROM loader" should "accept iNES and NES2 fixed-bank images and reject unsupported inputs" in {
    for (banks <- 1 to 2; nes2 <- Seq(false, true)) {
      val rom = CartridgeImage.parse(AudioTestRom.bytes(banks, nes2))
      assert(rom.prg.length == banks * 16384 && rom.chr.length == 8192 && !rom.vertical)
    }
    def reject(offset: Int, value: Int): Unit = {
      val image = AudioTestRom.bytes(); image(offset) = value.toByte
      intercept[IllegalArgumentException](CartridgeImage.parse(image))
    }
    Seq(0 -> 0, 4 -> 0, 5 -> 0, 6 -> 0x10, 6 -> 4, 6 -> 2, 6 -> 8,
      7 -> 9, 7 -> 4, 8 -> 1, 8 -> 16, 9 -> 1, 10 -> 1, 11 -> 1,
      12 -> 1, 12 -> 2, 14 -> 1).foreach { case (i, v) => reject(i, v) }
    intercept[IllegalArgumentException](CartridgeImage.parse(Array.emptyByteArray))
    intercept[IllegalArgumentException](CartridgeImage.parse(AudioTestRom.bytes().dropRight(1)))
    intercept[IllegalArgumentException](CartridgeImage.parse(AudioTestRom.bytes() :+ 0.toByte))
    val vertical = AudioTestRom.bytes(); vertical(6) = 1
    assert(CartridgeImage.parse(vertical).vertical)
    val legacyRam = AudioTestRom.bytes(nes2 = false); legacyRam(8) = 1
    assert(CartridgeImage.parse(legacyRam).prgRamSize == 8192)
    legacyRam(8) = 2
    intercept[IllegalArgumentException](CartridgeImage.parse(legacyRam))
    val chrRam = AudioTestRom.bytes().dropRight(8192)
    chrRam(5) = 0
    intercept[IllegalArgumentException](CartridgeImage.parse(chrRam))
    chrRam(11) = 7
    for (shift <- 5 to 7) {
      chrRam(10) = shift.toByte
      val rom = CartridgeImage.parse(chrRam)
      assert(rom.chrRam && rom.prgRamSize == (64 << shift))
    }
  }
  "Banked ROM loader" should "decode mapper geometry, submappers, four-screen wiring and RAM" in {
    for (mapper <- Seq(1, 2, 3, 4, 7)) {
      val image = AudioTestRom.bytes(if (mapper == 3) 2 else 4, nes2 = false)
      image(6) = (mapper << 4).toByte
      val cart = CartridgeImage.parse(image)
      assert(cart.mapper == mapper && !cart.busConflicts)
      assert(cart.prgRamSize == (if (mapper == 1 || mapper == 4) 8192 else 0))
    }
    val mmc3 = AudioTestRom.bytes(8)
    mmc3(6) = 0x4a
    mmc3(10) = 0x70
    val cart = CartridgeImage.parse(mmc3)
    assert(cart.fourScreen && cart.prgRamSize == 8192)
    mmc3(10) = 0x77
    intercept[IllegalArgumentException](CartridgeImage.parse(mmc3))
    val cnrom = AudioTestRom.bytes(2) ++ new Array[Byte](3 * 8192)
    cnrom(5) = 4
    cnrom(6) = 0x30
    cnrom(8) = 0x20
    assert(CartridgeImage.parse(cnrom).busConflicts)
    cnrom(8) = 0x30
    intercept[IllegalArgumentException](CartridgeImage.parse(cnrom))
    val oddSize = AudioTestRom.bytes(3)
    oddSize(6) = 0x20
    intercept[IllegalArgumentException](CartridgeImage.parse(oddSize))
  }
  "PCM WAV" should "round-trip signed samples without requiring an audio device" in {
    val path = Paths.get("generated/audio/pcm-roundtrip.wav")
    val samples = Array[Short](Short.MinValue, -1, 0, 1, Short.MaxValue)
    PcmWave.write(path, samples)
    assert(PcmWave.read(path).sameElements(samples))
    assert(Files.size(path) == 54)
  }
}

class RomAudioSpec extends AnyFlatSpec with ChiselSim {
  "Audio PPU stub" should "generate VBlank, gate NMI and clear status on read" in {
    simulate(new AudioPpuStub) { dut =>
      dut.io.enable.poke(false); dut.io.bus.address.poke(0x2000)
      dut.io.bus.writeData.poke(0); dut.io.bus.write.poke(false); dut.io.bus.read.poke(false)
      dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
      dut.io.enable.poke(true); dut.clock.step(241 * 341 + 1)
      dut.io.bus.address.poke(0x2002); dut.io.bus.readData.expect(0)
      dut.clock.step(); dut.io.bus.readData.expect(0x80); dut.io.nmi.expect(false)
      dut.io.bus.address.poke(0x2000); dut.io.bus.writeData.poke(0x80)
      dut.io.bus.write.poke(true); dut.clock.step(); dut.io.bus.write.poke(false)
      dut.io.nmi.expect(true)
      dut.io.bus.address.poke(0x2002); dut.io.bus.read.poke(true)
      dut.io.bus.readData.expect(0x80); dut.clock.step(); dut.io.bus.read.poke(false)
      dut.io.nmi.expect(false); dut.io.bus.readData.expect(0)
      dut.clock.step(262 * 341); dut.io.nmi.expect(true)
      dut.clock.step(20 * 341); dut.io.nmi.expect(false)
    }
  }
  "ROM audio path" should "boot both NROM sizes, service NMIs and capture non-silent real APU PCM" in {
    for (banks <- 1 to 2) {
      val rom = CartridgeImage.parse(AudioTestRom.bytes(banks))
      simulate(new RomAudioHarness(rom, Paths.get("generated/rom-audio-test")),
        settings = AudioSimulation.settings[RomAudioHarness]) { dut =>
        val result = RomAudioRendering.render(dut, 4800, Paths.get(s"generated/audio/test-nrom$banks.apu.csv"))
        assert(result.samples.length == 4800)
        assert(result.frames == 6 && result.nmis == 4)
        assert(result.writes == 20)
        assert(result.samples.exists(s => math.abs(s.toInt) > 100))
        assert(!result.samples.exists(s => s == Short.MinValue || s == Short.MaxValue))
        val loop = (if (banks == 1) 0xc000 else 0x8000) + AudioTestRom.loopOffset
        assert(result.pc >= loop && result.pc <= loop + 2)
        PcmWave.write(Paths.get(s"generated/audio/test-nrom$banks.wav"), result.samples)
      }
    }
  }
}

class FastRomAudioSpec extends AnyFlatSpec with ChiselSim {
  implicit private val fastCompilation: svsim.CommonSettingsModifications = AudioSimulation.optimizeForSpeed

  "Fast ROM audio path" should "execute a UxROM bank switch before a DAC write" in {
    val bytes = AudioTestRom.bytes(4)
    bytes(6) = 0x20
    // Reset in the fixed bank at $C000. Bank two writes the DAC and loops.
    def put(offset: Int, code: Int*): Unit =
      code.zipWithIndex.foreach { case (b, i) => bytes(16 + offset + i) = b.toByte }
    put(0xfffc, 0, 0xc0)
    put(0xc000, 0xa9, 2, 0x8d, 0, 0x80, 0x4c, 0, 0x80)
    put(0x8000, 0xa9, 0x25, 0x8d, 0x11, 0x40, 0x4c, 5, 0x80)
    simulate(new FastRomAudioHarness(CartridgeImage.parse(bytes), Paths.get("generated/rom-audio-fast-test")),
      settings = AudioSimulation.fastSettings[FastRomAudioHarness]) { dut =>
      dut.sampleAddress.poke(0); dut.eventAddress.poke(0); dut.frameAddress.poke(0)
      dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
      dut.clock.step(3 * 64)
      dut.jammed.expect(false); dut.eventCount.expect(1)
      assert((dut.eventData.peek().litValue & 0xffff) == 0x1125)
    }
  }

  "Fast ROM audio path" should "preserve CPU/APU execution while compressing idle master clocks" in {
    for (banks <- 1 to 2) {
      val rom = CartridgeImage.parse(AudioTestRom.bytes(banks))
      val directory = Paths.get("generated/rom-audio-fast-test")
      simulate(new FastRomAudioHarness(rom, directory),
        settings = AudioSimulation.fastSettings[FastRomAudioHarness]) { dut =>
        val result = FastRomAudioRendering.render(dut, 4800,
          Paths.get(s"generated/audio/test-fast-nrom$banks.apu.csv"))
        assert(result.samples.length == 4800)
        assert(result.frames == 6 && result.nmis == 4)
        assert(result.writes == 20)
        assert(result.samples.exists(s => math.abs(s.toInt) > 100))
        assert(!result.samples.exists(s => s == Short.MinValue || s == Short.MaxValue))
        val loop = (if (banks == 1) 0xc000 else 0x8000) + AudioTestRom.loopOffset
        assert(result.pc >= loop && result.pc <= loop + 2)
        if (banks == 1) {
          val frame = Paths.get("generated/video/test-fast-nrom.png")
          PpuFrameCapture.writeNext(dut, frame)
          val image = ImageIO.read(frame.toFile)
          assert(image.getWidth == 256 && image.getHeight == 240)
        }
      }
    }
  }
}
