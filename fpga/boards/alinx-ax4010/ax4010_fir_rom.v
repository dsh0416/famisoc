// Quartus-friendly implementation of the generated FIR coefficient memory.
// The registered output has the same one-cycle latency as Chisel SyncReadMem.
module coefficients_8192x20 (
  input  wire [12:0] R0_addr,
  input  wire        R0_en,
  input  wire        R0_clk,
  output reg  [19:0] R0_data
);
  (* ramstyle = "M9K" *) reg [19:0] memory [0:8191];

  initial begin
    $readmemh("../../../generated/rom/pcm-fir.hex", memory);
  end

  always @(posedge R0_clk) begin
    if (R0_en)
      R0_data <= memory[R0_addr];
  end
endmodule
