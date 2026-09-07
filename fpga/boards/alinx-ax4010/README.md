# ALINX AX4010

Board target: Cyclone IV E `EP4CE10F17C8N`, with a 50 MHz oscillator on
`PIN_E1`. The committed pin assignments are taken from the AX4010 user manual.

## FamiSoC APU build

The board project adds the Cyclone IV `ALTPLL`, converts the 50 MHz board clock
to the exact rational NTSC master clock (50 MHz x 189 / 440 =
21.477272727... MHz), synchronizes reset after PLL lock, and instantiates the
Chisel-generated `NtscTiming` and complete `ApuAudio` path: APU channels,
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

The default boot sequence configures Pulse 1 for an approximately 440 Hz test
tone. LED0 indicates PLL lock, LED1 indicates released core reset, and LED2/LED3
count Pulse 1 cycles at visible rates. Holding KEY1 selects a dynamic diagnostic
bus pattern so synthesis retains all APU channel logic; press RESET after
releasing KEY1 to restore the test tone.

The current top-level keeps `mixed`, `pcmValid`, and `pcm` live for synthesis
and resource/timing validation, but does not yet route PCM to a physical audio
pin. The fitted EP4CE10 implementation uses 3038 logic elements (29%), 167936
memory bits (40%), 20 of 46 9-bit multiplier elements, and one PLL.
