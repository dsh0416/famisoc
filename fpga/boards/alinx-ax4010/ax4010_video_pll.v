// 50.4 MHz memory/video domain; the VGA raster advances every other cycle.
module ax4010_video_pll (
  input wire inclk0, areset,
  output wire clock, read_clock, locked
);
  wire [4:0] clocks;
  assign clock = clocks[0];
  assign read_clock = clocks[1];
  altpll #(
    .bandwidth_type("AUTO"), .clk0_divide_by(125),
    .clk0_multiply_by(126), .clk0_duty_cycle(50), .clk0_phase_shift("0"),
    .clk1_divide_by(125), .clk1_multiply_by(126), .clk1_duty_cycle(50),
    .clk1_phase_shift("3000"),
    .compensate_clock("CLK0"), .inclk0_input_frequency(20000),
    .intended_device_family("Cyclone IV E"), .operation_mode("NORMAL"),
    .pll_type("AUTO"), .port_areset("PORT_USED"),
    .port_clk0("PORT_USED"), .port_clk1("PORT_USED"), .port_inclk0("PORT_USED"),
    .port_inclk1("PORT_UNUSED"), .port_locked("PORT_USED"),
    .self_reset_on_loss_lock("OFF"), .width_clock(5)
  ) pll (.areset(areset), .inclk({1'b0,inclk0}), .clk(clocks), .locked(locked));
endmodule
