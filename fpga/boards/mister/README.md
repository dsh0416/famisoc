# FamiSoC on MiSTer

This DE10-Nano core boots the repository's NROM-128 firmware from FPGA block RAM. The menu is drawn by the FamiSoC CPU and PPU. The MiSTer OSD exposes console selection, reset and controller mapping. The core provides a native 256×240 NTSC raster and signed mono PCM on both audio channels. All cartridge and nametable storage is on chip. The Boot ROM's SD menu entry is a firmware placeholder.

## Build

Install Quartus Prime 17.0.2 Lite or Standard with Cyclone V device support, and put `quartus_sh` on PATH. From the repository root run:

```sh
mise run fpga:mister:build
```

The task generates the Chisel RTL and Boot ROM, then compiles `FamiSoC.qpf` with the board directory as its working directory. For the Quartus GUI, first run `mise run rtl:generate ::: bootrom:build`, then open the QPF in this directory. The project targets `5CSEBA6U23I7`. [MiSTer Quartus setup](https://mister-devel.github.io/MkDocs_MiSTer/developer/mistercompile/)

Copy `output_files/FamiSoC.rbf` into `/media/fat/_Console/` on the MiSTer SD card and select **FamiSoC**. The expected first screen has the heading **FAMISOC** and the **SYSTEM SETTINGS** item selected. On controller 1, Down moves the cursor and A activates the selected entry. Open the MiSTer OSD and select **Reset** to return to the initial menu.

## Board connections

- The core PLL derives the NTSC master clock (target 21.477273 MHz) from the 50 MHz input. The CPU and APU advance every twelfth master clock, and the PPU every fourth. PLL unlock and framework reset trigger a cold reset with synchronized release. The user button and OSD Reset issue a soft reset.
- The OSD **Console** setting selects Famicom (default) or NES-001. On soft reset, Famicom keeps the PPU running and NES-001 restarts the PPU warm-up interval. Consecutive reads of one controller port clock the Famicom pad on every read and the NES-001 pad once when the read signal is released.
- PRG and CHR reads use the falling clock edge so data is available by the following rising edge. The shared boot cartridge provides 2 KiB of horizontally mirrored nametable RAM. The timing constraints in `sys/sys_top.sdc` derive PLL clocks and cover the related rising/falling edges.
- A pixel enable accompanies RGB888, HS, VS and DE throughout the native raster. The PPU controls the odd-frame short line. A black raster keeps its own sync while the PPU is held in reset. MiSTer handles HDMI scaling.
- Both digital gamepads enter the existing `ControllerPorts` serial protocol on the CPU's get/put phase. Valid 48 kHz PCM samples are held between updates with `AUDIO_S` asserted. The Boot ROM menu is normally silent.

## Regression

```sh
mise run fpga:mister:test
```

The regression uses Verilator and a C++ compiler on Linux or WSL. It runs the same generated console, memories, video and input wiring as the FPGA project. It checks the RGB output of the firmware menu, controller interactions, the idle raster, the odd NTSC frame, PCM and warm reset. Build and simulation logs are written to `build/mister/`.

## Verified build

Quartus Prime Lite 17.0.2 Build 602 fitted the complete core and produced a 2,661,432-byte RBF. The build used 10,177 of 41,910 ALMs, 104 of 553 M10Ks, 39 of 112 DSP blocks and 3 of 6 PLLs. The Fitter reports a 21.477272 MHz console clock.

TimeQuest passed the four default multicorner models. A separate check across all eight available fast and slow models found worst setup and hold slack of +0.109 ns and +0.114 ns on constrained paths. The boot cartridge's 23.278 ns half-cycle paths retained at least +9.826 ns setup margin into memory and +8.264 ns on the data return. The framework constraints leave four external input ports and 49 output ports without I/O timing requirements. Physical DE10-Nano video, audio and controller operation still need a board test.

## Framework

`sys/` and the base Quartus settings come from [MiSTer-devel/Template_MiSTer at d6324f2](https://github.com/MiSTer-devel/Template_MiSTer/tree/d6324f239f43d3b357ddcd82326e10533e32af6e). See [LICENSE.framework](LICENSE.framework) and the notices in individual files. Board integration is in `FamiSoC.sv`, `rtl/` and `files.qip`. The [porting study](../../../docs/mister-port.md) describes the planned OSD cartridge loader and memory options.
