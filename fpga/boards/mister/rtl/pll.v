// Keep the instance hierarchy matched by sys/sys_top.sdc's core clock group.
module pll(input wire refclk, output wire outclk_0, output wire locked);
  famisoc_ntsc_pll pll_inst (.refclk(refclk), .outclk(outclk_0), .locked(locked));
endmodule

module famisoc_ntsc_pll(input wire refclk, output wire outclk, output wire locked);
  altera_pll #(
    .reference_clock_frequency("50.0 MHz"),
    .fractional_vco_multiplier("true"),
    .operation_mode("direct"),
    .number_of_clocks(1),
    .output_clock_frequency0("21.477273 MHz"),
    .phase_shift0("0 ps"),
    .duty_cycle0(50),
    .pll_type("General"),
    .pll_subtype("General")
  ) altera_pll_i (
    .refclk(refclk), .rst(1'b0), .fbclk(1'b0),
    .outclk(outclk), .locked(locked), .fboutclk()
  );
endmodule
