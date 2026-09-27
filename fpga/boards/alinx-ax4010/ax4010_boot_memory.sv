// Board-local NROM-128 boot cartridge and horizontal-mirroring CIRAM.
//
// FamiConsole exposes an asynchronous PPU memory interface and samples it on
// master-clock rising edges. Read M9Ks on the falling edge so even a CPU PPUDATA
// access that overrides a rendering address reaches the following sample edge.
// These are related half-cycle paths: keep both edges in static timing analysis.
module ax4010_boot_memory (
  input  wire        clock,
  input  wire        reset,
  input  wire [15:0] cpu_address,
  output wire [7:0]  cpu_read_data,
  output wire [7:0]  cpu_read_mask,
  input  wire [13:0] ppu_address,
  input  wire        ppu_write,
  input  wire [7:0]  ppu_write_data,
  output wire [7:0]  ppu_read_data
);
  wire read_clock = ~clock;
  wire [7:0] prg_data, chr_data;

  // The 16 KiB PRG bank appears at both $8000 and $C000. Reads must run
  // continuously: the cartridge read strobe is the CPU's completion edge.
  ax4010_boot_prg prg (
    .clock(read_clock), .address(cpu_address[13:0]), .data(prg_data)
  );
  assign cpu_read_data = prg_data;
  assign cpu_read_mask = cpu_address[15] ? 8'hff : 8'h00;

  ax4010_boot_chr chr (
    .clock(read_clock), .address(ppu_address[12:0]), .data(chr_data)
  );

  // Horizontal mirroring: $2000/$2400 share the first 1 KiB bank and
  // $2800/$2C00 share the second. Ignoring A12 also mirrors $3000-$3EFF.
  wire [10:0] ciram_address = {ppu_address[11], ppu_address[9:0]};
  wire ciram_write = !reset && ppu_write &&
    ppu_address >= 14'h2000 && ppu_address < 14'h3f00;
  (* ramstyle = "M9K" *) reg [7:0] ciram [0:2047];
  reg [7:0] ciram_data;
  reg read_ciram;

  // Do not reset the array: firmware initializes its nametable, and retaining
  // a normal RAM write port permits Quartus to infer embedded block memory.
  always @(posedge clock) begin
    if (ciram_write)
      ciram[ciram_address] <= ppu_write_data;
  end

  always @(negedge clock) begin
    ciram_data <= ciram[ciram_address];
    read_ciram <= ppu_address[13];
  end

  // Register the address-space selection on the same edge as both data reads.
  // Palette RAM belongs to the PPU and never writes this external memory.
  assign ppu_read_data = read_ciram ? ciram_data : chr_data;
endmodule
