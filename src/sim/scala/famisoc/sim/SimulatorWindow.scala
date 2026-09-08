package famisoc.sim

import java.awt.image.BufferedImage
import java.nio.ByteBuffer
import java.nio.file.{Files, Path}
import javax.imageio.ImageIO
import org.lwjgl.glfw.{Callbacks, GLFWErrorCallback}
import org.lwjgl.glfw.GLFW._
import org.lwjgl.opengl.GL
import org.lwjgl.opengl.GL11._
import org.lwjgl.opengl.GL12.GL_CLAMP_TO_EDGE
import org.lwjgl.system.MemoryUtil.{memAlloc, memFree}

/** Owns GLFW/OpenGL on its creating thread. The simulation may publish into
  * FrameBuffer from a worker; it must never invoke GLFW or GL from that worker.
  * No keyboard-to-controller mapping: Escape only closes this host window.
  */
final class SimulatorWindow(frameBuffer: FrameBuffer, title: String, scale: Int = 3) extends AutoCloseable {
  require(scale >= 1 && scale <= 8, "Window scale must be 1..8")
  private val owner = Thread.currentThread()
  private var window = 0L
  private var texture = 0
  private var initialized = false
  private var closed = false
  private var rgba: ByteBuffer = null
  private var lastFrame = -1L
  private val fbWidth = new Array[Int](1)
  private val fbHeight = new Array[Int](1)
  private val errorCallback = GLFWErrorCallback.createPrint(System.err)
  private val previousErrorCallback = glfwSetErrorCallback(errorCallback)
  private def onOwner(): Unit = require(Thread.currentThread() eq owner, "GLFW must stay on the window thread")
  private def checkGl(): Unit = {
    val error = glGetError()
    require(error == GL_NO_ERROR, f"OpenGL error 0x$error%04x")
  }
  try {
    require(glfwInit(), "Cannot initialize GLFW; use a graphical desktop/WSLg, or run headless framebuffer tests")
    initialized = true
    glfwDefaultWindowHints()
    // Minimal textured blit, compatible with desktop OpenGL 2.1; no shader toolchain.
    glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, 2)
    glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, 1)
    glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE)
    window = glfwCreateWindow(frameBuffer.width * scale, frameBuffer.height * scale, title, 0L, 0L)
    require(window != 0, "Cannot create simulator OpenGL window")
    glfwMakeContextCurrent(window)
    GL.createCapabilities()
    glfwSwapInterval(1)
    texture = glGenTextures()
    glBindTexture(GL_TEXTURE_2D, texture)
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST)
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST)
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
    glPixelStorei(GL_UNPACK_ALIGNMENT, 1)
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, frameBuffer.width, frameBuffer.height,
      0, GL_RGBA, GL_UNSIGNED_BYTE, null.asInstanceOf[ByteBuffer])
    glEnable(GL_TEXTURE_2D)
    glDisable(GL_DEPTH_TEST); glDisable(GL_BLEND); glDisable(GL_DITHER)
    rgba = memAlloc(frameBuffer.byteSize)
    checkGl()
    glfwShowWindow(window)
    println(s"Simulator window: ${glGetString(GL_RENDERER)}, OpenGL ${glGetString(GL_VERSION)}")
  } catch {
    case error: Throwable => close(); throw error
  }

  def isOpen: Boolean = { onOwner(); !closed && !glfwWindowShouldClose(window) }
  def requestClose(): Unit = { onOwner(); if (!closed) glfwSetWindowShouldClose(window, true) }
  def handle: Long = { onOwner(); require(!closed); window }
  def setTitle(title: String): Unit = { onOwner(); if (!closed) glfwSetWindowTitle(window, title) }
  def framePosition(screenX: Double, screenY: Double): Option[(Int, Int)] = {
    onOwner()
    val ww = new Array[Int](1); val wh = new Array[Int](1)
    glfwGetWindowSize(window, ww, wh)
    glfwGetFramebufferSize(window, fbWidth, fbHeight)
    if (ww(0) <= 0 || wh(0) <= 0 || fbWidth(0) <= 0 || fbHeight(0) <= 0) return None
    val view = VideoViewport.fit(fbWidth(0), fbHeight(0), frameBuffer.width, frameBuffer.height)
    val x = screenX * fbWidth(0) / ww(0) - view.x
    val y = screenY * fbHeight(0) / wh(0) - (fbHeight(0) - view.y - view.height)
    if (x < 0 || y < 0 || x >= view.width || y >= view.height) None
    else Some(((x * frameBuffer.width / view.width).toInt, (y * frameBuffer.height / view.height).toInt))
  }
  def resize(width: Int, height: Int): Unit = {
    onOwner(); require(!closed && width > 0 && height > 0)
    glfwSetWindowSize(window, width, height)
  }

  /** Poll even without a new frame: paused/slow simulations must remain closable.
    * Optional screenshot reads our own GL backbuffer before swap (not the desktop).
    */
  def draw(screenshot: Option[Path] = None): Unit = {
    onOwner(); require(!closed, "Window is closed")
    glfwPollEvents()
    if (glfwGetKey(window, GLFW_KEY_ESCAPE) == GLFW_PRESS) requestClose()
    glfwGetFramebufferSize(window, fbWidth, fbHeight)
    if (fbWidth(0) == 0 || fbHeight(0) == 0) { glfwWaitEventsTimeout(0.05); return }
    glBindTexture(GL_TEXTURE_2D, texture)
    val serial = frameBuffer.copyLatest(lastFrame, rgba)
    if (serial != lastFrame) {
      glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, frameBuffer.width, frameBuffer.height, GL_RGBA, GL_UNSIGNED_BYTE, rgba)
      lastFrame = serial
    }
    glViewport(0, 0, fbWidth(0), fbHeight(0))
    glClearColor(0, 0, 0, 1); glClear(GL_COLOR_BUFFER_BIT)
    val view = VideoViewport.fit(fbWidth(0), fbHeight(0), frameBuffer.width, frameBuffer.height)
    glViewport(view.x, view.y, view.width, view.height)
    // Top-left input row maps to the top of the screen, not GL's bottom left.
    glBegin(GL_QUADS)
    glTexCoord2f(0, 0); glVertex2f(-1, 1)
    glTexCoord2f(0, 1); glVertex2f(-1, -1)
    glTexCoord2f(1, 1); glVertex2f(1, -1)
    glTexCoord2f(1, 0); glVertex2f(1, 1)
    glEnd()
    checkGl()
    screenshot.foreach(capture)
    glfwSwapBuffers(window)
  }

  private def capture(path: Path): Unit = {
    val width = fbWidth(0); val height = fbHeight(0)
    val bytes = memAlloc(Math.multiplyExact(Math.multiplyExact(width, height), 4))
    try {
      glReadBuffer(GL_BACK); glPixelStorei(GL_PACK_ALIGNMENT, 1)
      glReadPixels(0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, bytes)
      checkGl()
      val image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
      for (y <- 0 until height; x <- 0 until width) {
        val index = ((height - 1 - y) * width + x) * 4
        val rgb = ((bytes.get(index) & 255) << 16) | ((bytes.get(index + 1) & 255) << 8) | (bytes.get(index + 2) & 255)
        image.setRGB(x, y, rgb)
      }
      Option(path.toAbsolutePath.getParent).foreach(Files.createDirectories(_))
      require(ImageIO.write(image, "png", path.toFile), "No PNG writer")
    } finally memFree(bytes)
  }

  override def close(): Unit = {
    onOwner()
    if (!closed) {
      closed = true
      if (texture != 0) glDeleteTextures(texture)
      if (rgba != null) memFree(rgba)
      if (window != 0) {
        Callbacks.glfwFreeCallbacks(window)
        glfwDestroyWindow(window)
        GL.setCapabilities(null)
      }
      if (initialized) glfwTerminate()
      glfwSetErrorCallback(previousErrorCallback)
      errorCallback.free()
    }
  }
}
