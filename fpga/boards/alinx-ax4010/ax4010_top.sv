module ax4010_top (
  input  wire       clk_50,
  input  wire       reset_n,
  input  wire       key1_n,
  output wire [3:0] led,
  output wire [4:0] vga_r, vga_b,
  output wire [5:0] vga_g,
  output wire vga_hs, vga_vs,
  output wire [12:0] sdram_addr,
  output wire [1:0] sdram_ba,
  output wire sdram_clk, sdram_cke, sdram_cs_n,
  output wire sdram_ras_n, sdram_cas_n, sdram_we_n,
  output wire [1:0] sdram_dqm,
  inout wire [15:0] sdram_dq
);
  wire master_clock;
  wire pll_locked;
  wire video_clock, video_read_clock, video_locked;
  wire reset_request = ~reset_n | ~pll_locked | ~video_locked;

  ax4010_pll clock_generator (
    .inclk0 (clk_50), .areset (~reset_n), .c0 (master_clock), .locked (pll_locked)
  );

  ax4010_video_pll video_clock_generator (
    .inclk0(clk_50), .areset(~reset_n), .clock(video_clock),
    .read_clock(video_read_clock), .locked(video_locked)
  );
  // Forward an inverted clock through the output DDR cell. SDRAM samples
  // commands halfway between internal edges; read data has half a cycle to settle.
  altddio_out #(.width(1), .intended_device_family("Cyclone IV E"),
    .power_up_high("OFF"), .oe_reg("UNREGISTERED")) sdram_clock_output (
    .outclock(video_clock), .outclocken(1'b1), .datain_h(1'b0), .datain_l(1'b1),
    .dataout(sdram_clk), .oe(1'b1), .aclr(1'b0), .aset(1'b0),
    .sclr(1'b0), .sset(1'b0), .oe_out()
  );
  reg [2:0] video_reset_pipe;
  always @(posedge video_clock or posedge reset_request) begin
    if (reset_request) video_reset_pipe <= 3'b111;
    else video_reset_pipe <= {video_reset_pipe[1:0],1'b0};
  end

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
  wire [7:0] cartridge_read_data, cartridge_read_mask, ppu_memory_read_data;

  famisoc_boot_memory boot_memory (
    .clock(master_clock), .reset(core_reset),
    .cpu_address(cartridge_address), .cpu_read_data(cartridge_read_data),
    .cpu_read_mask(cartridge_read_mask), .ppu_address(ppu_memory_address),
    .ppu_write(ppu_memory_write), .ppu_write_data(ppu_memory_write_data),
    .ppu_read_data(ppu_memory_read_data)
  );

  // The complete console core includes CPU/APU, OAM DMA, PPU register access,
  // NMI generation, background/sprite pipelines and pixel timing. The built-in
  // NROM boot cartridge supplies PRG, CHR and horizontally mirrored nametables.
  // No controller is attached: drive its data bits low rather than reading
  // floating CPU open-bus bits as buttons. SDRAM remains the VGA framebuffer.
  FamiConsole console (
    .io_cartridgeIrq(1'b0),
    .io_power_nesMode(1'b0), .io_power_softReset(1'b0),
    .io_power_putFirst(1'b0), .io_power_dmcReload(1'b0),
    .io_power_aneMask(8'hee), .io_power_lxaMask(8'hee),
    .io_power_ppuFlags(8'd0), .io_power_dotOffset(2'd0), .io_power_lateStrobe(1'b0),
    .io_power_loadRam(1'b0), .io_power_loadOam(1'b0), .io_power_loadPalette(1'b0),
    .io_power_address(11'd0), .io_power_data(8'd0),
    .clock                    (master_clock),
    .reset                    (core_reset),
    .io_controllers_address   (controller_address),
    .io_controllers_writeData (controller_write_data),
    .io_controllers_read      (controller_read),
    .io_controllers_write     (controller_write),
    .io_controllers_readData  (8'h00),
    .io_controllers_readMask  (8'h1f),
    .io_cartridge_address     (cartridge_address),
    .io_cartridge_writeData   (cartridge_write_data),
    .io_cartridge_read        (cartridge_read),
    .io_cartridge_write       (cartridge_write),
    .io_cartridge_readData    (cartridge_read_data),
    .io_cartridge_readMask    (cartridge_read_mask),
    .io_ppuMemory_address     (ppu_memory_address),
    .io_ppuMemory_read        (ppu_memory_read),
    .io_ppuMemory_write       (ppu_memory_write),
    .io_ppuMemory_writeData   (ppu_memory_write_data),
    .io_ppuMemory_readData    (ppu_memory_read_data),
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

  wire video_memory_ready, video_frame_available, video_fault;
  ax4010_video video (
    .clock(video_clock), .read_clock(video_read_clock), .reset(video_reset_pipe[2]),
    .core_clock(master_clock), .core_reset(core_reset),
    .pixel_valid(pixel_valid), .pixel_frame_start(pixel_frame_start),
    .pixel_frame_end(pixel_frame_end), .pixel_x(pixel_x), .pixel_y(pixel_y),
    .pixel_color(pixel_color), .pixel_emphasis(pixel_emphasis),
    .diagnostic_mode(diagnostic_mode),
    .vga_r(vga_r), .vga_g(vga_g), .vga_b(vga_b), .vga_hs(vga_hs), .vga_vs(vga_vs),
    .memory_ready(video_memory_ready), .frame_available(video_frame_available),
    .video_fault(video_fault), .sdram_addr(sdram_addr), .sdram_ba(sdram_ba),
    .sdram_cke(sdram_cke), .sdram_cs_n(sdram_cs_n),
    .sdram_ras_n(sdram_ras_n), .sdram_cas_n(sdram_cas_n), .sdram_we_n(sdram_we_n),
    .sdram_dqm(sdram_dqm), .sdram_dq(sdram_dq)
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

  assign led[0] = pll_locked & video_locked;
  assign led[1] = video_memory_ready & video_frame_available;
  assign led[2] = heartbeat[23];
  assign led[3] = video_fault | (diagnostic_mode & debug_activity);
endmodule
