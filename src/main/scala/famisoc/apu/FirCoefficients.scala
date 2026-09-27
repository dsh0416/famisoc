package famisoc.apu

import chisel3._
import chisel3.util.{isPow2, log2Ceil}

/** Exact storage layout for the FIR; the filter design remains in AudioTables. */
object FirCoefficientStorage {
  val bankCount = 8
  require(isPow2(AudioTables.taps) && isPow2(AudioTables.phases))
  require(AudioTables.taps % bankCount == 0)
  val tapsPerBank = AudioTables.taps / bankCount
  val tapBits = log2Ceil(AudioTables.taps)
  val offsetBits = log2Ceil(tapsPerBank)
  val bankBits = log2Ceil(bankCount)
  val addressBits = log2Ceil(AudioTables.fir.size)
  val depth = AudioTables.phases * tapsPerBank
  val bankAddressBits = log2Ceil(depth)
  val outputBits = 20

  // Consecutive groups of taps have very different magnitudes. Storing each
  // group at its exact signed width avoids sign-extension bits in block RAM.
  val banks: Seq[Seq[Int]] = (0 until bankCount).map { bank =>
    for (phase <- 0 until AudioTables.phases; offset <- 0 until tapsPerBank)
      yield AudioTables.fir(phase * AudioTables.taps + bank * tapsPerBank + offset)
  }
  val widths: Seq[Int] = banks.map { values =>
    (1 to outputBits).find { width =>
      val limit = 1L << (width - 1)
      values.forall(value => value >= -limit && value < limit)
    }.getOrElse(throw new IllegalArgumentException("FIR coefficient exceeds its output width"))
  }

  def bankIndex(address: Int): Int = (address % AudioTables.taps) / tapsPerBank
  def bankAddress(address: Int): Int =
    (address / AudioTables.taps) * tapsPerBank + address % tapsPerBank

  def binaryWord(value: Int, width: Int): String = {
    val limit = BigInt(1) << (width - 1)
    require(value >= -limit && value < limit)
    val encoded = (BigInt(value) & ((BigInt(1) << width) - 1)).toString(2)
    "0" * (width - encoded.length) + encoded
  }
}

/** A portable synchronous ROM shared by FPGA synthesis and native simulation.
  *
  * SyncReadMem deliberately leaves disabled read outputs unspecified. This
  * small generated wrapper instead keeps both data and bank selection stable
  * when disabled, without adding a second register stage after the ROM.
  */
private class FirCoefficientRom extends ExtModule {
  import FirCoefficientStorage._
  val io = FlatIO(new Bundle {
    val clock = Input(Clock())
    val enable = Input(Bool())
    val address = Input(UInt(addressBits.W))
    val coefficient = Output(SInt(outputBits.W))
  })

  private val bankRtl = banks.indices.map { bank =>
    val width = widths(bank)
    val contents = banks(bank).zipWithIndex.map { case (value, address) =>
      s"    memory$bank[$address] = $width'b${binaryWord(value, width)};"
    }.mkString("\n")
    s"""  (* ramstyle = "M9K" *) reg [${width - 1}:0] memory$bank [0:${depth - 1}];
       |  reg signed [${width - 1}:0] data$bank;
       |  initial begin
       |$contents
       |  end
       |  always @(posedge clock)
       |    if (enable && address[${tapBits - 1}:$offsetBits] == $bankBits'd$bank)
       |      data$bank <= memory$bank[bank_address];
       |""".stripMargin
  }.mkString
  private val choices = banks.indices.map { bank =>
    val width = widths(bank)
    s"    $bankBits'd$bank: coefficient = {{${outputBits - width}{data$bank[${width - 1}]}}, data$bank};"
  }.mkString("\n")
  setInline("FirCoefficientRom.sv",
    s"""module FirCoefficientRom (
       |  input wire clock, enable,
       |  input wire [${addressBits - 1}:0] address,
       |  output reg signed [${outputBits - 1}:0] coefficient
       |);
       |  wire [${bankAddressBits - 1}:0] bank_address =
       |    {address[${addressBits - 1}:$tapBits], address[${offsetBits - 1}:0]};
       |  reg [${bankBits - 1}:0] selected_bank;
       |  always @(posedge clock)
       |    if (enable) selected_bank <= address[${tapBits - 1}:$offsetBits];
       |$bankRtl
       |  always @* begin
       |    case (selected_bank)
       |$choices
       |      default: coefficient = ${outputBits}'bx;
       |    endcase
       |  end
       |endmodule
       |""".stripMargin)
}

/** One-clock enabled read, with the previous coefficient held while disabled. */
class FirCoefficients extends Module {
  val io = IO(new Bundle {
    val address = Input(UInt(FirCoefficientStorage.addressBits.W))
    val enable = Input(Bool())
    val coefficient = Output(SInt(FirCoefficientStorage.outputBits.W))
  })
  private val rom = Module(new FirCoefficientRom)
  rom.io.clock := clock
  rom.io.enable := io.enable
  rom.io.address := io.address
  io.coefficient := rom.io.coefficient
}
