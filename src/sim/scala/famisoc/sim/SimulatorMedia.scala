package famisoc.sim

import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.{Executors, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong, AtomicReference}
import scala.jdk.CollectionConverters._
import scala.util.control.NonFatal

case class MediaState(phase: String = "Ready", name: String = "No ROM loaded",
                      detail: String = "Open or drop a NES ROM",
                      busy: Boolean = false)

object SimulatorBackend {
  case class Launch(arguments: Seq[String], script: Option[String] = None,
                    environment: Map[String, String] = Map.empty)
  def quote(s: String): String = "'" + s.replace("'", "'\"'\"'") + "'"
  def wslPath(path: String): String = {
    val normalized = path.replace('\\', '/')
    require(normalized.matches("^[A-Za-z]:/.*"), s"WSL backend requires a local drive path: $path")
    "/mnt/" + normalized.charAt(0).toLower + normalized.substring(2)
  }
  def command(root: Path, rom: Path, output: Path, cancel: Path, seconds: Double, threads: Int): Launch = {
    require(threads >= 1 && threads <= 8)
    val args = Seq("famisoc.sim.SimulatorRomWorker", cancel.toAbsolutePath.toString,
      rom.toAbsolutePath.toString, "--seconds", seconds.toString, "--out", output.toAbsolutePath.toString)
    val cp = System.getProperty("java.class.path")
    if (System.getProperty("os.name").startsWith("Windows")) {
      val linuxCp = cp.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator)).map(p => wslPath(Paths.get(p).toAbsolutePath.toString)).mkString(":")
      val linuxArgs = args.map(s => if (s.matches("^[A-Za-z]:[\\\\/].*")) wslPath(s) else s)
      // All variable arguments are individually quoted; never interpret a ROM filename as shell code.
      val wrapper = wslPath(root.resolve("scripts/verilator-mt").toAbsolutePath.toString)
      val cmd = "set -e; cd " + quote(wslPath(root.toAbsolutePath.toString)) +
        "; real_verilator=$(type -P verilator); export FAMISOC_REAL_VERILATOR=\"$real_verilator\"" +
        "; export FAMISOC_VERILATOR_THREADS=" + threads + "; export PATH=" + quote(wrapper) + ":\"$PATH\"" +
        "; if type -P mise >/dev/null 2>&1; then runner=$(type -P mise); else runner=\"$HOME/.local/bin/mise\"; fi; " +
        "exec \"$runner\" exec -- java -cp " + quote(linuxCp) + " " + linuxArgs.map(quote).mkString(" ")
      // Script over stdin avoids wsl.exe / Windows command-line quote rewriting.
      Launch(Seq("wsl.exe", "--", "bash", "-l", "-s"), Some(cmd + "\n"))
    } else {
      val path = sys.env.getOrElse("PATH", "").split(java.util.regex.Pattern.quote(java.io.File.pathSeparator))
        .iterator.map(Paths.get(_).resolve("verilator")).find(Files.isExecutable(_))
        .getOrElse(throw new IllegalStateException("verilator not found on PATH")).toAbsolutePath.toString
      val wrapper = root.resolve("scripts/verilator-mt").toAbsolutePath.toString
      Launch(Seq(Paths.get(System.getProperty("java.home"), "bin", "java").toString, "-cp", cp) ++ args,
        environment = Map("PATH" -> (wrapper + java.io.File.pathSeparator + sys.env.getOrElse("PATH", "")),
          "FAMISOC_REAL_VERILATOR" -> path, "FAMISOC_VERILATOR_THREADS" -> threads.toString))
    }
  }
}

/** A dedicated child JVM isolates elaboration and native simulation from the UI.
  * Cooperative stop is also checked during compilation, not just between RTL steps.
  */
object SimulatorRomWorker {
  def main(args: Array[String]): Unit = {
    require(args.length >= 2)
    val cancel = Paths.get(args(0))
    val watcher = new Thread(() => {
      while (!Files.exists(cancel)) Thread.sleep(100)
      println("ROM worker cancelled")
      val children = ProcessHandle.current().descendants()
      try children.iterator().asScala.toVector.reverse.foreach(_.destroyForcibly()) finally children.close()
      System.exit(130)
    }, "rom-cancel-watcher")
    watcher.setDaemon(true); watcher.start()
    FastRomLive.main(args.drop(1))
  }
}

/** One serial ROM worker; no GL/GLFW calls here. Loading another ROM cancels
  * the old job before running the new one. Media is always produced by RTL.
  */
