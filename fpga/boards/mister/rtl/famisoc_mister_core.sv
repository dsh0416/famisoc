// Fixed NROM-128 console. The HPS and vendor PLL live in emu.
module famisoc_mister_core (
  input  wire        master_clock, reset, soft_reset, nes_mode,
  input  wire [31:0] joystick_0, joystick_1,
  output wire [23:0] rgb,
  output wire        hs, vs, de, ce_pixel,
  output reg  [15:0] pcm
);
  wire [15:0] cartridge_address, controller_address;
  wire [13:0] ppu_address;
  wire [7:0] cartridge_data, cartridge_mask, ppu_read_data, ppu_write_data;
  wire [7:0] controller_data, controller_mask, controller_write_data;
  wire controller_read, controller_read_start, controller_write, controller_write_start;
  wire cpu_enable, put_cycle, ppu_enable, ppu_write, pcm_valid;
  wire [8:0] dot, scanline;
  wire [5:0] color;
  wire [2:0] emphasis;
  wire [15:0] sample;

  wire cpu_reset = reset | soft_reset;
  wire ppu_reset = reset | (nes_mode & soft_reset);
  FamiConsole console (
    .clock(master_clock), .reset(cpu_reset),
    .io_cartridgeIrq(1'b0),
    .io_power_nesMode(nes_mode), .io_power_softReset(soft_reset & ~reset),
    .io_power_putFirst(1'b0), .io_power_dmcReload(1'b0),
    .io_power_aneMask(8'hee), .io_power_lxaMask(8'hee),
    .io_power_ppuFlags(8'd0), .io_power_dotOffset(2'd0), .io_power_lateStrobe(1'b0),
    .io_power_loadRam(1'b0), .io_power_loadOam(1'b0), .io_power_loadPalette(1'b0),
    .io_power_address(11'd0), .io_power_data(8'd0),
    .io_cartridge_address(cartridge_address),
    .io_cartridge_readData(cartridge_data), .io_cartridge_readMask(cartridge_mask),
    .io_controllers_address(controller_address), .io_controllers_read(controller_read),
    .io_controllers_readStart(controller_read_start), .io_controllers_writeStart(controller_write_start),
    .io_controllers_write(controller_write), .io_controllers_writeData(controller_write_data),
    .io_controllers_readData(controller_data), .io_controllers_readMask(controller_mask),
    .io_ppuMemory_address(ppu_address), .io_ppuMemory_readData(ppu_read_data),
    .io_ppuMemory_write(ppu_write), .io_ppuMemory_writeData(ppu_write_data),
    .io_cpuEnable(cpu_enable), .io_putCycle(put_cycle), .io_ppuEnable(ppu_enable),
    .io_ppuDebug_dot(dot), .io_ppuDebug_scanline(scanline),
    .io_pixel_color(color), .io_pixel_emphasis(emphasis),
    .io_pcmValid(pcm_valid), .io_pcm(sample)
  );

  famisoc_boot_memory cartridge (
    .clock(master_clock), .reset(reset),
    .cpu_address(cartridge_address), .cpu_read_data(cartridge_data), .cpu_read_mask(cartridge_mask),
    .ppu_address(ppu_address), .ppu_write(ppu_write),
    .ppu_write_data(ppu_write_data), .ppu_read_data(ppu_read_data)
  );

  // hps_io bits 0..3 are Right, Left, Down, Up; the OSD maps bits 4..7.
  function automatic [7:0] nes_buttons(input [31:0] joy);
    nes_buttons = {joy[0], joy[1], joy[2], joy[3], joy[7:4]};
  endfunction
  ControllerPorts controllers (
    .clock(master_clock), .reset(cpu_reset), .io_nesMode(nes_mode), .io_cpuEnable(cpu_enable), .io_putCycle(put_cycle),
    .io_buttons_0(nes_buttons(joystick_0)), .io_buttons_1(nes_buttons(joystick_1)),
    .io_bus_address(controller_address), .io_bus_read(controller_read),
    .io_bus_readStart(controller_read_start), .io_bus_writeStart(controller_write_start),
    .io_bus_write(controller_write), .io_bus_writeData(controller_write_data),
    .io_bus_readData(controller_data), .io_bus_readMask(controller_mask)
  );

  famisoc_video video (
    .clock(master_clock), .reset(ppu_reset), .ppu_enable(ppu_enable),
    .dot(dot), .scanline(scanline), .pixel({emphasis, color}),
    .ce_pixel(ce_pixel), .hsync(hs), .vsync(vs), .de(de), .rgb(rgb)
  );
  always @(posedge master_clock) begin
    if (cpu_reset) pcm <= 16'd0;
    else if (pcm_valid) pcm <= sample;
  end
endmodule
