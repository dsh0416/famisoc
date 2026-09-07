create_clock -name clk_50 -period 20.000 [get_ports {clk_50}]
derive_pll_clocks
derive_clock_uncertainty

# Board controls are synchronized before use in the master-clock domain.
set_false_path -from [get_ports {reset_n key1_n}]

# LEDs are human-visible indicators and have no external synchronous receiver.
set_false_path -to [get_ports {led[*]}]
