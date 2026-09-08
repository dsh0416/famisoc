package famisoc.sim

import java.awt.{Color, Font}
import java.awt.image.BufferedImage
import java.nio.file.{Path, Paths}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import javax.swing.{JDialog, JFileChooser, SwingUtilities}
import javax.swing.filechooser.FileNameExtensionFilter
import org.lwjgl.glfw.GLFW._
import org.lwjgl.glfw.GLFWDropCallback

case class DesktopOptions(rom: Option[Path] = None, seconds: Double = 0, scale: Int = 3,
                          verilatorThreads: Int = 1, exitWhenDone: Boolean = false,
                          screenshot: Option[Path] = None)
object DesktopOptions {
  def parse(args: Array[String]): DesktopOptions = {
    var options = DesktopOptions(); var i = 0
    while (i < args.length) {
      if (args(i) == "--exit-when-done") options = options.copy(exitWhenDone = true)
      else {
        require(i + 1 < args.length, s"Missing value for ${args(i)}")
        args(i) match {
          case "--rom" => require(options.rom.isEmpty, "Only one ROM may be specified"); options = options.copy(rom = Some(Paths.get(args(i + 1))))
          case "--seconds" => options = options.copy(seconds = args(i + 1).toDouble)
          case "--scale" => options = options.copy(scale = args(i + 1).toInt)
          case "--verilator-threads" => options = options.copy(verilatorThreads = args(i + 1).toInt)
          case "--screenshot" => options = options.copy(screenshot = Some(Paths.get(args(i + 1))))
          case _ => throw new IllegalArgumentException("Usage: Simulator [--rom game.nes] [--seconds 0] [--scale 3] [--exit-when-done]")
        }
        i += 1
      }
      i += 1
    }
    require(options.seconds.isFinite && options.seconds >= 0 && options.seconds <= 120, "Seconds must be 0 (continuous) or in (0,120]")
    require(options.scale >= 1 && options.scale <= 8, "Scale must be 1..8")
    require(options.verilatorThreads >= 1 && options.verilatorThreads <= 8, "Verilator threads must be 1..8")
    require(!options.exitWhenDone || (options.rom.nonEmpty && options.seconds > 0), "--exit-when-done requires --rom and --seconds > 0")
    options
  }
}

object SimulatorPanel {
  def publishPixels(buffer: FrameBuffer, pixels: Array[Int]): Unit = {
    require(pixels.length == 256 * 240)
    buffer.beginFrame()
    for (y <- 0 until 240) buffer.writeRow(y, pixels.slice(y * 256, (y + 1) * 256))
    buffer.endFrame()
  }

  def publish(buffer: FrameBuffer, state: MediaState, seconds: Double): Unit = {
    val image = new BufferedImage(256, 240, BufferedImage.TYPE_INT_RGB)
    val g = image.createGraphics()
    try {
      g.setColor(new Color(0x101820)); g.fillRect(0, 0, 256, 240)
      g.setColor(Color.WHITE); g.setFont(new Font(Font.MONOSPACED, Font.BOLD, 16)); g.drawString("FAMISOC SIMULATOR", 10, 24)
      g.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 10))
      for ((x, width, text) <- Seq((8, 88, "OPEN ROM [O]"), (100, 84, "RESTART [R]"), (188, 60, "STOP [S]"))) {
        g.setColor(new Color(0x264653)); g.fillRect(x, 36, width, 24)
        g.setColor(Color.WHITE); g.drawString(text, x + 5, 52)
      }
      g.setColor(new Color(0xffc857)); g.drawString("PPU: BACKGROUND + SPRITE RTL", 10, 83)
      g.setColor(Color.LIGHT_GRAY); g.drawString("Live scanline composition", 10, 98)
      g.setColor(Color.WHITE); g.drawString(state.name.take(38), 10, 122)
      g.setColor(if (state.phase == "Error") new Color(0xff7070) else new Color(0x67d5b5))
      g.drawString(state.phase, 10, 141)
      g.setColor(Color.LIGHT_GRAY)
      state.detail.grouped(38).take(3).zipWithIndex.foreach { case (line, index) => g.drawString(line, 10, 158 + index * 12) }
      val duration = if (seconds == 0) "Continuous live RTL" else f"Live RTL, stop after $seconds%.1f s"
      g.setColor(new Color(0x9baebb)); g.drawString(duration, 10, 209)
      g.drawString("Drop .nes here | ESC closes", 10, 226)
    } finally g.dispose()
    buffer.beginFrame()
    val row = new Array[Int](256)
    for (y <- 0 until 240) { image.getRGB(0, y, 256, 1, row, 0, 256); buffer.writeRow(y, row) }
    buffer.endFrame()
  }
}

