module ax4010_top (
  input  wire       clk_50,
  input  wire       reset_n,
  input  wire       key1_n,
  output wire [3:0] led
);
  wire master_clock;
  wire pll_locked;
  wire reset_request = ~reset_n | ~pll_locked;

  ax4010_pll clock_generator (
    .inclk0 (clk_50),
    .areset (~reset_n),
    .c0     (master_clock),
    .locked (pll_locked)
  );

  // Asynchronous assertion, synchronous release after PLL lock.
  reg [2:0] reset_pipe;
  always @(posedge master_clock or posedge reset_request) begin
    if (reset_request)
      reset_pipe <= 3'b111;
    else
      reset_pipe <= {reset_pipe[1:0], 1'b0};
  end
  wire core_reset = reset_pipe[2];

  wire cpu_enable;
  wire cpu_prepare;
  wire ppu_enable;
  wire apu_enable;
  NtscTiming timing (
    .clock         (master_clock),
    .reset         (core_reset),
    .io_cpuEnable  (cpu_enable),
    .io_cpuPrepare (cpu_prepare),
    .io_ppuEnable  (ppu_enable),
    .io_apuEnable  (apu_enable)
  );

  reg [1:0] key1_sync;
  always @(posedge master_clock) begin
    if (core_reset)
      key1_sync <= 2'b11;
    else
      key1_sync <= {key1_sync[0], key1_n};
  end
  wire diagnostic_mode = ~key1_sync[1];

  // On reset, program Pulse 1 for an approximately 440 Hz constant-volume
  // tone. A write is held for one complete CPU-enable interval.
  reg [2:0] init_step;
  reg [15:0] diagnostic_counter;
  always @(posedge master_clock) begin
    if (core_reset) begin
      init_step <= 3'd0;
      diagnostic_counter <= 16'd0;
    end else if (cpu_enable) begin
      if (init_step < 3'd5)
        init_step <= init_step + 1'b1;
      if (diagnostic_mode)
        diagnostic_counter <= diagnostic_counter + 1'b1;
    end
  end

  reg [15:0] demo_address;
  reg [7:0] demo_data;
  always @* begin
    demo_address = 16'h0000;
    demo_data = 8'h00;
    case (init_step)
      3'd0: begin demo_address = 16'h4017; demo_data = 8'h40; end
      3'd1: begin demo_address = 16'h4015; demo_data = 8'h01; end
      3'd2: begin demo_address = 16'h4000; demo_data = 8'hBF; end
      3'd3: begin demo_address = 16'h4002; demo_data = 8'hFD; end
      3'd4: begin demo_address = 16'h4003; demo_data = 8'hF8; end
      default: begin demo_address = 16'h0000; demo_data = 8'h00; end
    endcase
  end

  wire [15:0] bus_address = diagnostic_mode
    ? (16'h4000 | {11'd0, diagnostic_counter[4:0]}) : demo_address;
  wire [7:0] bus_write_data = diagnostic_mode
    ? diagnostic_counter[12:5] : demo_data;
  wire bus_write = diagnostic_mode | (init_step < 3'd5);

  wire [7:0] bus_read_data;
  wire [7:0] bus_read_mask;
  wire irq;
  wire [3:0] pulse1;
  wire [3:0] pulse2;
  wire [3:0] triangle;
  wire [3:0] noise;
  wire [6:0] dmc;
  wire [7:0] length0;
  wire [7:0] length1;
  wire [7:0] length2;
  wire [7:0] length3;
  wire [2:0] pulse_phase0;
  wire [2:0] pulse_phase1;
  wire [10:0] pulse_period0;
  wire [10:0] pulse_period1;
  wire [3:0] envelope0;
  wire [3:0] envelope1;
  wire [3:0] envelope2;
  wire [4:0] triangle_phase;
  wire [6:0] triangle_linear;
  wire [14:0] noise_shift;
  wire quarter;
  wire half;
  wire cpu_phase;
  wire [15:0] mixed;
  wire pcm_valid;
  wire [15:0] pcm;

  ApuAudio audio (
    .clock                    (master_clock),
    .reset                    (core_reset),
    .io_cpuEnable             (apu_enable),
    .io_bus_address           (bus_address),
    .io_bus_write             (bus_write),
    .io_bus_read              (1'b0),
    .io_bus_writeData         (bus_write_data),
    .io_bus_readData          (bus_read_data),
    .io_bus_readMask          (bus_read_mask),
    .io_irq                   (irq),
    .io_debug_pulse1          (pulse1),
    .io_debug_pulse2          (pulse2),
    .io_debug_triangle        (triangle),
    .io_debug_noise           (noise),
    .io_debug_dmc             (dmc),
    .io_debug_lengths_0       (length0),
    .io_debug_lengths_1       (length1),
    .io_debug_lengths_2       (length2),
    .io_debug_lengths_3       (length3),
    .io_debug_pulsePhases_0   (pulse_phase0),
    .io_debug_pulsePhases_1   (pulse_phase1),
    .io_debug_pulsePeriods_0  (pulse_period0),
    .io_debug_pulsePeriods_1  (pulse_period1),
    .io_debug_envelopes_0     (envelope0),
    .io_debug_envelopes_1     (envelope1),
    .io_debug_envelopes_2     (envelope2),
    .io_debug_trianglePhase   (triangle_phase),
    .io_debug_triangleLinear  (triangle_linear),
    .io_debug_noiseShift      (noise_shift),
    .io_debug_quarter         (quarter),
    .io_debug_half            (half),
    .io_debug_cpuPhase        (cpu_phase),
    .io_mixed                 (mixed),
    .io_pcmValid              (pcm_valid),
    .io_pcm                   (pcm)
  );

  // Keep all APU observability live in diagnostic mode, preventing synthesis
  // from reducing the resource report to only the default Pulse 1 demo path.
  wire debug_activity = ^{bus_read_data, bus_read_mask, irq, pulse1, pulse2,
    triangle, noise, dmc, length0, length1, length2, length3, pulse_phase0,
    pulse_phase1, pulse_period0, pulse_period1, envelope0, envelope1,
    envelope2, triangle_phase, triangle_linear, noise_shift, quarter, half,
    cpu_phase, mixed, pcm_valid, pcm, cpu_prepare, ppu_enable};

  reg pulse1_active_d;
  reg [10:0] pulse_cycles;
  always @(posedge master_clock) begin
    if (core_reset) begin
      pulse1_active_d <= 1'b0;
      pulse_cycles <= 11'd0;
    end else begin
      pulse1_active_d <= |pulse1;
      if ((|pulse1) & ~pulse1_active_d)
        pulse_cycles <= pulse_cycles + 1'b1;
    end
  end

  assign led[0] = pll_locked;
  assign led[1] = ~core_reset;
  assign led[2] = pulse_cycles[8];
  assign led[3] = pulse_cycles[10] ^ (diagnostic_mode & debug_activity);
endmodule