final class SimulatorMedia(root: Path, seconds: Double, verilatorThreads: Int = 1) extends AutoCloseable {
  require(seconds.isFinite && seconds >= 0 && seconds <= 120)
  require(verilatorThreads >= 1 && verilatorThreads <= 8)
  val state = new AtomicReference(MediaState())
  val videoFrame = new AtomicReference[Array[Int]]()
  val videoSerial = new AtomicLong()
  private[sim] val diagnosticDirectory = new AtomicReference[Path]()
  private val generation = new AtomicLong()
  private final class Job {
    val cancelled = new AtomicBoolean(false)
    @volatile var cancelFile: Option[Path] = None
    def stop(): Unit = { cancelled.set(true); cancelFile.foreach(p => Files.writeString(p, "stop\n")) }
  }
  private var active: Option[Job] = None
  private var closed = false
  private var lastRom: Option[Path] = None
  private val executor = Executors.newSingleThreadExecutor((r: Runnable) => {
    val t = new Thread(r, "simulator-media"); t.setDaemon(true); t
  })
  def open(path: Path): Unit = synchronized {
    require(!closed, "Media session closed")
    active.foreach(_.stop())
    val id = generation.incrementAndGet()
    val job = new Job; active = Some(job)
    val absolute = path.toAbsolutePath.normalize()
    videoFrame.set(null); videoSerial.incrementAndGet()
    lastRom = Some(absolute)
    state.set(MediaState("Loading", absolute.getFileName.toString, absolute.toString, busy = true))
    executor.submit(new Runnable { override def run(): Unit = {
      def publish(s: MediaState): Unit = if (id == generation.get() && !job.cancelled.get()) {
        state.set(s); println(s"[simulator] ${s.phase}: ${s.detail}")
      }
      val name = absolute.getFileName.toString
      try {
        if (job.cancelled.get()) return
        require(Files.isRegularFile(absolute), s"File not found: $absolute")
        val extension = name.toLowerCase(java.util.Locale.ROOT)
        require(extension.endsWith(".nes"), "Choose a .nes ROM; video/audio come from RTL execution")
        val image = NromImage.read(absolute)
        val sessions = root.resolve("build/simulator")
        Files.createDirectories(sessions)
        val directory = Files.createTempDirectory(sessions, "rom-")
        diagnosticDirectory.set(directory)
        val rom = directory.resolve("game.nes")
        Files.copy(absolute, rom)
        val output = directory.resolve("live-session")
        val cancel = directory.resolve("cancel")
        job.cancelFile = Some(cancel)
        if (job.cancelled.get()) { job.stop(); return }
        val duration = if (seconds == 0) "continuous" else f"limit $seconds%.1f emulated seconds"
        publish(MediaState("Compiling RTL", name, f"NROM CRC32 ${image.crc32}%08X; $duration", busy = true))
        val command = SimulatorBackend.command(root, rom, output, cancel, seconds, verilatorThreads)
        val builder = new ProcessBuilder(command.arguments.asJava).directory(root.toFile).redirectErrorStream(true)
        command.environment.foreach { case (key, value) => builder.environment().put(key, value) }
        val process = builder.start()
        val tail = scala.collection.mutable.Queue.empty[String]
        val log = Files.newBufferedWriter(directory.resolve("render.log"))
        var pcmStream: PcmStream = null
        def artifact(line: String, kind: String, extension: String): Path = {
          val fields = line.split(" ", 3)
          require(fields.length == 3 && fields(0) == kind && fields(1).forall(_.isDigit) &&
            fields(2).matches(s"[a-z]+-[0-9]+\\.$extension"), s"Invalid $kind protocol line")
          val path = directory.resolve(fields(2)).normalize()
          require(path.getParent == directory, s"Invalid $kind artifact path")
          path
        }
        try {
          try command.script.foreach(s => process.getOutputStream.write(s.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
          finally process.getOutputStream.close()
          val lines = scala.io.Source.fromInputStream(process.getInputStream, "UTF-8")
          try lines.getLines().foreach { line =>
            log.write(line); log.newLine(); log.flush()
            tail.enqueue(line); if (tail.size > 12) tail.dequeue()
            if (line.startsWith("LIVE_START")) publish(MediaState("Running live RTL", name, "Waiting for first complete PPU frame", busy = true))
            if (line.startsWith("LIVE ")) publish(MediaState("Running live RTL", name, line.stripPrefix("LIVE "), busy = true))
            if (line.startsWith("FRAME ") && id == generation.get() && !job.cancelled.get()) {
              val path = artifact(line, "FRAME", "rgb")
              val bytes = Files.readAllBytes(path)
              require(bytes.length == 256 * 240 * 3, "Invalid PPU frame artifact")
              val pixels = Array.tabulate(256 * 240) { index =>
                ((bytes(index * 3) & 255) << 16) | ((bytes(index * 3 + 1) & 255) << 8) | (bytes(index * 3 + 2) & 255)
              }
              Files.deleteIfExists(path)
              videoFrame.set(pixels); videoSerial.incrementAndGet()
            }
            if (line.startsWith("AUDIO ") && id == generation.get() && !job.cancelled.get()) {
              val path = artifact(line, "AUDIO", "wav")
              val samples = PcmWave.read(path)
              Files.deleteIfExists(path)
              if (pcmStream == null) pcmStream = new PcmStream(() => job.cancelled.get())
              pcmStream.submit(samples)
            }
            println(line)
          } finally lines.close()
          val code = process.waitFor()
          if (job.cancelled.get()) return
          require(code == 0, s"ROM live worker failed ($code). See ${directory.resolve("render.log")}: ${tail.mkString(" | ")}")
          if (pcmStream != null) pcmStream.finish()
        } finally {
          if (pcmStream != null) pcmStream.close()
          log.close()
          if (process.isAlive) { job.stop(); if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly() }
        }
        if (job.cancelled.get()) return
        publish(MediaState("Simulation finished", name, "Configured emulated-time limit reached"))
      } catch {
        case NonFatal(e) => publish(MediaState("Error", name, Option(e.getMessage).getOrElse(e.toString)))
      }
    }})
  }
  def stop(): Unit = synchronized {
    active.foreach(_.stop()); generation.incrementAndGet()
    state.updateAndGet(s => s.copy(phase = "Stopped", detail = "Restart or open another ROM", busy = false))
  }
  def restart(): Unit = synchronized { lastRom.foreach(open) }
  private[sim] def awaitIdle(): Unit = executor.submit(new Runnable { def run(): Unit = () }).get(10, TimeUnit.SECONDS)
  override def close(): Unit = synchronized {
    if (!closed) { closed = true; stop(); executor.shutdown() }
  }
}
