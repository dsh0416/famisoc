// Quartus-friendly true-dual-port implementation of the generated PPU OAM.
// Both outputs have the same one-clock read latency as Chisel SyncReadMem.
// Eight byte lanes permit the PPU's whole-row corruption/refresh write.
module oam_32x64 (
  input  wire [4:0] R0_addr,
  input  wire       R0_en,
  input  wire       R0_clk,
  output wire [63:0] R0_data,
  input  wire [4:0] RW0_addr,
  input  wire       RW0_en,
  input  wire       RW0_clk,
  input  wire       RW0_wmode,
  input  wire [63:0] RW0_wdata,
  output wire [63:0] RW0_rdata,
  input  wire [7:0] RW0_wmask
);
  wire cpu_write = RW0_en & RW0_wmode;

  // Both addresses are registered inside the M9K and the data outputs remain
  // unregistered, giving the one-clock SyncReadMem latency expected upstream.
  altsyncram memory (
    .address_a      (RW0_addr),
    .address_b      (R0_addr),
    .clock0         (RW0_clk),
    .clock1         (R0_clk),
    .data_a         (RW0_wdata),
    .data_b         (64'h00),
    .wren_a         (cpu_write),
    .wren_b         (1'b0),
    .rden_a         (1'b1),
    .rden_b         (1'b1),
    .q_a            (RW0_rdata),
    .q_b            (R0_data),
    .aclr0          (1'b0),
    .aclr1          (1'b0),
    .addressstall_a (1'b0),
    .addressstall_b (1'b0),
    .byteena_a      (RW0_wmask),
    .byteena_b      (8'hff),
    .clocken0       (1'b1),
    .clocken1       (1'b1),
    .clocken2       (1'b1),
    .clocken3       (1'b1),
    .eccstatus      ()
  );

  defparam
    memory.intended_device_family = "Cyclone IV E",
    memory.operation_mode = "BIDIR_DUAL_PORT",
    memory.ram_block_type = "M9K",
    memory.numwords_a = 32,
    memory.widthad_a = 5,
    memory.width_a = 64,
    memory.width_byteena_a = 8,
    memory.numwords_b = 32,
    memory.widthad_b = 5,
    memory.width_b = 64,
    memory.width_byteena_b = 8,
    memory.byte_size = 8,
    memory.address_reg_b = "CLOCK1",
    memory.outdata_reg_a = "UNREGISTERED",
    memory.outdata_reg_b = "UNREGISTERED",
    memory.outdata_aclr_a = "NONE",
    memory.outdata_aclr_b = "NONE",
    memory.read_during_write_mode_port_a = "DONT_CARE",
    memory.read_during_write_mode_port_b = "DONT_CARE",
    memory.read_during_write_mode_mixed_ports = "DONT_CARE",
    memory.power_up_uninitialized = "TRUE",
    memory.lpm_type = "altsyncram";
endmodule
