package famisoc.sim

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.zip.CRC32

/** Strict, deliberately small loader; unsupported cartridges must fail loudly. */
case class NromImage(prg: Array[Byte], chr: Array[Byte], vertical: Boolean, crc32: Long, prgRamSize: Int) {
  def chrRam: Boolean = chr.isEmpty
  private def writeHex(directory: Path, kind: String, bytes: Array[Byte]): Path = {
    Files.createDirectories(directory)
    val path = directory.resolve(f"nrom-$crc32%08x-$kind.hex").toAbsolutePath
    Files.writeString(path, bytes.map(b => f"${b & 255}%02x").mkString("\n") + "\n", StandardCharsets.US_ASCII)
    path
  }
  def writePrgHex(directory: Path): Path = writeHex(directory, "prg", prg)
  def writeChrHex(directory: Path): Path = writeHex(directory, "chr", if (chrRam) new Array[Byte](8192) else chr)
}

object NromImage {
  def read(path: Path): NromImage = parse(Files.readAllBytes(path))
  def parse(bytes: Array[Byte]): NromImage = {
    require(bytes.length >= 16, "Truncated NES header")
    def h(i: Int): Int = bytes(i) & 255
    require(Seq(0x4e, 0x45, 0x53, 0x1a).indices.forall(i => h(i) == Seq(0x4e, 0x45, 0x53, 0x1a)(i)), "Not an iNES/NES 2.0 file")
    val nes2 = (h(7) & 12) == 8
    require(nes2 || (h(7) & 12) == 0, "Unsupported NES header format")
    val mapper = (h(6) >> 4) | (h(7) & 240) | (if (nes2) (h(8) & 15) << 8 else 0)
    require(mapper == 0 && (!nes2 || (h(8) >> 4) == 0), "Only mapper 0, submapper 0 is supported")
    require((h(7) & 3) == 0, "VS/PlayChoice/extended console not supported")
    require((h(6) & 14) == 0, "Trainer, battery and four-screen boards are not supported")
    require(if (nes2) (h(12) & 3) == 0 else (h(9) & 1) == 0, "Only NTSC ROMs are supported")
    require((h(4) == 1 || h(4) == 2) && h(5) <= 1, "Expected 16/32 KiB PRG and 8 KiB CHR ROM or RAM")
    require(!nes2 || (h(9) == 0 && h(11) == (if (h(5) == 0) 7 else 0) && h(14) == 0),
      "Expected a single 8 KiB CHR device without extended or miscellaneous ROMs")
    val ram = if (nes2) {
      require(h(10) == 0 || (5 to 7).contains(h(10)), "Expected 0/2/4/8 KiB volatile PRG RAM")
      if (h(10) == 0) 0 else 64 << h(10)
    } else {
      require(h(8) <= 1, "Expected at most one 8 KiB PRG RAM bank")
      h(8) * 8192
    }
    val prgSize = h(4) * 16384
    require(bytes.length == 16 + prgSize + h(5) * 8192, "Truncated ROM or unexpected trailing data")
    val crc = new CRC32; crc.update(bytes, 16, bytes.length - 16)
    NromImage(bytes.slice(16, 16 + prgSize), bytes.drop(16 + prgSize), (h(6) & 1) != 0, crc.getValue, ram)
  }
}
