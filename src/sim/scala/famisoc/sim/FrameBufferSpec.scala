package famisoc.sim

import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicReference
import org.scalatest.flatspec.AnyFlatSpec

class FrameBufferSpec extends AnyFlatSpec {
  "Framebuffer" should "publish complete RGBA frames without exposing work in progress" in {
    val fb = new FrameBuffer(2, 2)
    val bytes = ByteBuffer.allocate(fb.byteSize)
    assert(fb.copyLatest(-1, bytes) == 0)
    assert(bytes.array().grouped(4).forall(_.sameElements(Array[Byte](0, 0, 0, -1))))
    fb.beginFrame(0x123456); fb.writePixel(0, 0, 0xff0000)
    assert(fb.copyLatest(0, bytes) == 0)
    assert(bytes.get(0) == 0) // still front, never the unfinished red pixel
    fb.writeRow(1, Array(0x00ff00, 0x0000ff))
    assert(fb.endFrame() == 1)
    assert(fb.copyLatest(0, bytes) == 1)
    assert(bytes.array().map(_ & 255).sameElements(Array(
      255, 0, 0, 255, 18, 52, 86, 255, 0, 255, 0, 255, 0, 0, 255, 255)))
    bytes.position(3); assert(fb.copyLatest(1, bytes) == 1 && bytes.position() == 3)
    fb.beginFrame(); fb.writePixel(1, 1, 0xffffff); fb.endFrame()
    fb.copyLatest(1, bytes)
    assert(bytes.get(0) == 0 && (bytes.get(12) & 255) == 255) // no previous-frame residue
  }
  it should "reject invalid frame lifecycles, coordinates and storage" in {
    val fb = new FrameBuffer
    intercept[IllegalArgumentException](fb.writePixel(0, 0, 0))
    intercept[IllegalArgumentException](fb.endFrame())
    fb.beginFrame()
    intercept[IllegalArgumentException](fb.beginFrame())
    for ((x, y) <- Seq((-1, 0), (256, 0), (0, -1), (0, 240)))
      intercept[IllegalArgumentException](fb.writePixel(x, y, 0))
    intercept[IllegalArgumentException](fb.writeRow(240, new Array[Int](256)))
    intercept[IllegalArgumentException](fb.writeRow(0, new Array[Int](255)))
    intercept[IllegalArgumentException](fb.copyLatest(-1, ByteBuffer.allocate(1)))
    intercept[IllegalArgumentException](new FrameBuffer(Int.MaxValue, 2))
  }
  it should "deliver coherent latest frames across producer and display threads" in {
    val fb = new FrameBuffer(32, 8)
    val failure = new AtomicReference[Throwable]()
    val producer = new Thread(() => {
      try for (frame <- 1 to 300) {
        fb.beginFrame(frame); fb.endFrame()
      } catch { case t: Throwable => failure.set(t) }
    })
    producer.start()
    val bytes = ByteBuffer.allocate(fb.byteSize)
    var seen = -1L
    val deadline = System.nanoTime() + 5000000000L
    while (producer.isAlive && System.nanoTime() < deadline) {
      seen = fb.copyLatest(seen, bytes)
      val first = Array.tabulate(4)(bytes.get(_))
      assert(bytes.array().grouped(4).forall(_.sameElements(first)), "torn frame")
    }
    producer.join(5000)
    assert(!producer.isAlive, "Frame producer stalled")
    assert(failure.get() == null)
    assert(fb.copyLatest(seen, bytes) == 300)
  }
  "Viewport" should "handle native, integer, letterboxed, tiny and minimized sizes" in {
    assert(VideoViewport.fit(256, 240) == VideoViewport(0, 0, 256, 240))
    assert(VideoViewport.fit(768, 720) == VideoViewport(0, 0, 768, 720))
    assert(VideoViewport.fit(900, 700) == VideoViewport(194, 110, 512, 480))
    assert(VideoViewport.fit(128, 120) == VideoViewport(0, 0, 128, 120))
    assert(VideoViewport.fit(1, 1) == VideoViewport(0, 0, 1, 1))
    assert(VideoViewport.fit(0, 700) == VideoViewport(0, 0, 0, 0))
  }
}
