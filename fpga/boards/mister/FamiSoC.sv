// SPDX-License-Identifier: GPL-2.0-or-later
// MiSTer framework interface, based on MiSTer-devel/Template_MiSTer.
module emu (
  `include "sys/emu_ports.vh"
);
  `include "build_id.v"
  localparam CONF_STR = {
    "FamiSoC;;",
    "R[0],Reset;",
    "O[1],Console,Famicom,NES-001;",
    "J1,A,B,Select,Start;",
    "jn,A,B,Select,Start;",
    "V,v", `BUILD_DATE
  };

  wire master_clock, pll_locked;
  pll pll (.refclk(CLK_50M), .outclk_0(master_clock), .locked(pll_locked));

  wire [127:0] status;
  wire [1:0] buttons;
  wire [31:0] joystick_0, joystick_1;
  // The extension bus can override all HPS replies; no extension is installed.
  wire [35:0] ext_bus;
  wire [21:0] gamma_bus;
  assign ext_bus[32] = 1'b0;
  assign gamma_bus[21] = 1'b0;
  hps_io #(.CONF_STR(CONF_STR)) hps_io (
    .clk_sys(master_clock), .HPS_BUS(HPS_BUS),
    .EXT_BUS(ext_bus), .gamma_bus(gamma_bus),
    .status(status), .buttons(buttons),
    .joystick_0(joystick_0), .joystick_1(joystick_1),
    .new_vmode(1'b0), .video_rotated(1'b0),
    .status_set(1'b0), .status_menumask(16'd0), .info_req(1'b0),
    .sd_rd(1'b0), .sd_wr(1'b0), .ioctl_upload_req(1'b0), .ioctl_wait(1'b0)
  );

  wire reset_request = RESET | !pll_locked;
  reg [2:0] reset_pipe = 3'b111;
  always @(posedge master_clock or posedge reset_request) begin
    if (reset_request) reset_pipe <= 3'b111;
    else reset_pipe <= {reset_pipe[1:0], 1'b0};
  end

  famisoc_mister_core core (
    .master_clock(master_clock), .reset(reset_pipe[2]),
    .soft_reset(buttons[1] | status[0]), .nes_mode(status[1]),
    .joystick_0(joystick_0), .joystick_1(joystick_1),
    .rgb({VGA_R, VGA_G, VGA_B}), .hs(VGA_HS), .vs(VGA_VS),
    .de(VGA_DE), .ce_pixel(CE_PIXEL), .pcm(AUDIO_L)
  );
  assign CLK_VIDEO = master_clock;
  assign VIDEO_ARX = 13'd4;
  assign VIDEO_ARY = 13'd3;
  assign {VGA_SL, VGA_F1, VGA_SCALER, VGA_DISABLE} = '0;
  assign {HDMI_FREEZE, HDMI_BLACKOUT, HDMI_BOB_DEINT} = '0;
  assign AUDIO_R = AUDIO_L;
  assign AUDIO_S = 1'b1;
  assign AUDIO_MIX = 2'b00;

  assign {LED_USER, LED_DISK, LED_POWER, BUTTONS} = '0;
  assign USER_OUT = '1;
  assign ADC_BUS = 'z;
  assign {UART_RTS, UART_TXD, UART_DTR} = '0;
  assign {SD_SCK, SD_MOSI, SD_CS} = 'z;
  assign {SDRAM_DQ, SDRAM_A, SDRAM_BA, SDRAM_CLK, SDRAM_CKE, SDRAM_DQML,
          SDRAM_DQMH, SDRAM_nWE, SDRAM_nCAS, SDRAM_nRAS, SDRAM_nCS} = 'z;
  assign {DDRAM_CLK, DDRAM_BURSTCNT, DDRAM_ADDR, DDRAM_DIN, DDRAM_BE, DDRAM_RD, DDRAM_WE} = '0;
endmodule
