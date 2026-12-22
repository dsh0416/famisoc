// The host runs the same PRG images through the native ABI.
// Record the CPU and raster immediately after the LDA $2002 data cycle.
module console_timing_tb;
  bit clock = 0, reset = 1, late, put_first, dmc_reload;
  wire cpu_enable, cart_read;
  wire [15:0] mixed;
  bit [1:0] offset;
  logic [7:0] prg [0:16383];
  wire [15:0] addr, pc;
  wire [8:0] line, dot;
  wire [7:0] a, x, y, sp, p, op;
  wire jammed;

  always #1 clock = ~clock;
  FamiConsole dut (
    .clock(clock), .reset(reset), .io_cartridgeIrq(1'b0),
    .io_power_nesMode(1'b0), .io_power_softReset(1'b0),
    .io_power_putFirst(put_first), .io_power_dmcReload(dmc_reload),
    .io_power_aneMask(8'hee), .io_power_lxaMask(8'hee),
    .io_power_ppuFlags(8'd0), .io_power_dotOffset(offset), .io_power_lateStrobe(late),
    .io_power_loadRam(1'b0), .io_power_loadOam(1'b0), .io_power_loadPalette(1'b0),
    .io_power_address(11'd0), .io_power_data(8'd0),
    .io_cpuEnable(cpu_enable), .io_mixed(mixed), .io_cartridge_read(cart_read),
    .io_cartridge_address(addr), .io_cartridge_readData(prg[addr[13:0]]),
    .io_cartridge_readMask(addr[15] ? 8'hff : 0), .io_ppuMemory_readData(8'd0),
    .io_controllers_readData(8'd0), .io_controllers_readMask(8'h1f),
    .io_cpuDebug_pc(pc), .io_cpuDebug_a(a), .io_cpuDebug_x(x), .io_cpuDebug_y(y),
    .io_cpuDebug_sp(sp), .io_cpuDebug_status(p), .io_cpuDebug_opcode(op),
    .io_cpuDebug_jammed(jammed), .io_ppuDebug_scanline(line), .io_ppuDebug_dot(dot)
  );

  initial begin
    for (int cycle = 27393; cycle <= 27395; ++cycle) begin
      $readmemh($sformatf("%0d.hex", cycle), prg);
      for (int i = 0; i < 6; ++i) begin
        reset = 1;
        offset = i[2:1];
        late = i[0];
        repeat (4) @(negedge clock);
        reset = 0;
        repeat (4 * (int'(offset) + 3 * (cycle + 1))) @(negedge clock);
        if (jammed || op != 8'had) $fatal(1, "Missed LDA at %h", pc);
        $display("READ %0d %0d %0d %h %h %0d %0d", cycle, offset, late, pc, {op,p,sp,y,x,a}, line, dot);
      end
    end
    // Capture the pre-edge mixer level seen by the sampler, and the CPU
    // cycle of the NMI vector read. These must survive DMA and dot folding.
    $readmemh("interrupt.hex", prg);
    for (int i = 0; i < 4; ++i) begin
      int last_mix, vector;
      last_mix = -1;
      vector = -1;
      reset = 1;
      put_first = i[0];
      dmc_reload = i[1];
      offset = 0;
      late = ^i[1:0];
      repeat (4) @(negedge clock);
      reset = 0;
      for (int cyc = 0; cyc < 87500; ++cyc) begin
        repeat (11) @(negedge clock);
        if (!cpu_enable || jammed) $fatal(1, "CPU stalled at %h", pc);
        if (cart_read && addr == 16'hfffa) begin
          if (vector != -1) $fatal(1, "Extra NMI");
          vector = cyc;
        end
        if (last_mix != int'(mixed)) begin
          $display("MIX %0d %0d %0d", i, cyc, mixed);
          last_mix = int'(mixed);
        end
        @(negedge clock);
      end
      if (vector == -1) $fatal(1, "Missing NMI");
      $display("NMI %0d %0d %h %h %0d %0d", i, vector, pc, {op,p,sp,y,x,a}, line, dot);
    end
    $finish;
  end
endmodule
