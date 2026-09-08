# ALINX AX4010

Board target: Cyclone IV E `EP4CE10F17C8N`, with a 50 MHz oscillator on
`PIN_E1`. The committed pin assignments are taken from the AX4010 user manual.

## FamiSoC CPU/APU build

The board project adds the Cyclone IV `ALTPLL`, converts the 50 MHz board clock
to the exact rational NTSC master clock (50 MHz x 189 / 440 =
21.477272727... MHz), synchronizes reset after PLL lock, and instantiates the
Chisel-generated complete `FamiSoC`: 2A03 CPU, ALU, OAM DMA, CPU RAM/bus,
APU channels,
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

With no cartridge or PPU attached, the CPU follows its open-bus reset vector and
the board is a synthesis/clock smoke target rather than a playable console.
LED0 indicates PLL lock, LED1 released core reset, and LED2 is a heartbeat.
Holding KEY1 folds CPU/APU debug activity onto LED3 so synthesis retains the full logic.

The current top-level keeps CPU state, DMA state, `mixed`, `pcmValid`, and `pcm`
live for synthesis and resource/timing validation, but does not yet route PCM
to a physical audio pin. Resource figures must be read from the new Quartus fit
report. Quartus Prime Lite 25.1 fits the complete CPU/APU build in 4562 logic
elements (44%), 184320 memory bits (43%), 20 of 46 multiplier elements, and one
PLL. After the instruction-test CPU fixes, the slow 85 °C timing model has
6.911 ns setup and 0.445 ns hold slack.
