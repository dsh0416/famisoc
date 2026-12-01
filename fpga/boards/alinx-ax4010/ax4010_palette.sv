module ax4010_palette (input wire [8:0] pixel, output wire [15:0] rgb);
  wire [23:0] rgb888;
  famisoc_palette palette (.pixel(pixel), .rgb(rgb888));
  assign rgb = {rgb888[23:19], rgb888[15:10], rgb888[7:3]};
endmodule
