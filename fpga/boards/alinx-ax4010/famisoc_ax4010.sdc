create_clock -name clk_50 -period 20.000 [get_ports {clk_50}]
derive_pll_clocks
derive_clock_uncertainty

# ALTDDIO_OUT forwards the falling edge of the 50.4 MHz video clock.
create_generated_clock -name sdram_clk -source [get_pins {video_clock_generator|pll|auto_generated|pll1|clk[0]}] -divide_by 1 -invert [get_ports {sdram_clk}]
# H57V2562: tAC <= 6 ns, tOH >= 2 ns, tSU >= 1.5 ns, tH >= 0.8 ns.
# Include 0.5-1 ns allowance for PCB skew and interface settling.
set_input_delay -clock sdram_clk -max 6.5 [get_ports {sdram_dq[*]}]
set_input_delay -clock sdram_clk -min 1.5 [get_ports {sdram_dq[*]}]
set_output_delay -clock sdram_clk -max 2.5 [get_ports {sdram_addr[*] sdram_ba[*] sdram_cke sdram_cs_n sdram_ras_n sdram_cas_n sdram_we_n sdram_dqm[*] sdram_dq[*]}]
set_output_delay -clock sdram_clk -min -1.8 [get_ports {sdram_addr[*] sdram_ba[*] sdram_cke sdram_cs_n sdram_ras_n sdram_cas_n sdram_we_n sdram_dqm[*] sdram_dq[*]}]

# VGA has no forwarded pixel clock. Require registered RGB/sync outputs to
# settle within one 50.4 MHz cycle (half of their 25.2 MHz pixel interval).
set_output_delay -clock {video_clock_generator|pll|auto_generated|pll1|clk[0]} -max 5.0 [get_ports {vga_r[*] vga_g[*] vga_b[*] vga_hs vga_vs}]
set_output_delay -clock {video_clock_generator|pll|auto_generated|pll1|clk[0]} -min 0.0 [get_ports {vga_r[*] vga_g[*] vga_b[*] vga_hs vga_vs}]

# PPU samples cross via dcfifo; capture requests/faults use two-flop synchronizers.
set_clock_groups -asynchronous -group [get_clocks {clock_generator|pll|auto_generated|pll1|clk[0]}] -group [get_clocks {video_clock_generator|pll|auto_generated|pll1|clk[0] video_clock_generator|pll|auto_generated|pll1|clk[1] sdram_clk}]

# Board controls are synchronized before use in the master-clock domain.
set_false_path -from [get_ports {reset_n key1_n}]

# LEDs are human-visible indicators and have no external synchronous receiver.
set_false_path -to [get_ports {led[*]}]