/** Window and events stay on main; ROM compilation/execution/playback stays on
  * its serial worker. A chooser runs on Swing's EDT, never blocking GLFW events.
  */
object SimulatorDesktop {
  def run(args: Array[String]): Unit = {
    val options = DesktopOptions.parse(args)
    val frames = new FrameBuffer
    val media = new SimulatorMedia(Paths.get("").toAbsolutePath, options.seconds, options.verilatorThreads)
    val selected = new AtomicReference[Path]()
    val alive = new AtomicBoolean(true)
    val chooserOpen = new AtomicBoolean(false)
    val dialog = new AtomicReference[JDialog]()
    var window: SimulatorWindow = null
    def choose(): Unit = if (chooserOpen.compareAndSet(false, true)) SwingUtilities.invokeLater(() => {
      try if (alive.get()) {
        val chooser = new JFileChooser {
          def makeDialog(): JDialog = createDialog(null)
        }
        chooser.setDialogTitle("Load NES ROM - run CPU/APU/PPU")
        chooser.setFileFilter(new FileNameExtensionFilter("NES ROM (*.nes)", "nes"))
        chooser.setAcceptAllFileFilterUsed(false)
        val d = chooser.makeDialog(); dialog.set(d)
        chooser.addActionListener(e => {
          if (e.getActionCommand == JFileChooser.APPROVE_SELECTION && alive.get()) selected.set(chooser.getSelectedFile.toPath)
          d.dispose()
        })
        try d.setVisible(true) finally { d.dispose(); dialog.set(null) }
      } finally chooserOpen.set(false)
    })
    try {
      window = new SimulatorWindow(frames, "FamiSoC Simulator | Open ROM to run RTL", options.scale)
      glfwSetKeyCallback(window.handle, (_, key, _, action, _) => if (action == GLFW_PRESS) key match {
        case GLFW_KEY_O => choose()
        case GLFW_KEY_R => media.restart()
        case GLFW_KEY_S => media.stop()
        case _ => ()
      })
      glfwSetDropCallback(window.handle, (_, count, names) => if (count > 0) selected.set(Paths.get(GLFWDropCallback.getName(names, 0))))
      glfwSetMouseButtonCallback(window.handle, (_, button, action, _) => if (button == GLFW_MOUSE_BUTTON_LEFT && action == GLFW_PRESS) {
        val x = new Array[Double](1); val y = new Array[Double](1)
        glfwGetCursorPos(window.handle, x, y)
        window.framePosition(x(0), y(0)).foreach { case (px, py) =>
          if (py >= 36 && py < 60) {
            if (px >= 8 && px < 96) choose()
            else if (px >= 100 && px < 184) media.restart()
            else if (px >= 188 && px < 248) media.stop()
          }
        }
      })
      options.rom.foreach(media.open)
      var last: MediaState = null
      var lastVideoSerial = media.videoSerial.get()
      var completeError: Option[String] = None
      var screenshotTaken = false
      while (window.isOpen) {
        Option(selected.getAndSet(null)).foreach(media.open)
        val current = media.state.get()
        val videoSerial = media.videoSerial.get()
        if (videoSerial != lastVideoSerial) {
          Option(media.videoFrame.get()).foreach(SimulatorPanel.publishPixels(frames, _))
          lastVideoSerial = videoSerial
        }
        if (current != last && media.videoFrame.get() == null) {
          SimulatorPanel.publish(frames, current, options.seconds)
        }
        if (current != last) window.setTitle(s"FamiSoC | ${current.name} | ${current.phase}")
        last = current
        val terminal = current.phase == "Simulation finished" || current.phase == "Error"
        val capture = if (!screenshotTaken && (terminal || options.rom.isEmpty)) options.screenshot else None
        window.draw(capture)
        if (capture.nonEmpty) screenshotTaken = true
        if (options.exitWhenDone && terminal) {
          if (current.phase == "Error") completeError = Some(current.detail)
          window.requestClose()
        }
        Thread.sleep(5)
      }
      completeError.foreach(message => throw new IllegalStateException(message))
    } finally {
      alive.set(false); media.close()
      if (chooserOpen.get()) SwingUtilities.invokeLater(() => Option(dialog.get()).foreach(_.dispose()))
      if (window != null) window.close()
    }
  }
}
