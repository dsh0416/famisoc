package famisoc.sim

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import org.scalatest.flatspec.AnyFlatSpec

class BusEventsSpec extends AnyFlatSpec {
  private def parse(text: String): Seq[BusEvent] = {
    val path = Files.createTempFile("famisoc-events-", ".csv")
    try {
      Files.write(path, text.getBytes(StandardCharsets.UTF_8))
      BusEvents.read(path)
    } finally Files.deleteIfExists(path)
  }
  "Register traces" should "accept comments, masked reads and hexadecimal values" in {
    assert(parse(" # comment\n\n1,W,4011,7f\n2,R,4015,00,DF\n3,R,4015,00\n") ==
      Seq(BusEvent(1, "W", 0x4011, 127), BusEvent(2, "R", 0x4015, 0, 0xdf), BusEvent(3, "R", 0x4015, 0)))
  }
  it should "reject ambiguous timelines and malformed events before simulation" in {
    for (text <- Seq("0,W,4000,00", "1,W,4000,00\n1,R,4015,00", "2,W,4000,00\n1,W,4000,00",
      "1,X,4000,00", "1,W,10000,00", "1,W,4000,100", "1,R,4015,00,100",
      "1,W,4000,00,FF", "1,R,4015,00,FF,extra", "1,W,4000,-1", "1,W,4000,00garbage")) {
      intercept[IllegalArgumentException](parse(text))
    }
  }
}
