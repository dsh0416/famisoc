package famisoc.sim

import java.awt.{Color, Font}
import java.awt.image.BufferedImage
import java.nio.file.{Path, Paths}
import javax.imageio.ImageIO

/** Explicit display fixture, never presented as PPU or ROM output. */
object VideoTestPattern {
  val colors: Array[Int] = Array(0xffffff, 0xffff00, 0x00ffff, 0x00ff00, 0xff00ff, 0xff0000, 0x0000ff, 0x000000)
  private val background = {
    val image = new BufferedImage(256, 240, BufferedImage.TYPE_INT_RGB)
    val g = image.createGraphics()
    try {
      g.setColor(new Color(0x101820)); g.fillRect(0, 0, 256, 240)
      g.setColor(Color.WHITE); g.setFont(new Font(Font.MONOSPACED, Font.BOLD, 18))
      g.drawString("FAMISOC", 18, 35)
      g.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12)); g.drawString("FRAMEBUFFER DISPLAY TEST", 18, 56)
      g.setColor(new Color(0xffc857)); g.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 10))
      g.drawString("NO PPU / NOT GAME VIDEO", 18, 76)
      for (i <- colors.indices) { g.setColor(new Color(colors(i))); g.fillRect(i * 32, 96, 32, 64) }
      for (y <- 176 until 208; x <- 0 until 256) {
        image.setRGB(x, y, if (((x ^ y) & 1) == 0) 0xffffff else 0x000000)
      }
      for ((x, y, color) <- Seq((0, 0, 0xff0000), (248, 0, 0x00ff00), (0, 232, 0x0000ff), (248, 232, 0xffffff))) {
        g.setColor(new Color(color)); g.fillRect(x, y, 8, 8)
      }
    } finally g.dispose()
    image
  }
  def publish(buffer: FrameBuffer, tick: Long): Unit = {
    require(buffer.width == 256 && buffer.height == 240)
    buffer.beginFrame()
    val row = new Array[Int](256)
    for (y <- 0 until 240) {
      background.getRGB(0, y, 256, 1, row, 0, 256)
      if (y >= 216 && y < 224) {
        val x = ((tick % 249 + 249) % 249).toInt
        java.util.Arrays.fill(row, x, x + 8, 0xffc857)
      }
      buffer.writeRow(y, row)
    }
    buffer.endFrame()
  }
}

/** Desktop ROM entry point; explicit video-only diagnostic modes remain available.
  * PPU is not yet connected, so ROM mode shows status and plays CPU/APU output.
  */
object Simulator {
  private val usage = "Simulator --video-test [--scale 3] [--frames N] [--screenshot file.png] | --video-smoke"
  def main(args: Array[String]): Unit = {
    if (args.toSeq == Seq("--video-smoke")) { VideoWindowSmoke.run(); return }
    if (!args.headOption.contains("--video-test")) { SimulatorDesktop.run(args); return }
    require(args.headOption.contains("--video-test"), usage)
    var scale = 3; var limit = Long.MaxValue; var screenshot: Option[Path] = None
    var i = 1
    while (i < args.length) {
      require(i + 1 < args.length, usage)
      args(i) match {
        case "--scale" => scale = args(i + 1).toInt
        case "--frames" => limit = args(i + 1).toLong
        case "--screenshot" => screenshot = Some(Paths.get(args(i + 1)))
        case _ => throw new IllegalArgumentException(usage)
      }
      i += 2
    }
    require(limit > 0 && scale >= 1 && scale <= 8, usage)
    val frames = new FrameBuffer
    println("Display test only: no PPU, ROM, controller input or audio. Escape / window close exits.")
    val window = new SimulatorWindow(frames, "FamiSoC Simulator | DISPLAY TEST - PPU NOT CONNECTED", scale)
    try {
      var tick = 0L
      while (window.isOpen && tick < limit && !Thread.currentThread().isInterrupted) {
        VideoTestPattern.publish(frames, tick)
        window.draw(if (tick == 0) screenshot else None)
        tick += 1
        // Bound CPU usage even if the driver ignores the swap interval.
        Thread.sleep(1)
      }
    } finally window.close()
  }
}

/** Opt-in real GL readback test, not run on headless CI. Uses our framebuffer,
  * not desktop capture. Checks orientation, channel order, nearest scaling,
  * letterboxing, resize, drawing an unchanged frame, and reopening resources.
  */
object VideoWindowSmoke {
  def verify(path: Path, markerX: Int): Unit = {
    val image = ImageIO.read(path.toFile)
    val view = VideoViewport.fit(image.getWidth, image.getHeight)
    require(view.width >= 256 && view.height >= 240, "Smoke test needs at least native resolution")
    val scale = view.width / 256
    // Convert GL bottom-left viewport origin to image top-left.
    val top = image.getHeight - view.y - view.height
    def pixel(x: Int, y: Int, rgb: Int): Unit = {
      val actual = image.getRGB(view.x + x * scale, top + y * scale) & 0xffffff
      require(actual == rgb, f"Display pixel ($x,$y): $actual%06x != $rgb%06x")
    }
    pixel(2, 2, 0xff0000); pixel(253, 2, 0x00ff00)
    pixel(2, 237, 0x0000ff); pixel(253, 237, 0xffffff)
    for (i <- VideoTestPattern.colors.indices) pixel(i * 32 + 16, 120, VideoTestPattern.colors(i))
    for (x <- 0 until 32) pixel(x, 180, if ((x & 1) == 0) 0xffffff else 0)
    pixel(markerX, 219, 0xffc857)
    pixel(if (markerX == 0) 100 else 0, 219, 0x101820)
    for (y <- 0 until image.getHeight; x <- 0 until image.getWidth
         if x < view.x || x >= view.x + view.width || y < top || y >= top + view.height) {
      require((image.getRGB(x, y) & 0xffffff) == 0, "Non-black letterbox")
    }
  }
  def run(): Unit = {
    val frames = new FrameBuffer
    for (pass <- 0 until 2) {
      VideoTestPattern.publish(frames, 0)
      val window = new SimulatorWindow(frames, "FamiSoC | AUTOMATED DISPLAY TEST", 2)
      try {
        val native = Paths.get(s"generated/video/window-$pass.png")
        window.draw(); window.draw(Some(native)); verify(native, 0)
        VideoTestPattern.publish(frames, 100)
        window.resize(900, 700)
        for (_ <- 0 until 4) window.draw()
        val resized = Paths.get(s"generated/video/window-$pass-resized.png")
        window.draw(Some(resized)); verify(resized, 100)
        window.requestClose(); require(!window.isOpen)
      } finally { window.close(); window.close() }
    }
    println("GLFW/OpenGL display smoke PASSED: colors, orientation, pixel scaling, resize, letterbox, close/reopen")
  }
}
