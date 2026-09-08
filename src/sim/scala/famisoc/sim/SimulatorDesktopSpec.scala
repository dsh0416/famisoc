package famisoc.sim

import java.nio.file.{Files, Paths}
import org.scalatest.flatspec.AnyFlatSpec

class SimulatorDesktopSpec extends AnyFlatSpec {
  "Simulator options" should "accept ROM input and reject WAV input and invalid durations" in {
    val options = DesktopOptions.parse(Array("--rom", "Z:/nes/Donkey Kong (Japan).nes", "--seconds", "1", "--scale", "2"))
    assert(options.rom.get.toString.contains("Donkey Kong"))
    assert(options.seconds == 1 && options.scale == 2 && options.verilatorThreads == 1)
    assert(DesktopOptions.parse(Array("--verilator-threads", "8")).verilatorThreads == 8)
    assert(DesktopOptions.parse(Array.empty).rom.isEmpty && DesktopOptions.parse(Array.empty).seconds == 0)
    for (args <- Seq(Array("--wav", "a.wav"), Array("--seconds", "NaN"), Array("--seconds", "-1"),
      Array("--rom"), Array("--scale", "0"), Array("--verilator-threads", "0"), Array("--exit-when-done")))
      intercept[IllegalArgumentException](DesktopOptions.parse(args))
    intercept[IllegalArgumentException](DesktopOptions.parse(Array("--rom", "test.nes", "--exit-when-done")))
  }
  "Backend paths" should "quote spaces and apostrophes without evaluating shell input" in {
    assert(SimulatorBackend.wslPath("E:\\some folder\\test.nes") == "/mnt/e/some folder/test.nes")
    assert(SimulatorBackend.quote("a'b $(touch nope)") == "'a'\"'\"'b $(touch nope)'")
    intercept[IllegalArgumentException](SimulatorBackend.wslPath("\\\\server\\share"))
  }
  "Raw PPU frames" should "decode palette and emphasis without an intermediate RGB file" in {
    val raw = Array.fill[Byte](256 * 240 * 2)(0)
    raw(0) = 1
    raw(1) = 1
    val pixels = PpuFrameCapture.decodeRaw(raw)
    assert(pixels.length == 256 * 240)
    assert(pixels(0) == NesPalette(1, 4))
    assert(pixels(1) == NesPalette(0, 0))
    intercept[IllegalArgumentException](PpuFrameCapture.decodeRaw(Array.emptyByteArray))
  }
  "ROM session" should "report unsupported files in the UI without opening an audio device" in {
    val directory = Paths.get("build/simulator-tests").toAbsolutePath
    Files.createDirectories(directory)
    val wav = directory.resolve("not-a-ROM.wav")
    Files.write(wav, Array[Byte](0))
    val session = new SimulatorMedia(Paths.get("").toAbsolutePath, 1)
    try {
      session.open(wav)
      val deadline = System.nanoTime() + 5000000000L
      while (session.state.get().busy && System.nanoTime() < deadline) Thread.sleep(5)
      assert(session.state.get().phase == "Error")
      assert(session.state.get().detail.contains(".nes ROM"))
      session.stop(); assert(session.state.get().phase == "Stopped")
    } finally { session.close(); session.close() }
  }
}

/** Opt-in process lifecycle test: requires the configured Verilator backend,
  * but neither a commercial ROM, display nor audio device.
  */
object SimulatorBackendSmoke {
  def main(args: Array[String]): Unit = {
    val root = Paths.get("").toAbsolutePath
    val directory = root.resolve("build/simulator-tests")
    Files.createDirectories(directory)
    val rom = directory.resolve("cancel-test.nes")
    Files.write(rom, AudioTestRom.bytes())
    val session = new SimulatorMedia(root, 120)
    try {
      session.open(rom)
      val deadline = System.nanoTime() + 60000000000L
      var started = false
      while (!started && System.nanoTime() < deadline && session.state.get().phase != "Error") {
        val job = session.diagnosticDirectory.get()
        started = job != null && Files.exists(job.resolve("render.log")) && Files.readString(job.resolve("render.log")).contains("NROM:")
        Thread.sleep(50)
      }
      require(started, s"Backend did not start: ${session.state.get()}")
      session.stop(); session.awaitIdle()
      val log = session.diagnosticDirectory.get().resolve("render.log")
      require(Files.readString(log).contains("ROM worker cancelled"), "Child cancellation not acknowledged")
      require(session.state.get().phase == "Stopped")
      session.open(directory.resolve("missing.nes")); session.awaitIdle()
      require(session.state.get().phase == "Error", "Old job overwrote replacement job state")
      println("ROM backend cancellation/replacement PASSED")
    } finally session.close()
  }
}
