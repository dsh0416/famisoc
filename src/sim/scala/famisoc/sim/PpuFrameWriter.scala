package famisoc.sim

/** Host color conversion for the 2C02's 6-bit palette output. Values use the
  * stable FCEUX/FCEU NTSC palette; emphasis is applied as an RGB attenuation.
  */
object NesPalette {
  private val rgb = Array(
    0x666666, 0x002a88, 0x1412a7, 0x3b00a4, 0x5c007e, 0x6e0040, 0x6c0600, 0x561d00,
    0x333500, 0x0b4800, 0x005200, 0x004f08, 0x00404d, 0x000000, 0x000000, 0x000000,
    0xadadad, 0x155fd9, 0x4240ff, 0x7527fe, 0xa01acc, 0xb71e7b, 0xb53120, 0x994e00,
    0x6b6d00, 0x388700, 0x0c9300, 0x008f32, 0x007c8d, 0x000000, 0x000000, 0x000000,
    0xfffeff, 0x64b0ff, 0x9290ff, 0xc676ff, 0xf36aff, 0xfe6ecc, 0xfe8170, 0xea9e22,
    0xbcbe00, 0x88d800, 0x5ce430, 0x45e082, 0x48cdde, 0x4f4f4f, 0x000000, 0x000000,
    0xfffeff, 0xc0dfff, 0xd3d2ff, 0xe8c8ff, 0xfbc2ff, 0xfec4ea, 0xfeccc5, 0xf7d8a5,
    0xe4e594, 0xcfef96, 0xbdf4ab, 0xb3f3cc, 0xb5ebf2, 0xb8b8b8, 0x000000, 0x000000)

  def apply(color: Int, emphasis: Int = 0): Int = {
    val value = rgb(color & 63)
    var r = value >> 16; var g = (value >> 8) & 255; var b = value & 255
    // Emphasis bits emphasize R/G/B by attenuating the other two channels.
    if ((emphasis & 1) != 0) { g = g * 3 / 4; b = b * 3 / 4 }
    if ((emphasis & 2) != 0) { r = r * 3 / 4; b = b * 3 / 4 }
    if ((emphasis & 4) != 0) { r = r * 3 / 4; g = g * 3 / 4 }
    (r << 16) | (g << 8) | b
  }
}

/** Converts the PPU's native pixel edge stream into coherent published frames.
  * It deliberately ignores partial startup frames and publishes only after all
  * 61,440 pixels arrived in raster order.
  */
final class PpuFrameWriter(buffer: FrameBuffer) {
  require(buffer.width == 256 && buffer.height == 240, "PPU requires a 256x240 framebuffer")
  private var active = false
  private var expected = 0

  def accept(valid: Boolean, x: Int, y: Int, color: Int, emphasis: Int,
             frameStart: Boolean, frameEnd: Boolean): Option[Long] = {
    if (!valid) return None
    if (frameStart) {
      require(x == 0 && y == 0, "Invalid PPU frame-start coordinate")
      require(!active, "New PPU frame started before the previous frame ended")
      buffer.beginFrame()
      active = true
      expected = 0
    }
    if (!active) return None
    require(y * 256 + x == expected, s"Non-raster PPU pixel ($x,$y), expected ${expected & 255},${expected >> 8}")
    buffer.writePixel(x, y, NesPalette(color, emphasis))
    expected += 1
    if (frameEnd) {
      require(x == 255 && y == 239 && expected == 256 * 240, "Incomplete PPU frame")
      active = false
      Some(buffer.endFrame())
    } else None
  }
}
