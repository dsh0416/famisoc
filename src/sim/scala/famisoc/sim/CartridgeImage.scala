package famisoc.sim

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.zip.CRC32

/** Same NTSC board limits as the native loader. Offline captures always start
  * with empty cartridge RAM and never open or update a player's save file.
  */
case class CartridgeImage(prg: Array[Byte], chr: Array[Byte], crc32: Long, mapper: Int,
                          vertical: Boolean, fourScreen: Boolean, busConflicts: Boolean, prgRamSize: Int) {
  def chrRam: Boolean = chr.isEmpty
  private def writeHex(directory: Path, kind: String, bytes: Array[Byte]): String = {
    Files.createDirectories(directory)
    val path = directory.resolve(f"mapper-$mapper-$crc32%08x-$kind.hex").toAbsolutePath
    val hex = Array.tabulate(256)(i => f"$i%02x\n")
    Files.writeString(path, bytes.iterator.map(b => hex(b & 255)).mkString, StandardCharsets.US_ASCII)
    path.toString.replace('\\', '/')
  }
  def writePrgHex(directory: Path): String = writeHex(directory, "prg", prg)
  def writeRamHex(directory: Path): String = writeHex(directory, "ram", new Array[Byte](8192))
  def writeChrHex(directory: Path): String = writeHex(directory, "chr", if (chrRam) new Array[Byte](8192) else chr)
}

object CartridgeImage {
  def read(path: Path): CartridgeImage = parse(Files.readAllBytes(path))

  private def validBanks(mapper: Int, prg: Int, chr: Int): Boolean = {
    // Bank masks implement address-line mirroring, so sizes must be powers of two.
    Integer.bitCount(prg) == 1 && Integer.bitCount(chr) <= 1 && (mapper match {
      case 0 => prg <= 2 && chr <= 1
      case 1 => prg >= 2 && ((prg <= 16 && chr <= 16) || (prg == 32 && chr == 0))
      case 2 => prg >= 2 && prg <= 32 && chr <= 1
      case 3 => prg <= 2 && chr >= 1 && chr <= 32
      case 4 => prg >= 2 && prg <= 32 && chr <= 32
      case 7 => prg >= 2 && prg <= 16 && chr <= 1
      case _ => false
    })
  }

  def parse(bytes: Array[Byte]): CartridgeImage = {
    require(bytes.length >= 16, "Truncated NES header")
    def h(i: Int): Int = bytes(i) & 255
    require(Seq(0x4e, 0x45, 0x53, 0x1a).indices.forall(i => h(i) == Seq(0x4e, 0x45, 0x53, 0x1a)(i)), "Not an iNES/NES 2.0 file")
    val nes2 = (h(7) & 12) == 8
    require(nes2 || (h(7) & 12) == 0, "Unsupported NES header format")
    val mapper = (h(6) >> 4) | (h(7) & 240) | (if (nes2) (h(8) & 15) << 8 else 0)
    val submapper = if (nes2) h(8) >> 4 else 0
    val battery = (h(6) & 2) != 0
    val fourScreen = (h(6) & 8) != 0
    require(submapper == 0 || (submapper <= 2 && Set(2, 3, 7).contains(mapper)),
      s"Unsupported submapper $submapper for mapper $mapper")
    require((h(7) & 3) == 0, "VS/PlayChoice/extended console not supported")
    require((h(6) & 4) == 0 && (!fourScreen || mapper == 4), "Unsupported trainer or four-screen board")
    require(if (nes2) (h(12) & 3) == 0 else (h(9) & 1) == 0, "Only NTSC ROMs are supported")
    require(validBanks(mapper, h(4), h(5)), s"Unsupported mapper $mapper or PRG/CHR sizes")
    require(!nes2 || (h(9) == 0 && h(11) == (if (h(5) == 0) 7 else 0) && h(14) == 0),
      "Expected CHR ROM or 8 KiB CHR RAM without extended or miscellaneous ROMs")
    val ram = if (nes2) {
      require(battery == ((h(10) >> 4) != 0) && (!battery || (h(10) & 15) == 0),
        "Expected one volatile or battery-backed PRG RAM chip")
      val shift = if (battery) h(10) >> 4 else h(10)
      require(shift == 0 || (5 to 7).contains(shift), "Expected 0/2/4/8 KiB PRG RAM")
      if (shift == 0) 0 else 64 << shift
    } else {
      require(h(8) <= 1, "Expected at most one 8 KiB PRG RAM bank")
      if (battery || mapper == 1 || mapper == 4 || h(8) == 1) 8192 else 0
    }
    val prgSize = h(4) * 16384
    require(bytes.length == 16 + prgSize + h(5) * 8192, "Truncated ROM or unexpected trailing data")
    val crc = new CRC32; crc.update(bytes, 16, bytes.length - 16)
    CartridgeImage(bytes.slice(16, 16 + prgSize), bytes.drop(16 + prgSize), crc.getValue,
      mapper, (h(6) & 1) != 0, fourScreen, submapper == 2, ram)
  }
}
