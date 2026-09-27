package famisoc

import famisoc.apu.{AudioTables, FirCoefficientStorage}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class FirCoefficientStorageSpec extends AnyFlatSpec with Matchers {
  "Banked FIR storage" should "reconstruct every signed coefficient without quantization" in {
    import FirCoefficientStorage._
    widths shouldBe Seq(8, 11, 13, 17, 17, 13, 11, 7)
    banks.foreach(_.size shouldBe depth)
    for (address <- AudioTables.fir.indices) {
      val bank = bankIndex(address)
      val value = banks(bank)(bankAddress(address))
      value shouldBe AudioTables.fir(address)
      val binary = binaryWord(value, widths(bank))
      binary.length shouldBe widths(bank)
      val raw = BigInt(binary, 2)
      val signed = if (binary.head == '1') raw - (BigInt(1) << widths(bank)) else raw
      signed shouldBe BigInt(value)
    }
  }
}
