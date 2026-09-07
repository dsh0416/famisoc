// Cyclone IV E board clock generator. Vendor primitives stay outside the
// portable Chisel core so every FPGA family can provide its own clock shell.
module ax4010_pll (
  input  wire inclk0,
  input  wire areset,
  output wire c0,
  output wire locked
);
  wire [4:0] clocks;

  assign c0 = clocks[0];

  altpll #(
    .bandwidth_type          ("AUTO"),
    .clk0_divide_by          (440),
    .clk0_duty_cycle         (50),
    .clk0_multiply_by        (189),
    .clk0_phase_shift        ("0"),
    .compensate_clock        ("CLK0"),
    .inclk0_input_frequency  (20000),
    .intended_device_family  ("Cyclone IV E"),
    .operation_mode          ("NORMAL"),
    .pll_type                ("AUTO"),
    .port_areset             ("PORT_USED"),
    .port_clk0               ("PORT_USED"),
    .port_inclk0             ("PORT_USED"),
    .port_inclk1             ("PORT_UNUSED"),
    .port_locked             ("PORT_USED"),
    .self_reset_on_loss_lock ("OFF"),
    .width_clock             (5)
  ) pll (
    .areset (areset),
    .inclk  ({1'b0, inclk0}),
    .clk    (clocks),
    .locked (locked)
  );
endmodule
