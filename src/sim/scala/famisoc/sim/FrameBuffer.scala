package famisoc.sim

import java.nio.ByteBuffer
import java.util.Arrays

/** Host-only RGB framebuffer. One producer builds a frame; the window consumes
  * only published frames. Coordinates start at the top left, pixels are 0xRRGGBB.
  * A bounded double buffer drops obsolete presentation frames, never RTL cycles.
  */
final class FrameBuffer(val width: Int = 256, val height: Int = 240) {
  require(width > 0 && height > 0 && width.toLong * height <= Int.MaxValue / 4)
  val byteSize: Int = width * height * 4
  private var front = new Array[Int](width * height)
  private var back = new Array[Int](width * height)
  private var building = false
  private var serial = 0L

  def beginFrame(clearRgb: Int = 0): Unit = synchronized {
    require(!building, "Previous frame has not been published")
    Arrays.fill(back, clearRgb & 0xffffff)
    building = true
  }
  def writePixel(x: Int, y: Int, rgb: Int): Unit = synchronized {
    require(building, "Call beginFrame before writing pixels")
    require(x >= 0 && x < width && y >= 0 && y < height, "Pixel outside framebuffer")
    back(y * width + x) = rgb & 0xffffff
  }
  def writeRow(y: Int, rgb: Array[Int]): Unit = synchronized {
    require(building, "Call beginFrame before writing pixels")
    require(y >= 0 && y < height && rgb.length == width, "Invalid scanline")
    System.arraycopy(rgb, 0, back, y * width, width)
  }
  def endFrame(): Long = synchronized {
    require(building, "No frame is being built")
    val old = front; front = back; back = old
    building = false; serial += 1
    serial
  }
  /** Copies a coherent frame to reusable RGBA8 storage only when it changed.
    * Returns its sequence number. Initial sequence 0 is a black frame.
    */
  def copyLatest(after: Long, rgba: ByteBuffer): Long = synchronized {
    require(rgba.capacity() >= byteSize, "RGBA destination too small")
    if (serial != after) {
      rgba.clear()
      front.foreach { pixel =>
        rgba.put((pixel >> 16).toByte).put((pixel >> 8).toByte).put(pixel.toByte).put(255.toByte)
      }
      rgba.flip()
    }
    serial
  }
}

case class VideoViewport(x: Int, y: Int, width: Int, height: Int)
object VideoViewport {
  /** Square pixels, integer upscale with black bars; proportional downscale
    * below native size. Inputs are physical framebuffer pixels, not window units.
    */
  def fit(windowWidth: Int, windowHeight: Int, width: Int = 256, height: Int = 240): VideoViewport = {
    require(windowWidth >= 0 && windowHeight >= 0 && width > 0 && height > 0)
    if (windowWidth == 0 || windowHeight == 0) return VideoViewport(0, 0, 0, 0)
    val fit = math.min(windowWidth.toDouble / width, windowHeight.toDouble / height)
    val scale = if (fit >= 1) math.floor(fit) else fit
    val w = math.max(1, (width * scale).toInt)
    val h = math.max(1, (height * scale).toInt)
    VideoViewport((windowWidth - w) / 2, (windowHeight - h) / 2, w, h)
  }
}
