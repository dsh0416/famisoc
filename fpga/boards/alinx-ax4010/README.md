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
The generated `FirCoefficientRom.sv` stores the exact FIR coefficients in eight
banks with widths derived from their values, using 14 M9Ks. `MixerRom.sv` places
the TND table in two M9Ks and keeps the small pulse table in logic. Both embed
their initialization constants and are shared with simulation; there is no
board-specific FIR replacement or external audio ROM initialization file.

Generate RTL from the repository root, then compile:

```powershell
mise run generate
mise run bootrom:build
Set-Location fpga/boards/alinx-ax4010
quartus_sh --flow compile famisoc_ax4010
quartus_pgm -c "USB-Blaster [USB-0]" -m JTAG `
  -o "p;output_files/famisoc_ax4010.sof"
```

The SOF download is volatile. To retain the build across power cycles, convert
it for the board's EPCS16-compatible configuration flash and program/verify it:

```powershell
# Run from fpga/boards/alinx-ax4010 after the full compile above.
quartus_cpf -c -d EPCS16 -s EP4CE10 `
  output_files/famisoc_ax4010.sof output_files/famisoc_ax4010.jic
quartus_pgm -c "USB-Blaster [USB-0]" -m JTAG --initcfg `
  -o "ipv;output_files/famisoc_ax4010.jic"
```

Before replacing existing flash contents, they can be read back and checked
using the following commands. Use a fresh backup filename; examining the flash
loads a temporary serial flash loader into the FPGA and stops the current app.

```powershell
Copy-Item output_files/famisoc_ax4010.jic ../../../build/ax4010/flash-before-bootrom.jic
quartus_pgm -c "USB-Blaster [USB-0]" -m JTAG `
  -o "ei;../../../build/ax4010/flash-before-bootrom.jic;EPCS16"
quartus_pgm -c "USB-Blaster [USB-0]" -m JTAG `
  -o "iv;../../../build/ax4010/flash-before-bootrom.jic"
