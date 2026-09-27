// PPU -> asynchronous FIFO -> SDRAM double buffer -> two scanline caches -> VGA.
// Only complete frames are published; the producer waits for the old back
// buffer to be released and begins again at a PPU frameStart boundary.
module ax4010_video (
  input wire clock, read_clock, reset,
  input wire core_clock, core_reset,
  input wire pixel_valid, pixel_frame_start, pixel_frame_end,
  input wire [7:0] pixel_x, pixel_y,
  input wire [5:0] pixel_color,
  input wire [2:0] pixel_emphasis,
  input wire diagnostic_mode,
  output reg [4:0] vga_r, vga_b,
  output reg [5:0] vga_g,
  output reg vga_hs, vga_vs,
  output wire memory_ready,
  output reg frame_available,
  output wire video_fault,
  output wire [12:0] sdram_addr,
  output wire [1:0] sdram_ba,
  output wire sdram_cke, sdram_cs_n, sdram_ras_n, sdram_cas_n, sdram_we_n,
  output wire [1:0] sdram_dqm,
  inout wire [15:0] sdram_dq
);
  reg capture_request;
  (* altera_attribute = "-name SYNCHRONIZER_IDENTIFICATION FORCED_IF_ASYNCHRONOUS" *) reg [1:0] capture_sync;
  reg capture_seen, capturing, pattern_mode, overflow;
  wire begin_capture = pixel_frame_start && capture_sync[1] != capture_seen;
  wire capture_pixel = pixel_valid && (capturing || begin_capture);
  wire use_pattern = begin_capture ? diagnostic_mode : pattern_mode;
  wire border = pixel_x == 0 || pixel_x == 255 || pixel_y == 8 || pixel_y == 231;
  wire [8:0] capture_data = use_pattern ?
      {3'b0, (border ? 6'h30 : {pixel_y[7:6],pixel_x[7:4]})} :
      {pixel_emphasis,pixel_color};
  wire fifo_full, fifo_empty;
  wire [9:0] fifo_used;
  wire [8:0] fifo_data;
  wire fifo_take;

  always @(posedge core_clock) begin
    if (core_reset) begin
      capture_sync <= 0; capture_seen <= 0; capturing <= 0;
      pattern_mode <= 0; overflow <= 0;
    end else begin
      capture_sync <= {capture_sync[0],capture_request};
      if (begin_capture) begin
        capturing <= 1;
        capture_seen <= capture_sync[1];
        pattern_mode <= diagnostic_mode;
      end
      if (capture_pixel && pixel_frame_end) capturing <= 0;
      if (capture_pixel && fifo_full) overflow <= 1;
    end
  end

  dcfifo #(
    .intended_device_family("Cyclone IV E"), .lpm_numwords(1024),
    .lpm_width(9), .lpm_widthu(10), .lpm_showahead("ON"),
    .overflow_checking("ON"), .underflow_checking("ON"),
    .rdsync_delaypipe(4), .wrsync_delaypipe(4), .use_eab("ON"),
    .read_aclr_synch("ON"), .write_aclr_synch("ON")
  ) pixel_fifo (
    .aclr(reset | core_reset), .wrclk(core_clock), .rdclk(clock),
    .data(capture_data), .wrreq(capture_pixel && !fifo_full && !core_reset),
    .rdreq(fifo_take), .q(fifo_data), .wrfull(fifo_full),
    .rdempty(fifo_empty), .rdusedw(fifo_used),
    .rdfull(), .wrempty(), .wrusedw()
  );

  reg pixel_tick;
  reg [9:0] h, v;
  // Crop source rows 0..7 and 232..239, then center the remaining 256x224
  // image at 2x in 640x480. Each source pixel occupies exactly 2x2 pixels.
  localparam [9:0] PICTURE_LEFT = 64, PICTURE_RIGHT = 576;
  localparam [9:0] PICTURE_TOP = 16, PICTURE_BOTTOM = 464;
  wire picture_active = h >= PICTURE_LEFT && h < PICTURE_RIGHT &&
                        v >= PICTURE_TOP && v < PICTURE_BOTTOM;
  reg display_page, write_page, pending_frame, capture_started;
  reg [7:0] write_line;
  reg read_pending;
  reg [7:0] requested_line;
  reg operation_busy, operation_write;
  reg [7:0] operation_line, read_index;
  reg [7:0] cached_line0, cached_line1;
  reg [1:0] cache_valid;
  reg underrun;
  // Keep bring-up output independent of the core/FIFO/SDRAM path.  This is
  // also a two-flop crossing for the human-speed KEY1 diagnostic switch.
  reg [1:0] diagnostic_sync;
  (* altera_attribute = "-name SYNCHRONIZER_IDENTIFICATION FORCED_IF_ASYNCHRONOUS" *) reg [1:0] overflow_sync;
  wire transaction_ready, transaction_done, read_valid;
  wire [8:0] read_data;
  wire can_write = !pending_frame && fifo_used >= 10'd256;
  wire transaction_request = !operation_busy && (read_pending || can_write);
  wire transaction_write = !read_pending;
  wire [16:0] transaction_address = read_pending ?
      {display_page,requested_line,8'b0} : {write_page,write_line,8'b0};

  ax4010_sdram memory (
    .clock(clock), .read_clock(read_clock), .reset(reset), .request(transaction_request),
    .write_request(transaction_write), .word_address(transaction_address),
    .ready(transaction_ready), .write_data(fifo_data), .write_take(fifo_take),
    .read_data(read_data), .read_valid(read_valid), .done(transaction_done),
    .initialized(memory_ready), .sdram_addr(sdram_addr), .sdram_ba(sdram_ba),
    .sdram_cke(sdram_cke), .sdram_cs_n(sdram_cs_n),
    .sdram_ras_n(sdram_ras_n), .sdram_cas_n(sdram_cas_n),
    .sdram_we_n(sdram_we_n), .sdram_dqm(sdram_dqm), .sdram_dq(sdram_dq)
  );

  // Keep all 240 source rows in SDRAM and prefetch through the black margins.
  // Centering the crop makes source_y = (v - 16)/2 + 8 = v/2, so the cache
  // addressing and complete-frame publication need no crop-specific offset.
  // The cache for line N+1 is filled while the second copy of line N scans.
  // The 31.75 us lead time exceeds a write burst + refresh + read burst.
  (* ramstyle = "M9K" *) reg [8:0] scanlines [0:511];
  wire [8:0] cache_address = {v[1],h[8:1] - 8'd32};
  reg [8:0] scan_pixel;
  always @(posedge clock) begin
    if (read_valid) scanlines[{operation_line[0],read_index}] <= read_data;
    scan_pixel <= scanlines[cache_address];
  end
  wire cache_hit = v[1] ? (cache_valid[1] && cached_line1 == v[8:1]) :
                                  (cache_valid[0] && cached_line0 == v[8:1]);
  wire [15:0] rgb;
  ax4010_palette palette (.pixel(scan_pixel), .rgb(rgb));
  wire [9:0] active_h = h - 10'd64;
  wire direct_border = h == PICTURE_LEFT || h == PICTURE_RIGHT - 1'b1 ||
                       v == PICTURE_TOP || v == PICTURE_BOTTOM - 1'b1;
  wire [5:0] direct_color = direct_border ? 6'h30 : {v[8:7],active_h[8:5]};
  wire [15:0] direct_rgb;
  ax4010_palette direct_palette (.pixel({3'b0,direct_color}), .rgb(direct_rgb));
  wire direct_pattern = diagnostic_sync[1] || !frame_available;
  assign video_fault = overflow_sync[1] || underrun;

  always @(posedge clock) begin
    if (reset) begin
      capture_request <= 0; capture_started <= 0;
      pixel_tick <= 0; h <= 0; v <= 0;
      display_page <= 1; write_page <= 0; pending_frame <= 0;
      frame_available <= 0; write_line <= 0;
      read_pending <= 0; requested_line <= 0;
      operation_busy <= 0; operation_write <= 0; operation_line <= 0;
      read_index <= 0; cache_valid <= 0; cached_line0 <= 0; cached_line1 <= 0;
      vga_r <= 0; vga_g <= 0; vga_b <= 0; vga_hs <= 1; vga_vs <= 1;
      overflow_sync <= 0; underrun <= 0;
      diagnostic_sync <= 0;
    end else begin
      pixel_tick <= !pixel_tick;
      overflow_sync <= {overflow_sync[0],overflow};
      diagnostic_sync <= {diagnostic_sync[0],diagnostic_mode};
      if (fifo_take && fifo_empty) underrun <= 1;
      if (memory_ready && !capture_started) begin
        capture_request <= !capture_request;
        capture_started <= 1;
      end
      if (transaction_request && transaction_ready) begin
        operation_busy <= 1;
        operation_write <= transaction_write;
        operation_line <= read_pending ? requested_line : write_line;
        read_index <= 0;
        if (read_pending) read_pending <= 0;
      end
      if (read_valid) read_index <= read_index + 1'b1;
      if (transaction_done) begin
        operation_busy <= 0;
        if (operation_write) begin
          if (write_line == 239) begin pending_frame <= 1; write_line <= 0; end
          else write_line <= write_line + 1'b1;
        end else begin
          cache_valid[operation_line[0]] <= 1;
          if (operation_line[0]) cached_line1 <= operation_line;
          else cached_line0 <= operation_line;
        end
      end
      if (pixel_tick) begin
        if (h == 799) begin
          h <= 0;
          if (v == 524) v <= 0;
          else v <= v + 1'b1;
        end else h <= h + 1'b1;
        vga_hs <= !(h >= 656 && h < 752);
        vga_vs <= !(v >= 490 && v < 492);
        vga_r <= 0; vga_g <= 0; vga_b <= 0;
        if (picture_active) begin
          if (direct_pattern) begin
            vga_r <= direct_rgb[15:11]; vga_g <= direct_rgb[10:5]; vga_b <= direct_rgb[4:0];
          end else if (cache_hit) begin
            vga_r <= rgb[15:11]; vga_g <= rgb[10:5]; vga_b <= rgb[4:0];
          end
        end
        if (h == PICTURE_LEFT && picture_active && frame_available && !cache_hit) underrun <= 1;
        // No reads are in flight when a completed frame is published here.
        if (h == 0 && v == 480 && pending_frame) begin
          display_page <= write_page;
          write_page <= !write_page;
          pending_frame <= 0;
          frame_available <= 1;
          cache_valid <= 0;
          capture_request <= !capture_request;
        end
        if (h == 0 && frame_available && (v == 524 || (v[0] && v < 479))) begin
          if (read_pending) underrun <= 1;
          read_pending <= 1;
          requested_line <= v == 524 ? 8'd0 : v[8:1] + 1'b1;
        end
      end
    end
  end
endmodule
