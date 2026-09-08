// Same 64-color table and emphasis attenuation as native/src/core.zig.
module ax4010_palette (input wire [8:0] pixel, output wire [15:0] rgb);
  reg [23:0] base;
  reg [7:0] r, g, b;
  function automatic [7:0] attenuate(input [7:0] value);
    reg [9:0] scaled;
    begin
      scaled = {2'b0,value} + {1'b0,value,1'b0};
      attenuate = scaled[9:2];
    end
  endfunction
  always @* begin
    case (pixel[5:0])
      6'd0: base = 24'h666666;
      6'd1: base = 24'h002a88;
      6'd2: base = 24'h1412a7;
      6'd3: base = 24'h3b00a4;
      6'd4: base = 24'h5c007e;
      6'd5: base = 24'h6e0040;
      6'd6: base = 24'h6c0600;
      6'd7: base = 24'h561d00;
      6'd8: base = 24'h333500;
      6'd9: base = 24'h0b4800;
      6'd10: base = 24'h005200;
      6'd11: base = 24'h004f08;
      6'd12: base = 24'h00404d;
      6'd13: base = 24'h000000;
      6'd14: base = 24'h000000;
      6'd15: base = 24'h000000;
      6'd16: base = 24'hadadad;
      6'd17: base = 24'h155fd9;
      6'd18: base = 24'h4240ff;
      6'd19: base = 24'h7527fe;
      6'd20: base = 24'ha01acc;
      6'd21: base = 24'hb71e7b;
      6'd22: base = 24'hb53120;
      6'd23: base = 24'h994e00;
      6'd24: base = 24'h6b6d00;
      6'd25: base = 24'h388700;
      6'd26: base = 24'h0c9300;
      6'd27: base = 24'h008f32;
      6'd28: base = 24'h007c8d;
      6'd29: base = 24'h000000;
      6'd30: base = 24'h000000;
      6'd31: base = 24'h000000;
      6'd32: base = 24'hfffeff;
      6'd33: base = 24'h64b0ff;
      6'd34: base = 24'h9290ff;
      6'd35: base = 24'hc676ff;
      6'd36: base = 24'hf36aff;
      6'd37: base = 24'hfe6ecc;
      6'd38: base = 24'hfe8170;
      6'd39: base = 24'hea9e22;
      6'd40: base = 24'hbcbe00;
      6'd41: base = 24'h88d800;
      6'd42: base = 24'h5ce430;
      6'd43: base = 24'h45e082;
      6'd44: base = 24'h48cdde;
      6'd45: base = 24'h4f4f4f;
      6'd46: base = 24'h000000;
      6'd47: base = 24'h000000;
      6'd48: base = 24'hfffeff;
      6'd49: base = 24'hc0dfff;
      6'd50: base = 24'hd3d2ff;
      6'd51: base = 24'he8c8ff;
      6'd52: base = 24'hfbc2ff;
      6'd53: base = 24'hfec4ea;
      6'd54: base = 24'hfeccc5;
      6'd55: base = 24'hf7d8a5;
      6'd56: base = 24'he4e594;
      6'd57: base = 24'hcfef96;
      6'd58: base = 24'hbdf4ab;
      6'd59: base = 24'hb3f3cc;
      6'd60: base = 24'hb5ebf2;
      6'd61: base = 24'hb8b8b8;
      6'd62: base = 24'h000000;
      6'd63: base = 24'h000000;
      default: base = 24'b0;
    endcase
    r = base[23:16]; g = base[15:8]; b = base[7:0];
    if (pixel[6]) begin g = attenuate(g); b = attenuate(b); end
    if (pixel[7]) begin r = attenuate(r); b = attenuate(b); end
    if (pixel[8]) begin r = attenuate(r); g = attenuate(g); end
  end
  assign rgb = {r[7:3],g[7:2],b[7:3]};
endmodule
