`timescale 1ns/1ps

// Exercise the actual board memory bridge and generated CPU/PPU, rather than
// substituting the simulator's asynchronous host-side cartridge memories.
module boot_tb;
  reg clock=0, reset=1;
  always #23.28 clock=~clock;
  wire [15:0] cpu_address, pc;
  wire [13:0] ppu_address;
  wire [7:0] cpu_data, cpu_mask, ppu_data, ppu_write_data;
  wire ppu_write, jammed, pixel_valid, frame_start, frame_end;
  wire [7:0] x,y;
  wire [5:0] color;
  wire [2:0] emphasis;
  famisoc_boot_memory memory (
    .clock(clock),.reset(reset),.cpu_address(cpu_address),
    .cpu_read_data(cpu_data),.cpu_read_mask(cpu_mask),
    .ppu_address(ppu_address),.ppu_write(ppu_write),
    .ppu_write_data(ppu_write_data),.ppu_read_data(ppu_data)
  );
  FamiConsole console (
    .io_cartridgeIrq(1'b0),
    .io_power_nesMode(1'b0), .io_power_softReset(1'b0),
    .io_power_putFirst(1'b0), .io_power_dmcReload(1'b0),
    .io_power_aneMask(8'hee), .io_power_lxaMask(8'hee),
    .io_power_ppuFlags(8'd0), .io_power_dotOffset(2'd0), .io_power_lateStrobe(1'b0),
    .io_power_loadRam(1'b0), .io_power_loadOam(1'b0), .io_power_loadPalette(1'b0),
    .io_power_address(11'd0), .io_power_data(8'd0),
    .clock(clock),.reset(reset),
    .io_cartridge_address(cpu_address),.io_cartridge_readData(cpu_data),
    .io_cartridge_readMask(cpu_mask),
    .io_controllers_readData(8'h00),.io_controllers_readMask(8'h1f),
    .io_ppuMemory_address(ppu_address),.io_ppuMemory_write(ppu_write),
    .io_ppuMemory_writeData(ppu_write_data),.io_ppuMemory_readData(ppu_data),
    .io_cpuDebug_pc(pc),.io_cpuDebug_jammed(jammed),
    .io_pixel_valid(pixel_valid),.io_pixel_frameStart(frame_start),
    .io_pixel_frameEnd(frame_end),.io_pixel_x(x),.io_pixel_y(y),
    .io_pixel_color(color),.io_pixel_emphasis(emphasis)
  );

  reg [7:0] prg_reference [0:16383], chr_reference [0:8191];
  reg probe_reset=0, probe_write=0;
  reg [15:0] probe_cpu_address=0;
  reg [13:0] probe_ppu_address=0;
  reg [7:0] probe_write_data=0;
  wire [7:0] probe_cpu_data,probe_cpu_mask,probe_ppu_data;
  famisoc_boot_memory probe (
    .clock(clock),.reset(probe_reset),.cpu_address(probe_cpu_address),
    .cpu_read_data(probe_cpu_data),.cpu_read_mask(probe_cpu_mask),
    .ppu_address(probe_ppu_address),.ppu_write(probe_write),
    .ppu_write_data(probe_write_data),.ppu_read_data(probe_ppu_data)
  );

  task automatic ppu_access(input [13:0] address, input wr,
                            input [7:0] value, input [7:0] expected);
    @(negedge clock); #1;
    probe_ppu_address=address; probe_write=wr; probe_write_data=value;
    @(posedge clock); #1;
    @(negedge clock); #1;
    assert(probe_ppu_data==expected) else
      $fatal(1,"PPU bridge address=%h actual=%h expected=%h",address,probe_ppu_data,expected);
    probe_write=0;
  endtask

  function automatic [7:0] expected_tile(input integer tx,ty);
    string text;
    case(ty)
      3: text="FAMISOC";
      7: text="> SYSTEM SETTINGS";
      9: text="  BOOT FROM SD CARD";
      11: text="  ABOUT";
      default: text="";
    endcase
    expected_tile=(tx>=2 && tx<2+text.len()) ? text[tx-2] : 8'd0;
  endfunction

  integer frame_number=0, frame_pixels=0, checked_frames=0, checked_pixels=0;
  always @(posedge clock) begin : check_boot
    reg [7:0] tile, pattern;
    reg [5:0] expected_color;
    if(reset) begin frame_number=0; frame_pixels=0; end
    else begin
      assert(!jammed) else $fatal(1,"Boot CPU jammed at %h",pc);
      if(pixel_valid) begin
        if(frame_start) frame_pixels=0;
        assert(frame_pixels==int'(y)*256+int'(x)) else $fatal(1,"PPU pixel order");
        frame_pixels++;
        if(frame_number>=20) begin
          tile=expected_tile(int'(x)/8,int'(y)/8);
          pattern=chr_reference[int'(tile)*16+int'(y)%8];
          expected_color=pattern[7-(int'(x)%8)] ? 6'h30 : 6'h0f;
          assert(color==expected_color && emphasis==0) else
            $fatal(1,"Boot pixel frame=%0d x=%0d y=%0d got=%h expected=%h pc=%h",
                   frame_number,x,y,{emphasis,color},expected_color,pc);
          checked_pixels++;
        end
        if(frame_end) begin
          assert(frame_pixels==61440) else $fatal(1,"Incomplete boot frame");
          if(frame_number>=20) checked_frames++;
          frame_number++;
          if(frame_number%5==0) $display("Boot frame %0d, pc=%h",frame_number,pc);
        end
      end
    end
  end

  initial begin
    $readmemh("../../../generated/bootrom/boot.prg.hex",prg_reference);
    $readmemh("../../../generated/bootrom/boot.chr.hex",chr_reference);
    // Check every CPU address, including NROM mirroring and unmapped read masks.
    for(int a=0;a<65536;a++) begin
      @(posedge clock); #1; probe_cpu_address=16'(a);
      @(negedge clock); #1;
      assert(probe_cpu_mask==(a>=32768 ? 8'hff : 8'h00)) else $fatal(1,"PRG decode %h",a);
      if(a>=32768) assert(probe_cpu_data==prg_reference[a%16384]) else $fatal(1,"PRG byte %h",a);
    end
    for(int a=0;a<8192;a++) ppu_access(14'(a),0,0,chr_reference[a]);
    // CHR is read-only, and the two horizontally mirrored CIRAM banks differ.
    ppu_access(14'h0410,1,8'hff,chr_reference[13'h0410]);
    for(int a=0;a<1024;a++) begin
      ppu_access(14'(16'h2000+a),1,8'(a),8'(a));
      ppu_access(14'(16'h2800+a),1,~8'(a),~8'(a));
    end
    for(int a=0;a<1024;a++) begin
      ppu_access(14'(16'h2400+a),0,0,8'(a));
      ppu_access(14'(16'h2c00+a),0,0,~8'(a));
      ppu_access(14'(16'h3000+a),0,0,8'(a));
    end
    probe_reset=1;
    ppu_access(14'h2000,1,8'hff,8'h00);
    probe_reset=0;
    // Palette writes must not corrupt the corresponding CIRAM address.
    ppu_access(14'h3f00,1,8'h12,~8'h00);
    ppu_access(14'h2b00,0,0,~8'h00);
    $display("PASS: all PRG/CHR bytes, mirroring, CHR/palette/reset write protection");
    @(negedge clock); reset=0;
    wait(checked_frames==4);
    // Warm reset keeps CIRAM contents; the firmware must initialize and boot again.
    @(negedge clock); reset=1;
    repeat(8) @(posedge clock);
    @(negedge clock); reset=0;
    wait(checked_frames==8);
    assert(checked_pixels==8*61440) else $fatal(1,"Missing boot pixel checks");
    $display("PASS: FPGA boot and reset, %0d frames / %0d menu pixels",checked_frames,checked_pixels);
    $finish;
  end
  initial begin #1200000000; $fatal(1,"Boot timeout pc=%h frames=%0d",pc,frame_number); end
endmodule
