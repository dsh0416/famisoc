`timescale 1ps/1ps

// Functional model of the vendor show-ahead FIFO. Gray-pointer implementation
// and metastability protection are supplied by Quartus's dcfifo megafunction.
module dcfifo #(
  parameter intended_device_family="", lpm_numwords=1024, lpm_width=9, lpm_widthu=10,
  parameter lpm_showahead="ON", overflow_checking="ON", underflow_checking="ON",
  parameter rdsync_delaypipe=4, wrsync_delaypipe=4, use_eab="ON",
  parameter read_aclr_synch="ON", write_aclr_synch="ON"
) (
  input wire aclr, wrclk, rdclk, wrreq, rdreq,
  input wire [lpm_width-1:0] data,
  output wire [lpm_width-1:0] q,
  output wire wrfull, rdempty, rdfull, wrempty,
  output wire [lpm_widthu-1:0] rdusedw, wrusedw
);
  reg [lpm_width-1:0] storage [0:lpm_numwords-1];
  reg [lpm_widthu:0] wp=0, rp=0;
  reg [lpm_widthu:0] wp_sync [0:3], rp_sync [0:3];
  wire [lpm_widthu:0] rd_count = wp_sync[3]-rp;
  wire [lpm_widthu:0] wr_count = wp-rp_sync[3];
  assign rdusedw = rd_count[lpm_widthu-1:0];
  assign wrusedw = wr_count[lpm_widthu-1:0];
  assign wrfull = wr_count == lpm_numwords;
  assign rdfull = rd_count == lpm_numwords;
  assign rdempty = rd_count == 0;
  assign wrempty = wr_count == 0;
  assign q = storage[rp[lpm_widthu-1:0]];
  always @(posedge wrclk or posedge aclr) begin
    if (aclr) begin wp <= 0; for (int i=0;i<4;i++) rp_sync[i]<=0; end
    else begin
      rp_sync[0]<=rp;
      for (int i=1;i<4;i++) rp_sync[i]<=rp_sync[i-1];
      if (wrreq) begin
        assert(!wrfull) else $fatal(1,"FIFO overflow");
        storage[wp[lpm_widthu-1:0]]<=data; wp<=wp+1'b1;
      end
    end
  end
  always @(posedge rdclk or posedge aclr) begin
    if (aclr) begin rp <= 0; for (int i=0;i<4;i++) wp_sync[i]<=0; end
    else begin
      wp_sync[0]<=wp;
      for (int i=1;i<4;i++) wp_sync[i]<=wp_sync[i-1];
      if (rdreq) begin
        assert(!rdempty) else $fatal(1,"FIFO underflow");
        rp<=rp+1'b1;
      end
    end
  end
endmodule

// SDR SDRAM protocol model with CAS latency and worst-case 6 ns access time.
// Checks initialization, row bounds, burst size, recovery and refresh deadlines.
module sdram_model (
  input wire clock, reset, cke, cs_n, ras_n, cas_n, we_n,
  input wire [12:0] addr,
  input wire [1:0] ba, dqm,
  inout wire [15:0] dq
);
  reg [15:0] storage [0:131071];
  reg [15:0] data_out;
  reg driving=0;
  assign dq = driving ? data_out : 16'bz;
  integer cycle=0, last_active=-100, last_pre=-100, last_ref=-100;
  integer last_write=-100, last_mode=-100, init_refs=0;
  integer row=0, col=0, beats=0, latency=0;
  integer refreshes=0, reads=0, writes=0;
  reg active=0, reading=0, writing=0, configured=0;
  wire [2:0] cmd = {ras_n,cas_n,we_n};
  always @(negedge clock) begin
    cycle++;
    if (reset) begin
      // SDRAM has no reset pin: retain the bank/burst state through FPGA reset.
      configured=0; init_refs=0;
    end else begin
      if (configured) assert(cycle-last_ref < 394) else $fatal(1,"Refresh deadline");
      if (cke && !cs_n) begin
        assert(ba==0) else $fatal(1,"Unexpected bank");
        if (cmd != 3'b111) begin
          assert(cycle-last_ref >= 4) else $fatal(1,"tRFC");
          assert(cycle-last_mode >= 2) else $fatal(1,"tMRD");
        end
        case (cmd)
          3'b010: begin
            if(configured) assert(!reading && !writing) else $fatal(1,"Unterminated burst");
            assert(cycle-last_write >= 2) else $fatal(1,"tDPL");
            assert(cycle-last_active >= 3) else $fatal(1,"tRAS");
            assert(addr[10]) else $fatal(1,"Expected precharge-all");
            active=0; reading=0; writing=0; driving<=#6000 0; last_pre=cycle;
          end
          3'b001: begin
            assert(!active && cycle-last_pre >= 2) else $fatal(1,"Refresh tRP");
            last_ref=cycle; init_refs++; refreshes++;
          end
          3'b000: begin
            assert(init_refs>=8 && addr==13'h037) else $fatal(1,"Initialization/mode");
            configured=1; last_mode=cycle;
          end
          3'b011: begin
            assert(configured && !active && cycle-last_pre>=2) else $fatal(1,"Activate");
            row=int'(addr); active=1; last_active=cycle;
          end
          3'b100,3'b101: begin
            assert(active && cycle-last_active>=2 && !addr[10]) else $fatal(1,"tRCD/AP");
            col=int'(addr[8:0]); beats=0;
            assert(col==0 || col==256) else $fatal(1,"Burst alignment");
            if (cmd==3'b100) begin writing=1; writes++; end
            else begin reading=1; latency=4; reads++; end
          end
          3'b110: begin
            assert(beats==256) else $fatal(1,"Burst length %0d",beats);
            reading=0; writing=0; driving<=#6000 0;
          end
          3'b111: begin end
          default: $fatal(1,"Unexpected command");
        endcase
        if (writing) begin
          if(dqm==0) begin storage[row*512+col]=dq; last_write=cycle; end
          col=(col+1)%512; beats++;
        end
        if (reading) begin
          if (latency>0) latency--;
          if (latency==0) begin
            data_out<=#6000 storage[row*512+col]; driving<=#6000 1;
            col=(col+1)%512; beats++;
          end
        end
      end
    end
  end
endmodule

module video_tb #(parameter integer CORE_HALF_PS=23280);
  reg clock=0, core_clock=0, reset=1;
  reg read_clock=0, forwarded_clock=0;
  always #9921 clock=~clock;
  always @(clock) begin
    read_clock<=#3000 clock;
    forwarded_clock<=#3000 clock;
  end
  always #(CORE_HALF_PS) core_clock=~core_clock;
  reg [1:0] phase=0;
  reg [8:0] dot=0, line=261;
  reg [7:0] source_frame=0;
  wire valid = phase==3 && dot>=1 && dot<=256 && line<240;
  wire frame_start=valid && dot==1 && line==0;
  wire frame_end=valid && dot==256 && line==239;
  wire [7:0] x=8'(dot-1), y=line[7:0];
  // A frame-coded spatial pattern detects stale rows, pixel shifts and tearing.
  wire [5:0] color=6'(int'(x)+3*int'(y)+int'(source_frame));
  wire [2:0] emphasis=x[7:5]^y[6:4];
  reg diagnostic=0;
  wire [4:0] r,b;
  wire [5:0] g;
  wire hs,vs,ready,available,fault;
  wire [12:0] addr;
  wire [1:0] ba,dqm;
  wire cke,cs_n,ras_n,cas_n,we_n;
  wire [15:0] dq;
  ax4010_video dut (
    .clock(clock),.read_clock(read_clock),.reset(reset),.core_clock(core_clock),.core_reset(reset),
    .pixel_valid(valid),.pixel_frame_start(frame_start),.pixel_frame_end(frame_end),
    .pixel_x(x),.pixel_y(y),.pixel_color(color),.pixel_emphasis(emphasis),
    .diagnostic_mode(diagnostic),.vga_r(r),.vga_g(g),.vga_b(b),.vga_hs(hs),.vga_vs(vs),
    .memory_ready(ready),.frame_available(available),.video_fault(fault),
    .sdram_addr(addr),.sdram_ba(ba),.sdram_cke(cke),.sdram_cs_n(cs_n),
    .sdram_ras_n(ras_n),.sdram_cas_n(cas_n),.sdram_we_n(we_n),.sdram_dqm(dqm),.sdram_dq(dq)
  );
  sdram_model ram(forwarded_clock,reset,cke,cs_n,ras_n,cas_n,we_n,addr,ba,dqm,dq);
  always @(posedge core_clock) begin
    if (reset) begin phase<=0; dot<=0; line<=261; source_frame<=0; end
    else begin
      phase<=phase+1'b1;
      if (phase==3) begin
        if (dot==340 || (line==261 && source_frame[0] && dot==339)) begin
          dot<=0;
          if (line==261) begin line<=0; source_frame<=source_frame+1'b1; end
          else line<=line+1'b1;
        end else dot<=dot+1'b1;
      end
    end
  end

  // Reference frames are recorded from the actual input acceptance boundary,
  // independent of SDRAM/cache addresses and the DUT's palette conversion.
  reg [8:0] expected [0:1][0:61439];
  integer capture_number=0, shown_number=0;
  reg capture_page=0;
  reg previous_page=1;
  integer checked_pixels=0, checked_frames=0, swaps=0;
  integer picture_pixels=0, vertical_bar_pixels=0;
  integer first_source_row_pixels=0, last_source_row_pixels=0;
  reg [15:0] previous_pixel_rgb, doubled_row_rgb [0:511];
  integer palette_table [0:63];
  reg [8:0] palette_input;
  wire [15:0] palette_output;
  ax4010_palette palette_check(palette_input,palette_output);
  function automatic [15:0] to_rgb(input [8:0] p);
    integer rr,gg,bb;
    begin
      rr=(palette_table[p[5:0]]>>16)&255;
      gg=(palette_table[p[5:0]]>>8)&255;
      bb=palette_table[p[5:0]]&255;
      if(p[6]) begin gg=gg*3/4; bb=bb*3/4; end
      if(p[7]) begin rr=rr*3/4; bb=bb*3/4; end
      if(p[8]) begin rr=rr*3/4; gg=gg*3/4; end
      to_rgb={5'(rr>>3),6'(gg>>2),5'(bb>>3)};
    end
  endfunction
  reg expected_pattern;
  integer capture_pixels=0;
  always @(posedge core_clock) if(!reset && dut.capture_pixel) begin
    if(frame_start) begin
      capture_page=dut.write_page; capture_number++; capture_pixels=0;
      expected_pattern=diagnostic;
    end
    assert(capture_pixels==int'(y)*256+int'(x)) else $fatal(1,"Partial capture");
    if(expected_pattern)
      expected[capture_page][capture_pixels]={3'b0,
        ((x==0 || x==255 || y==8 || y==231) ? 6'h30 : {y[7:6],x[7:4]})};
    else expected[capture_page][capture_pixels]={emphasis,color};
    capture_pixels++;
    if(frame_end) assert(capture_pixels==61440) else $fatal(1,"Incomplete frame");
  end
  always @(posedge clock) begin : check_outputs
    integer hh,vv,source_x,source_y;
    reg tick,shown,page,in_picture,pattern;
    reg [15:0] expected_rgb;
    hh=int'(dut.h); vv=int'(dut.v); tick=dut.pixel_tick;
    shown=available; page=dut.display_page; pattern=dut.direct_pattern;
    // Center a 2x 256x224 crop in the unchanged 640x480 VGA raster.
    // Derive the source coordinates independently of the DUT's cache addresses.
    in_picture=hh>=64 && hh<576 && vv>=16 && vv<464;
    source_x=(hh-64)/2;
    source_y=(vv-16)/2+8;
    if(!reset) begin
      if(page!=previous_page) begin
        assert(hh==1 && vv==480 && !tick) else $fatal(1,"Page switch outside vblank");
        previous_page=page; swaps++; shown_number=capture_number;
      end
      if(tick) begin
        if(hh==0 && vv==0) begin
          picture_pixels=0; vertical_bar_pixels=0;
          first_source_row_pixels=0; last_source_row_pixels=0;
        end
        expected_rgb=0;
        if(in_picture) begin
          if(pattern)
            expected_rgb=to_rgb({3'b0,((hh==64 || hh==575 || vv==16 || vv==463) ?
              6'h30 : {2'(vv>>7),4'((hh-64)>>5)})});
          else if(shown)
            expected_rgb=to_rgb(expected[page][source_y*256+source_x]);
        end
        #1;
        assert(hs==!(hh>=656 && hh<752)) else $fatal(1,"HS timing");
        assert(vs==!(vv>=490 && vv<492)) else $fatal(1,"VS timing");
        assert({r,g,b}==expected_rgb) else
          $fatal(1,"RGB mismatch x=%0d y=%0d actual=%h expected=%h",hh,vv,{r,g,b},expected_rgb);
        assert(!fault) else $fatal(1,"Video fault");
        if(hh<640 && (vv<16 || (vv>=464 && vv<480))) vertical_bar_pixels++;
        if((shown || pattern) && in_picture) begin
          checked_pixels++; picture_pixels++;
          if(shown && !pattern) begin
            if(source_y==8) first_source_row_pixels++;
            if(source_y==231) last_source_row_pixels++;
            if((hh-64)%2==1)
              assert({r,g,b}==previous_pixel_rgb) else $fatal(1,"Horizontal 2x replication");
            if((vv-16)%2==0) doubled_row_rgb[hh-64]={r,g,b};
            else assert({r,g,b}==doubled_row_rgb[hh-64]) else $fatal(1,"Vertical 2x replication");
            previous_pixel_rgb={r,g,b};
          end
        end
        if(shown && hh==799 && vv==479) begin
          assert(picture_pixels==512*448) else $fatal(1,"Incomplete 512x448 viewport");
          assert(vertical_bar_pixels==640*32) else $fatal(1,"Incomplete top/bottom black bars");
          if(!pattern) begin
            assert(first_source_row_pixels==512*2) else $fatal(1,"Missing first cropped source row 8");
            assert(last_source_row_pixels==512*2) else $fatal(1,"Missing last cropped source row 231");
          end
          checked_frames++;
          $display("frame %0d checked, swaps=%0d, pixels=%0d",checked_frames,swaps,checked_pixels);
        end
      end
    end
  end
  initial begin
    $readmemh("fpga/boards/alinx-ax4010/tests/palette.hex",palette_table);
    for(int p=0;p<512;p++) begin
      palette_input=9'(p); #1;
      assert(palette_output==to_rgb(9'(p))) else $fatal(1,"Palette/emphasis %0d",p);
    end
    #200000 reset=0;
    wait(checked_frames==3);
    diagnostic=1;
    wait(checked_frames==6);
    diagnostic=0;
    // Reset during active output must discard old SDRAM content and recapture.
    wait(dut.memory.state==11 && dut.memory.beat==100);
    #1234 reset=1;
    #200000 reset=0;
    previous_page=1;
    wait(checked_frames==9);
    assert(swaps>=5 && ram.reads>1000 && ram.writes>1000);
    $display("PASS: %0d frames, %0d RGB pixels, %0d page swaps, %0d refreshes",
      checked_frames,checked_pixels,swaps,ram.refreshes);
    $finish;
  end
  initial begin #300000000000; $fatal(1,"Timeout"); end
endmodule
