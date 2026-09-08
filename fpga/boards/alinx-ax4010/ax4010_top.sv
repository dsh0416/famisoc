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
    .inclk0 (clk_50), .areset (~reset_n), .c0 (master_clock), .locked (pll_locked)
  );

  reg [2:0] reset_pipe;
  always @(posedge master_clock or posedge reset_request) begin
    if (reset_request) reset_pipe <= 3'b111;
    else reset_pipe <= {reset_pipe[1:0], 1'b0};
  end
  wire core_reset = reset_pipe[2];

  reg [1:0] key1_sync;
  always @(posedge master_clock) begin
    if (core_reset) key1_sync <= 2'b11;
    else key1_sync <= {key1_sync[0], key1_n};
  end
  wire diagnostic_mode = ~key1_sync[1];

  wire cpu_enable, ppu_enable, apu_enable, dma_active, irq;
  wire [7:0] open_bus;
  wire [15:0] cpu_pc;
  wire [7:0] cpu_a, cpu_x, cpu_y, cpu_sp, cpu_status, cpu_opcode;
  wire cpu_sync, cpu_jammed;
  wire [3:0] pulse1, pulse2, triangle, noise;
  wire [6:0] dmc;
  wire [15:0] mixed, pcm;
  wire pcm_valid;
  wire [15:0] controller_address, cartridge_address;
  wire [7:0] controller_write_data, cartridge_write_data;
  wire controller_read, controller_write, cartridge_read, cartridge_write;
  wire [13:0] ppu_memory_address;
  wire [7:0] ppu_memory_write_data;
  wire ppu_memory_read, ppu_memory_write;
  wire [8:0] ppu_dot, ppu_scanline;
  wire [31:0] ppu_frame;
  wire [14:0] ppu_vram_address;
  wire [7:0] ppu_control, ppu_mask, ppu_status;
  wire pixel_valid, pixel_frame_start, pixel_frame_end;
  wire [7:0] pixel_x, pixel_y;
  wire [5:0] pixel_color;
  wire [2:0] pixel_emphasis;

  // The complete console core includes CPU/APU, OAM DMA, PPU register access,
  // NMI generation, background/sprite pipelines and pixel timing. External
  // cartridge, controller and PPU memory buses remain unpopulated on this
  // synthesis/clock smoke target.
  FamiConsole console (
    .clock                    (master_clock),
    .reset                    (core_reset),
    .io_controllers_address   (controller_address),
    .io_controllers_writeData (controller_write_data),
    .io_controllers_read      (controller_read),
    .io_controllers_write     (controller_write),
    .io_controllers_readData  (8'h00),
    .io_controllers_readMask  (8'h00),
    .io_cartridge_address     (cartridge_address),
    .io_cartridge_writeData   (cartridge_write_data),
    .io_cartridge_read        (cartridge_read),
    .io_cartridge_write       (cartridge_write),
    .io_cartridge_readData    (8'h00),
    .io_cartridge_readMask    (8'h00),
    .io_ppuMemory_address     (ppu_memory_address),
    .io_ppuMemory_read        (ppu_memory_read),
    .io_ppuMemory_write       (ppu_memory_write),
    .io_ppuMemory_writeData   (ppu_memory_write_data),
    .io_ppuMemory_readData    (8'h00),
    .io_cpuEnable             (cpu_enable),
    .io_ppuEnable             (ppu_enable),
    .io_apuEnable             (apu_enable),
    .io_dmaActive             (dma_active),
    .io_openBus               (open_bus),
    .io_irq                   (irq),
    .io_cpuDebug_pc           (cpu_pc),
    .io_cpuDebug_a            (cpu_a),
    .io_cpuDebug_x            (cpu_x),
    .io_cpuDebug_y            (cpu_y),
    .io_cpuDebug_sp           (cpu_sp),
    .io_cpuDebug_status       (cpu_status),
    .io_cpuDebug_opcode       (cpu_opcode),
    .io_cpuDebug_sync         (cpu_sync),
    .io_cpuDebug_jammed       (cpu_jammed),
    .io_apuDebug_pulse1       (pulse1),
    .io_apuDebug_pulse2       (pulse2),
    .io_apuDebug_triangle     (triangle),
    .io_apuDebug_noise        (noise),
    .io_apuDebug_dmc          (dmc),
    .io_ppuDebug_dot          (ppu_dot),
    .io_ppuDebug_scanline     (ppu_scanline),
    .io_ppuDebug_frame        (ppu_frame),
    .io_ppuDebug_vramAddress  (ppu_vram_address),
    .io_ppuDebug_control      (ppu_control),
    .io_ppuDebug_mask         (ppu_mask),
    .io_ppuDebug_status       (ppu_status),
    .io_pixel_valid           (pixel_valid),
    .io_pixel_x               (pixel_x),
    .io_pixel_y               (pixel_y),
    .io_pixel_color           (pixel_color),
    .io_pixel_emphasis        (pixel_emphasis),
    .io_pixel_frameStart      (pixel_frame_start),
    .io_pixel_frameEnd        (pixel_frame_end),
    .io_mixed                 (mixed),
    .io_pcmValid              (pcm_valid),
    .io_pcm                   (pcm)
  );

  // KEY1 folds CPU/APU/PPU observability onto LED3 so Quartus retains the
  // complete implementation for resource and timing validation.
  wire debug_activity = ^{cpu_pc, cpu_a, cpu_x, cpu_y, cpu_sp, cpu_status,
    cpu_opcode, cpu_sync, cpu_jammed, dma_active, open_bus, irq, pulse1,
    pulse2, triangle, noise, dmc, mixed, pcm_valid, pcm, cpu_enable,
    ppu_enable, apu_enable, controller_address, controller_write_data,
    controller_read, controller_write, cartridge_address,
    cartridge_write_data, cartridge_read, cartridge_write,
    ppu_memory_address, ppu_memory_read, ppu_memory_write,
    ppu_memory_write_data, ppu_dot, ppu_scanline, ppu_frame,
    ppu_vram_address, ppu_control, ppu_mask, ppu_status, pixel_valid,
    pixel_x, pixel_y, pixel_color, pixel_emphasis, pixel_frame_start,
    pixel_frame_end};

  reg [23:0] heartbeat;
  always @(posedge master_clock) begin
    if (core_reset) heartbeat <= 24'd0;
    else heartbeat <= heartbeat + 1'b1;
  end

  assign led[0] = pll_locked;
  assign led[1] = ~core_reset;
  assign led[2] = heartbeat[23];
  assign led[3] = diagnostic_mode & debug_activity;
endmodule
