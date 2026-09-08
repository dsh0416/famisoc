package famisoc.sim

import chisel3._
import chisel3.util.Cat
import chisel3.simulator.{ChiselSim, PeekPokeAPI}
import java.nio.{ByteBuffer, ByteOrder}
import java.nio.file.{Files, Paths}
import scala.collection.mutable.ArrayBuffer

class NativeReferenceHarness(size: Int, prg: String, chr: String, vertical: Boolean, directory: String)
  extends FastRomAudioHarness(size, prg, chr, vertical) {
  val cpuState = IO(Output(UInt(48.W)))
  val cycleCount = IO(Output(UInt(64.W)))
  cpuState := Cat(cpu.io.debug.opcode, cpu.io.debug.status, cpu.io.debug.sp, cpu.io.debug.y, cpu.io.debug.x, cpu.io.debug.a)
  cycleCount := cpuCycles
  val completeWriter = Module(new PpuFrameFileWriter(directory))
  completeWriter.clock := clock; completeWriter.reset := reset.asBool
  completeWriter.valid := ppu.io.pixel.valid
  completeWriter.pixel := Cat(ppu.io.pixel.emphasis, ppu.io.pixel.color)
  completeWriter.frameStart := ppu.io.pixel.frameStart; completeWriter.frameEnd := ppu.io.pixel.frameEnd
  completeWriter.frameNumber := completedFrames + 1.U
}

/** Differential oracle using the pre-migration fast harness. No desktop or device. */
object NativeReference extends ChiselSim with PeekPokeAPI {
  implicit private val fastCompilation: svsim.CommonSettingsModifications = AudioSimulation.optimizeForSpeed
  def main(args: Array[String]): Unit = {
    val directory = Paths.get(args.headOption.getOrElse("generated/native-reference")).toAbsolutePath
    Files.createDirectories(directory)
    val seconds = args.lift(1).map(_.toDouble).getOrElse(0.1)
    require(seconds > 0 && seconds <= 120)
    for (banks <- 1 to 2; vertical <- Seq(false, true); graphics <- Seq(false, true)) {
      val bytes = if(graphics) NativeGraphicsRom.bytes(banks) else AudioTestRom.bytes(banks)
      bytes(6) = (if(vertical) 1 else 0).toByte
      val name = s"nrom-$banks-${if(vertical) "v" else "h"}${if(graphics) "-graphics" else ""}"
      Files.write(directory.resolve(s"$name.nes"), bytes)
      val rom = NromImage.parse(bytes)
      val prg = rom.writePrgHex(directory); val chr = rom.writeChrHex(directory)
      val framesDirectory = directory.resolve(s"$name-frames")
      Files.createDirectories(framesDirectory)
      simulate(new NativeReferenceHarness(rom.prg.length, prg.toString, chr.toString, vertical, framesDirectory.toString),
        settings = AudioSimulation.fastSettings[NativeReferenceHarness]) { dut =>
        dut.sampleAddress.poke(0); dut.eventAddress.poke(0); dut.frameAddress.poke(0)
        dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
        val dots = math.round(seconds * 48000.0 * 13125.0 / 352.0 * 3.0)
        val samples = ArrayBuffer.empty[Short]
        val trace = Files.newBufferedWriter(directory.resolve(s"$name.apu.csv"))
        trace.write("cpu_cycle,address,data\n")
        var elapsed = 0L; var eventsRead = 0L; var previous = 0.0; var dc = 0.0
        val alpha = math.exp(-2 * math.Pi * 90 / 48000)
        try while(elapsed < dots) {
          val count = math.min(4096L, dots - elapsed).toInt
          dut.clock.step(count); elapsed += count
          require(!dut.jammed.peek().litToBoolean)
          val written = dut.sampleCount.peek().litValue.toInt
          while(samples.length < written) {
            dut.sampleAddress.poke(samples.length & 4095)
            var packed = dut.sampleData.peek().litValue
            for(_ <- 0 until math.min(256, written - samples.length)) {
              val record = (packed & 0xffffffffL).toLong; packed >>= 32
              val input = (record & 0x3ffffffL).toDouble / (record >> 26)
              dc = input - previous + alpha * dc; previous = input
              samples += math.max(-32768, math.min(32767, math.round(dc).toInt)).toShort
            }
          }
          val events = dut.eventCount.peek().litValue.toLong
          while(eventsRead < events) {
            dut.eventAddress.poke(eventsRead & 4095); val event = dut.eventData.peek().litValue
            trace.write(f"${event >> 16},${0x4000 | ((event >> 8) & 255).toInt}%04x,${(event & 255).toInt}%02x\n")
            eventsRead += 1
          }
        } finally trace.close()
        val pcm = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        samples.foreach(pcm.putShort)
        Files.write(directory.resolve(s"$name.pcm"), pcm.array())
        val pixels = ByteBuffer.allocate(256*240*2).order(ByteOrder.LITTLE_ENDIAN)
        for(y <- 0 until 240) {
          dut.frameAddress.poke(y); var packed = dut.frameData.peek().litValue
          for(_ <- 0 until 256) { pixels.putShort((packed & 511).toShort); packed >>= 9 }
        }
        Files.write(directory.resolve(s"$name.ppu"), pixels.array())
        Files.writeString(directory.resolve(s"$name.state"),
          s"$dots,${dut.pc.peek().litValue},${dut.frames.peek().litValue},${dut.nmis.peek().litValue},$eventsRead,${dut.cycleCount.peek().litValue},${dut.cpuState.peek().litValue}\n")
        for(frame <- 1 to dut.frames.peek().litValue.toInt) {
          val filename = f"frame-$frame%08d.ppu"
          Files.copy(framesDirectory.resolve(filename), directory.resolve(s"$name.$filename"), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
      }
    }
  }
}

/** Original graphics fixture: stripes, palette writes and observable CIRAM mirroring. */
object NativeGraphicsRom {
  def bytes(banks: Int): Array[Byte] = {
    val image = AudioTestRom.bytes(banks)
    val code = ArrayBuffer[Int](0x78,0xd8,0xa2,0xff,0x9a)
    def write(address: Int, value: Int): Unit = code ++= Seq(0xa9,value,0x8d,address & 255,address >> 8)
    write(0x2000,0); write(0x2001,0)
    code ++= Seq(0xad,2,0x20)
    def address(value: Int): Unit = { write(0x2006,value >> 8); write(0x2006,value & 255) }
    address(0x3f00); Seq(0x0f,0x01,0x21,0x30).foreach(write(0x2007,_))
    address(0x2000); write(0x2007,1)
    address(0x2400); write(0x2007,2)
    write(0x2005,0); write(0x2005,0); write(0x2000,0x80); write(0x2001,0x0a)
    val loop = (if(banks == 1) 0xc000 else 0x8000) + code.length
    code ++= Seq(0x4c,loop & 255,loop >> 8)
    code.zipWithIndex.foreach { case (b,i) => image(16+i)=b.toByte }
    val chr = 16 + banks*16384
    for(y <- 0 until 8) { image(chr+y)=0xaa.toByte; image(chr+16+8+y)=0xff.toByte; image(chr+32+y)=0xff.toByte; image(chr+32+8+y)=0xff.toByte }
    image
  }
}
