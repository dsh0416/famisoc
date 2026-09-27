package famisoc.apu

import chisel3._

/** One-clock nonlinear lookup. Embed the constants in the generated RTL so
  * native models do not need initialization files on the elaboration host.
  * The small pulse table stays in logic; only TND uses embedded block RAM.
  */
private[apu] class MixerRom extends ExtModule {
  val io = FlatIO(new Bundle {
    val clock = Input(Clock())
    val pulseAddress = Input(UInt(5.W))
    val tndAddress = Input(UInt(10.W))
    val pulse = Output(UInt(14.W))
    val tnd = Output(UInt(16.W))
  })

  require(AudioTables.pulse.forall(value => value >= 0 && value < (1 << 14)))
  require(AudioTables.tnd.forall(value => value >= 0 && value < (1 << 16)))
  private val pulseInit = AudioTables.pulse.padTo(32, 0).zipWithIndex.map { case (value, index) =>
    s"    pulse_rom[$index] = 14'd$value;"
  }.mkString("\n")
  private val tndInit = AudioTables.tnd.padTo(1024, 0).zipWithIndex.map { case (value, index) =>
    s"    tnd_rom[$index] = 16'd$value;"
  }.mkString("\n")

  setInline("MixerRom.sv", s"""
    |module MixerRom (
    |  input wire clock,
    |  input wire [4:0] pulseAddress,
    |  input wire [9:0] tndAddress,
    |  output reg [13:0] pulse,
    |  output reg [15:0] tnd
    |);
    |  (* ramstyle = "logic" *) reg [13:0] pulse_rom [0:31];
    |  (* ramstyle = "M9K" *) reg [15:0] tnd_rom [0:1023];
    |  initial begin
    |$pulseInit
    |$tndInit
    |  end
    |  always @(posedge clock) begin
    |    pulse <= pulse_rom[pulseAddress];
    |    tnd <= tnd_rom[tndAddress];
    |  end
    |endmodule
    |""".stripMargin)
}
