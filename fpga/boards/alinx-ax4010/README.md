# ALINX AX4010

Board target: Cyclone IV E `EP4CE10F17C8N`, with a 50 MHz oscillator on
`PIN_E1`. The committed pin assignments are taken from the AX4010 user manual.

## FamiSoC CPU/APU/PPU build

The board project adds the Cyclone IV `ALTPLL`, converts the 50 MHz board clock
to the exact rational NTSC master clock (50 MHz x 189 / 440 =
21.477272727... MHz), synchronizes reset after PLL lock, and instantiates the
Chisel-generated complete `FamiConsole`: 2A03 CPU, ALU, OAM DMA, CPU RAM/bus,
PPU registers, NMI, background/sprite rendering pipelines, APU channels,
nonlinear mixer, CIC/FIR resampler, DC blocker, and 48 kHz signed PCM output.
The AX4010-specific `ax4010_fir_rom.v` preserves the generated memory interface
while giving Quartus a synchronous template that maps the FIR coefficients into
M9K block RAM instead of logic cells.

Generate RTL from the repository root, then compile:

```powershell
mise run generate
Set-Location fpga/boards/alinx-ax4010
quartus_sh --flow compile famisoc_ax4010
quartus_pgm -c "USB-Blaster [USB-0]" -m JTAG `
  -o "p;output_files/famisoc_ax4010.sof"
```

## VGA output

Connect the board's VGA connector to a VGA display. The raster is 640x480 at
60 Hz: 25.2 MHz pixel rate, 800 pixels per line, 525 lines per frame, negative
HSYNC (656-751) and VSYNC (490-491). The PPU's 256x240 pixels are doubled in
both directions to 512x480, centered with 64 black pixels on either side.
RGB565 conversion uses the same 64-color palette and emphasis attenuation as
`native/src/core.zig`; emphasis is preserved for each pixel.

Until the first complete PPU frame is available, VGA displays a palette grid
with a white border instead of an ambiguous black screen. Hold **KEY1** to show
that grid directly from the VGA timing domain at any time; release it to return
to PPU output. This direct path verifies the clock, sync, pins and palette even
when the FIFO/SDRAM framebuffer has not started. The normal PPU image continues
to pass through the FIFO, SDRAM, scanline caches and palette conversion.

The cartridge, controller and external PPU-memory buses are still unpopulated:
the CPU follows its open-bus reset vector and PPU memory reads zero. Therefore
normal mode currently displays the PPU's uniform backdrop, not a game. SDRAM
in this change is a display framebuffer, not CPU/PPU cartridge memory. PCM is
still internal; the VGA work does not add an audio output.

LED signal meanings (logical assertion):

| Signal | Meaning |
| --- | --- |
| LED0 | Both core and video PLLs locked |
| LED1 | SDRAM initialized and a complete frame published |
| LED2 | Core heartbeat |
| LED3 | Sticky FIFO/cache fault; while KEY1 is held, also core debug activity |

Release KEY1 before interpreting LED3 as a fault indicator. Reset clears faults
and discards the cached frame. RGB remains black until a fresh frame is ready.

## Framebuffer and clocks

- The NTSC core retains its exact 21.477272727 MHz clock. A second PLL produces
  50.4 MHz for SDRAM/video; a clock enable advances the VGA raster every two
  cycles. Its second output samples SDRAM reads with a +3 ns phase offset.
- A 1024x9 vendor `dcfifo` carries `{emphasis,color}` between clock domains.
  Capture requests use a two-stage synchronizer; requests are accepted only at
  `frameStart`. No arbitrary multi-bit pixel bus crosses a clock domain directly.
- The two SDRAM pages begin at word addresses `0x00000` and `0x10000`. Each stores
  61,440 pixels as 16-bit words with seven unused upper bits (120 KiB per frame).
  Only complete pages are published, during VGA vertical blanking. A busy
  producer skips entire source frames; a slower producer repeats the last frame.
- The SDRAM controller uses closed rows, sequential 256-word bursts, CAS 3,
  a power-up delay over 200 us, eight initialization refreshes, and periodic
  refresh with room for the longest in-flight burst before the 7.8125 us limit.
  DQM masks writes during FPGA reset/reinitialization because SDRAM has no reset pin.
- Two 256x9 M9K scanline caches supply horizontal/vertical pixel duplication.
  The next source line is prefetched while the second copy of the current line
  is scanning. A missing cache line is blacked out and latches LED3.
- SDRAM data uses I/O registers. The forwarded clock comes from an inverted
  DDR output. Input/output delays include the SDRAM access/setup/hold limits
  and PCB allowances; the read phase clock stays related in static timing.

VGA and SDRAM pins in `ax4010_video_pins.qsf` follow ALINX's reference projects:
[VGA pin assignments](https://github.com/alinxalinx/AX4010/blob/master/SRC/12_1_vga_test/vga_test.qsf)
and [SDRAM pin assignments](https://github.com/alinxalinx/AX4010/blob/master/SRC/13_sdram_test/sdram_test.qsf).
The memory timing reference is the board vendor's
[H57V2562GTR datasheet](https://github.com/alinxalinx/AX4010/blob/master/DATASHEET/SDRAM/H57V2562GTR%20Series_(Rev0.1).pdf),
pages 4, 11 and 12. F16 is explicitly released from its nCEO function for SDRAM CKE.

## Verification

Quartus Prime Lite 25.1 fits the VGA build in 6,267 / 10,320 logic elements
(61%), 200,192 / 423,936 memory bits (47%), 20 multiplier elements and two PLLs.
All three timing corners pass; worst setup slack is 1.648 ns and worst hold
slack is 0.151 ns. Setup/hold requirements are fully constrained, including
the SDRAM interface. The second PLL is fed through a non-dedicated clock path;
Quartus reports reduced jitter compensation for that PLL.

On Linux with Verilator and a C++ compiler, from the repository root:

```sh
mise run fpga:ax4010:test
```

On Windows with the same tools installed in WSL:

```powershell
mise run fpga:ax4010:test
```

The testbench checks all 512 palette/emphasis combinations and every output
pixel, border/blanking, sync width, whole-frame publication, FIFO overflow/
underflow, SDRAM initialization/refresh/burst timing, and reset in the middle
of an SDRAM write while the memory retains its state. Three source clock rates
exercise nominal NTSC and producers faster/slower than VGA. The SDRAM model
includes 3 ns forwarded-clock delay and 6 ns data access; the FIFO model is
functional, while Quartus supplies the physical CDC implementation. Test logs
are written to `build/ax4010/`. Simulation does not replace a display check on
the physical board.
