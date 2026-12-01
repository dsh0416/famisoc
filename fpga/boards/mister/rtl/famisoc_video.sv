// Native NTSC raster. MiSTer samples RGB, sync and DE when ce_pixel is high.
module famisoc_video (
  input  wire        clock,
  input  wire        reset,
  input  wire        ppu_enable,
  input  wire [8:0]  dot,
  input  wire [8:0]  scanline,
  input  wire [8:0]  pixel,
  output reg         ce_pixel,
  output reg         hsync,
  output reg         vsync,
  output reg         de,
  output reg  [23:0] rgb
);
  // The PPU stops on reset. Supply a black raster so the scaler and OSD can
  // continue to operate while reset is held, including at power-on.
  reg [1:0] idle_phase = 0;
  reg [8:0] idle_dot = 0;
  reg [8:0] idle_line = 0;
  always @(posedge clock) begin
    if (!reset) begin
      idle_phase <= 0;
      idle_dot   <= 0;
      idle_line  <= 0;
    end else begin
      idle_phase <= idle_phase + 1'b1;
      if (idle_phase == 3) begin
        if (idle_dot == 340) begin
          idle_dot  <= 0;
          idle_line <= idle_line == 261 ? 9'd0 : idle_line + 1'b1;
        end else begin
          idle_dot <= idle_dot + 1'b1;
        end
      end
    end
  end

  wire [8:0] x = reset ? idle_dot  : dot;
  wire [8:0] y = reset ? idle_line : scanline;
  wire tick = reset ? idle_phase == 3 : ppu_enable;
  wire visible = x >= 1 && x <= 256 && y < 240;
  wire [23:0] color;
  famisoc_palette palette (.pixel(pixel), .rgb(color));

  always @(posedge clock) begin
    ce_pixel <= tick;
    if (tick) begin
      hsync <= x >= 280 && x < 305;
      vsync <= y >= 244 && y < 247;
      de    <= visible;
      rgb   <= visible && !reset ? color : 24'd0;
    end
  end
endmodule
