package famisoc.sim

import java.nio.{ByteBuffer, ByteOrder, IntBuffer}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import org.lwjgl.openal.{AL, ALC}
import org.lwjgl.openal.AL10._
import org.lwjgl.openal.ALC10._
import scala.collection.mutable

object PcmWave {
  val sampleRate = 48000
  def write(path: Path, samples: Array[Short]): Unit = {
    require(samples.length <= (Int.MaxValue - 44) / 2)
    Option(path.toAbsolutePath.getParent).foreach(Files.createDirectories(_))
    val bytes = ByteBuffer.allocate(44 + samples.length * 2).order(ByteOrder.LITTLE_ENDIAN)
    def tag(s: String): Unit = { bytes.put(s.getBytes(StandardCharsets.US_ASCII)); () }
    tag("RIFF"); bytes.putInt(36 + samples.length * 2); tag("WAVE"); tag("fmt ")
    bytes.putInt(16); bytes.putShort(1.toShort); bytes.putShort(1.toShort)
    bytes.putInt(sampleRate); bytes.putInt(sampleRate * 2); bytes.putShort(2.toShort); bytes.putShort(16.toShort)
    tag("data"); bytes.putInt(samples.length * 2); samples.foreach(bytes.putShort)
    Files.write(path, bytes.array())
  }
  /** Reads this tool's canonical WAV output, not an arbitrary media decoder. */
  def read(path: Path): Array[Short] = {
    val data = Files.readAllBytes(path)
    require(data.length >= 44, "Truncated WAV")
    val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    def tag(offset: Int, s: String): Boolean =
      new String(data, offset, s.length, StandardCharsets.US_ASCII) == s
    require(tag(0, "RIFF") && tag(8, "WAVE") && tag(12, "fmt ") && tag(36, "data") &&
      b.getInt(16) == 16 && b.getShort(20) == 1 && b.getShort(22) == 1 &&
      b.getInt(24) == sampleRate && b.getInt(28) == sampleRate * 2 &&
      b.getShort(32) == 2 && b.getShort(34) == 16 && b.getInt(4) == data.length - 8 &&
      b.getInt(40) == data.length - 44 && (data.length - 44) % 2 == 0,
      "Expected canonical 48 kHz mono signed 16-bit PCM WAV from RomAudio")
    b.position(44)
    Array.fill((data.length - 44) / 2)(b.getShort())
  }
}

/** LWJGL/OpenAL, bounded four-buffer queue. All calls stay on the context thread.
  * This first milestone pre-renders RTL audio so slow simulation cannot underrun.
  */
object PcmPlayback {
  def play(samples: Array[Short], cancelled: () => Boolean = () => false): Unit = {
    require(samples.nonEmpty, "No PCM to play")
    var device = 0L; var context = 0L; var source = 0
    val buffers = mutable.ArrayBuffer.empty[Int]
    def check(): Unit = {
      val error = alGetError()
      require(error == AL_NO_ERROR, f"OpenAL error 0x$error%04x")
    }
    try {
      device = alcOpenDevice(null.asInstanceOf[ByteBuffer])
      require(device != 0, "No OpenAL output device. Use --no-play, then --play-wav on Windows; WSL needs working WSLg audio.")
      val capabilities = ALC.createCapabilities(device)
      context = alcCreateContext(device, null.asInstanceOf[IntBuffer])
      require(context != 0 && alcMakeContextCurrent(context), "Cannot create/make current OpenAL context")
      AL.createCapabilities(capabilities)
      source = alGenSources(); check()
      for (_ <- 0 until 4) { buffers += alGenBuffers(); check() }
      alSourcef(source, AL_GAIN, 0.5f); check()
      println(s"OpenAL output: ${alcGetString(device, ALC_DEVICE_SPECIFIER)}; 48 kHz mono, gain 0.5")
      val free = mutable.Queue.from(buffers)
      val block = ByteBuffer.allocateDirect(4096 * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
      var position = 0
      var queued = 0
      var lastProgress = System.nanoTime()
      while ((position < samples.length || queued > 0) && !cancelled()) {
        if (Thread.currentThread().isInterrupted) throw new InterruptedException("Audio playback interrupted")
        val processed = alGetSourcei(source, AL_BUFFERS_PROCESSED); check()
        for (_ <- 0 until processed) {
          free.enqueue(alSourceUnqueueBuffers(source)); check(); queued -= 1
          lastProgress = System.nanoTime()
        }
        while (free.nonEmpty && position < samples.length) {
          val count = math.min(block.capacity(), samples.length - position)
          block.clear(); block.put(samples, position, count); block.flip()
          val buffer = free.dequeue()
          alBufferData(buffer, AL_FORMAT_MONO16, block, PcmWave.sampleRate); check()
          alSourceQueueBuffers(source, buffer); check()
          position += count; queued += 1
        }
        if (queued > 0 && alGetSourcei(source, AL_SOURCE_STATE) != AL_PLAYING) {
          alSourcePlay(source); check()
        }
        require(System.nanoTime() - lastProgress < 10000000000L, "OpenAL playback stalled for 10 seconds")
        if (queued > 0) Thread.sleep(5)
      }
      println(if (cancelled()) "OpenAL playback stopped" else s"OpenAL playback completed: ${samples.length} samples")
    } finally {
      if (source != 0) { alSourceStop(source); alDeleteSources(source) }
      buffers.foreach(alDeleteBuffers)
      if (context != 0) { alcMakeContextCurrent(0); alcDestroyContext(context) }
      if (device != 0) alcCloseDevice(device)
    }
  }
}
