`timescale 1ns/1ps

module mister_boot_tb;
  reg master_clock = 0, reset = 1, soft_reset = 0, nes_mode = 0;
  reg [31:0] joystick_0 = 0, joystick_1 = 0;
  wire [23:0] rgb;
  wire hs, vs, de, ce_pixel;
  wire [15:0] pcm;
  always #23.28 master_clock = ~master_clock;

  famisoc_mister_core dut (.*);

  localparam [31:0] FnvBasis = 32'h811c9dc5;
  reg [31:0] signature = FnvBasis, last_signature;
  integer frames = 0, dots = 0, active_pixels = 0, active_lines = 0;
  integer line_pixels = 0, hsync_count = 0, clocks_after_ce = 0;
  reg tracking = 0, saw_vs_low = 0, previous_vs = 0, previous_de = 0, previous_hs = 0;
  reg saw_ce = 0, saw_short_frame = 0, previous_reset = 1;
  reg [15:0] previous_pcm = 0;
  integer pcm_changes = 0, clocks_after_pcm = 0;

  // Decode the pins seen by the framework. Each interval between VS pulses
  // includes exactly one visible picture and the following pre-render line.
  always @(posedge master_clock) begin
    if (reset != previous_reset || (nes_mode && soft_reset)) begin
      tracking = 0;
      saw_vs_low = 0;
      saw_ce = 0;
      frames = 0;
    end else if (ce_pixel) begin
      if (saw_ce && clocks_after_ce != 3)
        $fatal(1, "Expected a pixel every four master clocks, gap=%0d", clocks_after_ce + 1);
      saw_ce = 1;
      clocks_after_ce = 0;
      if (!vs) saw_vs_low = 1;
      if (vs && !previous_vs && saw_vs_low) begin
        if (tracking) begin
          if (dots != 341*262 && dots != 341*262-1)
            $fatal(1, "Unexpected frame length %0d dots", dots);
          if (!reset && dots == 341*262-1) saw_short_frame = 1;
          if (active_lines != 240 || active_pixels != 256*240 || hsync_count != 262)
            $fatal(1, "Invalid raster: lines=%0d pixels=%0d HS=%0d", active_lines, active_pixels, hsync_count);
          frames++;
          last_signature = signature;
        end
        tracking = 1;
        dots = 0;
        active_lines = 0;
        active_pixels = 0;
        hsync_count = 0;
        signature = FnvBasis;
      end
      if (tracking) begin
        dots++;
        if (hs && !previous_hs) hsync_count++;
        if (de) begin
          if (hs || vs) $fatal(1, "DE overlaps sync");
          if (reset && rgb != 0) $fatal(1, "Idle raster must be black");
          line_pixels++;
          active_pixels++;
          signature = (signature ^ {8'b0, rgb}) * 32'h01000193;
        end else if (previous_de) begin
          if (line_pixels != 256) $fatal(1, "Line contains %0d active pixels", line_pixels);
          active_lines++;
          line_pixels = 0;
        end
      end else line_pixels = 0;
      previous_vs = vs;
      previous_hs = hs;
      previous_de = de;
    end else clocks_after_ce++;
    // The Boot ROM leaves the triangle DAC at its power-on level. Its step
    // passes through the FIR/DC blocker, exercising the real PCM output.
    if (reset || soft_reset) begin
      if (previous_reset && pcm != 0) $fatal(1, "Audio active in reset");
      pcm_changes = 0;
      clocks_after_pcm = 0;
    end else begin
      clocks_after_pcm++;
      if (pcm != previous_pcm) begin
        if (pcm_changes != 0 && clocks_after_pcm < 447)
          $fatal(1, "PCM changed before the 48 kHz sample deadline");
        pcm_changes++;
        clocks_after_pcm = 0;
      end
    end
    previous_pcm = pcm;
    previous_reset = reset;
  end

  task automatic check_picture(input integer delay_frames, input [31:0] expected);
    integer target;
    target = frames + delay_frames;
    wait (frames >= target);
    @(negedge master_clock);
    if (last_signature != expected)
      $fatal(1, "Menu RGB signature at frame %0d: expected %08h, got %08h",
             frames, expected, last_signature);
  endtask

  reg [31:0] boot, down, action;
  initial begin
    if (!$value$plusargs("boot=%h", boot) || !$value$plusargs("down=%h", down) ||
        !$value$plusargs("action=%h", action)) $fatal(1, "Missing reference signatures");
    wait (frames == 1);
    @(negedge master_clock); reset = 0;
    repeat (2) @(posedge master_clock);
    check_picture(22, boot);
    joystick_1[2] = 1; // P2 Down must not move the P1 menu.
    check_picture(7, boot);
    joystick_1 = 0;
    joystick_0[2] = 1; // MiSTer Down
    check_picture(8, down);
    joystick_0 = 0;
    check_picture(2, down);
    joystick_0[4] = 1; // MiSTer A
    check_picture(6, action);
    joystick_0 = 0;
    if (!saw_short_frame) $fatal(1, "Rendering never produced the NTSC odd short frame");
    if (pcm_changes < 10) $fatal(1, "Expected PCM output during startup, got %0d changes", pcm_changes);
    // The original Famicom RESET switch leaves the raster running.
    soft_reset = 1;
    repeat (8) @(posedge master_clock);
    @(negedge master_clock);
    if (dut.dot == 0 && dut.scanline == 0) $fatal(1, "Famicom reset restarted the PPU");
    soft_reset = 0;
    check_picture(22, boot);
    // A front-loader resets both chips. Verify reset origin directly.
    nes_mode = 1;
    soft_reset = 1;
    repeat (8) @(posedge master_clock);
    @(negedge master_clock);
    if (dut.dot != 0 || dut.scanline != 0) $fatal(1, "NES reset missed PPU");
    soft_reset = 0;
    reset = 1;
    repeat (8) @(posedge master_clock);
    @(negedge master_clock); reset = 0;
    repeat (2) @(posedge master_clock);
    check_picture(22, boot);
    $display("PASS: idle raster, NTSC timing, boot menu RGB, both joystick inputs, PCM and warm reset");
    $finish;
  end
  initial begin #2000000000; $fatal(1, "MiSTer boot timeout at frame %0d", frames); end
endmodule