```

On 2026-09-27 the old flash was backed up and verified, the new JIC was
programmed and CRC-verified, and the user power-cycled the board. A subsequent
USB capture confirmed that the FAMISOC startup menu returned from flash,
without another JTAG download (`build/ax4010/capture/boot-menu-cold-start.png`).

## VGA output

Connect the board's VGA connector to a VGA display. The raster is 640x480 at
60 Hz: 25.2 MHz pixel rate, 800 pixels per line, 525 lines per frame, negative
HSYNC (656-751) and VSYNC (490-491). The PPU's 256x240 image is cropped by
eight source scanlines at the top and bottom, retaining rows 8-231 (256x224).
Each retained pixel becomes exactly 2x2 VGA pixels with no interpolation:
512x448 centered at x=64-575, y=16-463, with 64 black pixels on each side and
16 black lines above and below. The 640x480 output timing stays unchanged.
Integer scaling applies at the FPGA VGA output; an external VGA-to-HDMI
converter or capture application can still resample the resulting signal.
RGB565 conversion uses the same 64-color palette and emphasis attenuation as
`native/src/core.zig`; emphasis is preserved for each pixel.

Until the first complete PPU frame is available, VGA displays a palette grid
with a white border instead of an ambiguous black screen. Hold **KEY1** to show
that grid in the same 512x448 viewport directly from the VGA timing domain at
any time; release it to return
to PPU output. This direct path verifies the clock, sync, pins and palette even
when the FIFO/SDRAM framebuffer has not started. The normal PPU image continues
to pass through the FIFO, SDRAM, scanline caches and palette conversion.

The built-in NROM-128 Boot ROM runs on the 6502 and draws the startup menu
through the PPU. The [shared boot cartridge](../../common/famisoc_boot_memory.sv) connects PRG/CHR ROM and 2 KiB of
horizontally mirrored nametable RAM. The ROM generator deduplicates identical
1 KiB pages without changing any logical address: the current 16 KiB PRG and
8 KiB CHR each use 4 KiB of physical ROM. Falling-edge memory reads provide
data before the core's next rising-edge sample; these half-cycle paths remain
covered by static timing analysis.

Physical controllers are not connected yet; their button bits read released.
The Settings and SD boot menu entries are firmware placeholders. SDRAM remains
a display framebuffer, not CPU/PPU cartridge memory. PCM is still internal.

LED signal meanings (logical assertion):

| Signal | Meaning |
| --- | --- |
| LED0 | Both core and video PLLs locked |
| LED1 | SDRAM initialized and a complete frame published |
| LED2 | Core heartbeat |
| LED3 | Sticky FIFO/cache fault; while KEY1 is held, also core debug activity |

Release KEY1 before interpreting LED3 as a fault indicator. Reset clears faults
and discards the cached frame. The diagnostic grid appears until a fresh frame
is ready.

## Framebuffer and clocks

- The NTSC core retains its exact 21.477272727 MHz clock. A second PLL produces
  50.4 MHz for SDRAM/video; a clock enable advances the VGA raster every two
  cycles. Its second output samples SDRAM reads with a +3 ns phase offset.
- A 1024x9 vendor `dcfifo` carries `{emphasis,color}` between clock domains.
  Capture requests use a two-stage synchronizer; requests are accepted only at
  `frameStart`. No arbitrary multi-bit pixel bus crosses a clock domain directly.
- The two SDRAM pages begin at word addresses `0x00000` and `0x10000`. Each stores
  61,440 pixels as 16-bit words with seven unused upper bits (120 KiB per frame).
  Capture and prefetch retain all 240 source rows; cropping is applied only
  to the visible VGA viewport, preserving the complete-frame protocol.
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

Quartus Prime Lite 25.1 fits the Boot ROM and cropped VGA build with the banked
FIR ROM, synchronous mixer and grouped PPU open-bus decay counters in
8,328 / 10,320 logic elements (81%), 233,984 / 423,936 memory bits (55%),
35 / 46 M9Ks, 20 multiplier elements and two PLLs (2026-09-27 build).
This saves 958 logic elements and four M9Ks against the preceding build,
leaving 1,992 logic elements and 11 M9Ks for expansion.
All three timing corners pass; worst setup slack is 1.648 ns and worst hold
slack is 0.152 ns. Setup/hold requirements are fully constrained, including
the SDRAM interface. One PLL is fed through a non-dedicated clock path;
Quartus reports reduced jitter compensation for that PLL.

On Linux with Verilator and a C++ compiler, from the repository root:

```sh
mise run fpga:ax4010:test
mise run fpga:ax4010:boot-test
```

On Windows with the same tools installed in WSL:

```powershell
mise run fpga:ax4010:test
mise run fpga:ax4010:boot-test
```

The testbench checks all 512 palette/emphasis combinations and every output
pixel, 256x224 crop and 2x scaling, black margins/blanking, sync width,
whole-frame publication, FIFO overflow/
underflow, SDRAM initialization/refresh/burst timing, and reset in the middle
of an SDRAM write while the memory retains its state. Three source clock rates
exercise nominal NTSC and producers faster/slower than VGA. The SDRAM model
includes 3 ns forwarded-clock delay and 6 ns data access; the FIFO model is
functional, while Quartus supplies the physical CDC implementation. Test logs
are written to `build/ax4010/`. Simulation does not replace a display check on
the physical board.

The separate boot test connects the generated CPU/PPU to the actual board
memory bridge. It checks every PRG/CHR byte, ROM/nametable mirroring, write
protection, and 491,520 pixels across eight complete menu frames, including
a warm reset with retained RAM contents. Its task builds both firmware and RTL.

The 2026-09-27 USB capture check measured a 512x448 picture with black margins
on the preceding build, before these resource optimizations. The optimized
build has passed simulation and timing analysis but has not been programmed
or checked on the physical board. The captured picture was shifted upward by one
line; the RTL regression checks the intended y=16-463 placement independently
of the external conversion/capture chain.
