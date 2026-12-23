# FamiSoC 的 MiSTer 适配方案

MiSTer 适配使用独立的 DE10-Nano 板级目标。由 MiSTer 管理屏幕菜单（OSD）、文件、USB 手柄和 HDMI，由本仓库的 `FamiConsole` 执行游戏。首版以**裸 DE10-Nano 从 OSD 加载 NTSC NROM-128/256、输出画面和声音、支持双手柄**为验收目标。以下方案的调研基线为 FamiSoC 提交 `f1b75cc`、本地测试镜像及上游接口。

第一阶段已接入固定启动卡带，通过 Cyclone V 编译、时序分析和板级 RTL 仿真。构建入口、实测资源用量和待验证的实板项目见 [MiSTer DE10-Nano](../fpga/boards/mister/README.md)。

## 从哪里接入

MiSTer 的 Quartus 顶层是 `sys_top`。板级文件 `FamiSoC.sv` 实现 `module emu`，直接包含模板的 `sys/emu_ports.vh`，在其中实例化 `hps_io` 和生成的 `FamiConsole`。后者已有 CPU、DMA、APU、PPU，向外提供 CPU 卡带端口、PPU 内存端口、手柄总线、像素和 PCM。AX4010 的 VGA 扫描器、视频帧缓冲和引脚约束都属于原板。MiSTer 可直接消费 PPU 光栅，让框架完成缩放和 HDMI 输出。[FamiConsole](../src/main/scala/famisoc/FamiConsole.scala) · [AX4010 顶层](../fpga/boards/alinx-ax4010/ax4010_top.sv) · [官方模板与目录约定](https://github.com/MiSTer-devel/Template_MiSTer#source-structure) · [官方端口定义](https://github.com/MiSTer-devel/Template_MiSTer/blob/master/sys/emu_ports.vh)

| 接口 | 建议实现 | 验收重点 |
| --- | --- | --- |
| 时钟与复位 | 用 Cyclone V PLL 从 `CLK_50M` 生成目标 21.4772727 MHz。沿用主时钟内 CPU/APU 除 12、PPU 除 4 的使能。PLL 锁定后同步释放各域复位。 | 核对 PLL 实际频率、CPU 约 1.790 MHz、PPU 约 5.369 MHz，以及软复位后相位。 |
| 视频 | `CLK_VIDEO` 用主时钟，运行时用 `ppuEnable` 生成 `CE_PIXEL`。由 PPU 的 dot/scanline 生成正脉冲 HS、VS 和可见区 DE。将 6 位色号与 3 位 emphasis 转成 RGB888，初始显示比例可选 4∶3。 | 消隐区仍有像素使能。每帧有效区 256×240，正常扫描线 341 dots，每帧 262 线。渲染开启时保留奇帧预渲染行短一个 dot。RGB、DE 和同步信号同拍。 |
| 音频 | `pcmValid` 有效时锁存有符号 16 位 `pcm`，保持到下一样本，左右声道同值，`AUDIO_S=1`。 | 用有声测试 ROM 对照 48 kHz PCM 的频率、符号和双声道；加载或复位期间静音。 |
| 双手柄 | 将 `joystick_0/1` 重排成 NES 的 A、B、Select、Start、上、下、左、右顺序，交给现有 `ControllerPorts`。在硬件生成入口包含此模块并连出 `putCycle`，复用 SoC 给 DMA 的 CPU 周期奇偶信号。 | 两端口分别读 `$4016/$4017`，验证锁存、连续读和复位。MiSTer 的方向位从 bit 0 起依次为右、左、下、上。 |

PPU 的 `pixel.valid` 只在可见像素且该 dot 有效时拉高。直接把它接到 `CE_PIXEL` 会丢掉全部消隐时序。冷复位和 NES-001 软复位期间 `ppuEnable` 为零。OSD 的 Console 选项默认为 Famicom，该模式下软复位保持 PPU 和视频时钟运行。建议下载、冷启动等待和加载失败时，由板级逻辑继续输出空闲光栅，使用户始终能打开 OSD 重新选文件。调色板可共用既有 24 位表，在 AX4010 的 RGB565 截断之前取值。[PPU 时序](../src/main/scala/famisoc/ppu/PpuCore.scala) · [时钟使能](../src/main/scala/famisoc/NtscTiming.scala) · [调色板](../fpga/boards/alinx-ax4010/ax4010_palette.sv) · [手柄实现](../src/main/scala/famisoc/bus/ControllerPorts.scala) · [MiSTer 视频接口说明](https://mister-devel.github.io/MkDocs_MiSTer/developer/porting/)

## 首版卡带与内存

建议用 OSD 文件项 `F1,NES,Load cartridge;`。HPS（板上的 ARM）读取文件，FPGA 在 `hps_io.clk_sys` 域接收 `ioctl_download/index/wr/addr/dout`。选 8 位传输，写端无法接收下一字节时用 `ioctl_wait` 背压。首版可把接收器和卡带写端放在同一时钟域。这样无需给 Boot ROM 增加 SD 驱动或 FAT 文件系统。[HPS I/O 文档](https://mister-devel.github.io/MkDocs_MiSTer/developer/hps_io/) · [OSD 配置语法](https://mister-devel.github.io/MkDocs_MiSTer/developer/conf_str/)

1. 校验 16 字节 iNES 或 NES 2.0 头，首版板级加载器计划只接收 NTSC、mapper/submapper 0、16 或 32 KiB PRG ROM、8 KiB CHR ROM、水平或垂直镜像。trainer、电池、四屏、CHR RAM 及显式卡带 RAM 等格式超出板级首版范围。[原生模拟器](bus.md#卡带接口)支持的 Mapper 1、2、3、4、7 尚未接入 MiSTer 板级存储。
2. 收到选定文件的下载开始信号后使当前卡带失效并复位游戏核。边收边写片内 RAM；下载结束且字节数完全匹配、最后一次写入已完成时才提交镜像、释放复位。截断、超长或不支持的文件回到可重选的空闲画面。游戏软复位保留已提交的卡带。
3. PRG、CHR、CIRAM 分开，以支持 CPU 和 PPU 并行访问。16 KiB PRG 映射到 `$8000` 和 `$C000` 两处，32 KiB PRG 线性映射。CHR 在游戏运行时写保护。2 KiB CIRAM 的 A10 在垂直镜像时取 PPU A10，水平镜像时取 A11。

合计最多 **42 KiB** 的逻辑存储（32 + 8 + 2）。目标器件 `5CSEBA6U23I7` 有 553 块 M10K，首版优先用片内存储，外置 SDRAM 扩展板可以留到大容量卡带。实际占块还取决于端口宽度、OAM、音频表和框架，需以整个工程的 Fitter 报告为准。[项目现有校验规则](../src/sim/scala/famisoc/sim/CartridgeImage.scala) · [运行时映射参考](../src/sim/scala/famisoc/sim/NativeConsole.scala) · [模板目标器件](https://github.com/MiSTer-devel/Template_MiSTer/blob/master/sys/sys.tcl) · [Altera 片内存储资源表](https://docs.altera.com/r/docs/683375/current/cyclone-v-device-handbook-volume-1-device-interfaces-and-integration/embedded-memory-capacity-in-cyclone-v-devices)

**卡带读时序是首要风险。** CPU 的卡带 `read` 在访问完成时才出现，PPU 的 `$2007` 还可能覆盖当前渲染地址。沿用现有板级桥的连续寻址和下降沿预读，让数据在下一个上升沿可用。21.477 MHz 时名义半周期约 23.3 ns，要让 TimeQuest 检查相关路径，并用仿真覆盖复位向量、DMC/OAM DMA 和 `$2007` 地址冲突。[板级内存桥及其时序说明](../fpga/common/famisoc_boot_memory.sv)

## 工程和上板顺序

官方模板推荐 Quartus 17.0.2 Lite 或 Standard。本机本次在 `C:/altera_lite` 查到的是 25.1std；此前 AX4010 工程也使用 25.1。建立 MiSTer 工程时固定一版上游模板及 Cyclone V 工具链，保留模板的 `sys/`，通过 `files.qip` 引入项目的综合文件。用 `mise run rtl:generate` 生成 `generated/console/`，使用综合清单并传递 `ENABLE_INITIAL_MEM_`。AX4010 使用 Cyclone IV/M9K 专用 OAM 原语，MiSTer 可采用生成的通用 OAM，并核对一拍读延迟和逐字节写掩码。两块板的共用 FIR、TND 混音 ROM 和启动卡带均采用同步读，让 Quartus 为目标器件推断存储块；应在 Fitter 报告中检查块类型、数量与 ROM 初值。[生成入口](../src/main/scala/famisoc/Generate.scala) · [AX4010 综合清单](../fpga/boards/alinx-ax4010/famisoc_ax4010.qsf) · [FIR ROM](../src/main/scala/famisoc/apu/FirCoefficients.scala) · [混音 ROM](../src/main/scala/famisoc/apu/MixerRom.scala) · [官方编译说明](https://mister-devel.github.io/MkDocs_MiSTer/developer/mistercompile/)

| 阶段 | 操作和通过条件 |
| --- | --- |
| 1. 编译与首屏 | 编译 `sys_top + emu + FamiConsole`；先用固定 Boot ROM 排除下载链路的干扰。检查 M10K、PLL、setup/hold 与半周期路径，上板看见由 6502 程序绘制的启动菜单并能打开 MiSTer OSD。 |
| 2. 换卡与交互 | 通过 OSD 加载本仓库的 `boot.nes`（实查 24,592 字节，NROM-128）和固定版 `AccuracyCoin.nes`（40,976 字节，NROM-256）。两者都是水平镜像，另用垂直镜像夹具覆盖第二种接线。测试坏文件后重选、连续换卡、软复位、双手柄及有声 ROM。 |
| 3. 准确性与交付 | 对照 Boot ROM 参考画面、PCM 样本和 AccuracyCoin 的 DMA、手柄、PPU/VBlank 页面；记录 MiSTer 实板结果。仓库已有的 144 项 PASS 来自原生 RTL 模型。发布 `FamiSoC_YYYYMMDD.rbf` 可放入 `/media/fat/_Console/`，内部名称取 `FamiSoC` 时，默认游戏目录为 `/media/fat/games/FamiSoC/`。 |

排期粗估为 **5–10 人日**，假设一名熟悉 RTL 的开发者、工具链和可随时测试的 DE10-Nano 均到位。主要变数是旧版 Quartus 对生成 RTL 的支持、块 RAM 推断和实板视频同步。第一阶段的完整编译与首屏结果最适合用来修订估算。[Boot ROM 与测试方法](../bootrom/README.md) · [AccuracyCoin 基线与测试边界](accuracycoin.md) · [MiSTer 核心目录约定](https://mister-devel.github.io/MkDocs_MiSTer/cores/paths/)

## 扩展到更多游戏

在 NROM 稳定后，可先加 CHR RAM 和 UxROM/CNROM 的 bank 切换。外部卡带存储应按 CPU 取指、DMA、PPU 取数与刷新同时发生时的最坏延迟设计。现有端口没有任意等待的 ready 握手，AX4010 的 256 字视频 burst 单是数据传输就约 5 µs，无法直接用于取指或逐 dot 取数。官方 NES 核心把 PPU/装载、CPU、存档分到不同 SDRAM 通道，可借鉴其调度。[共用 Mapper RTL](../src/main/scala/famisoc/cart/Mapper.scala) 已实现 MMC3B 的 A12 滤波和 IRQ 计数器，板级仍需连接 PPU 地址、时钟使能和 `cartridgeIrq`，并验证存储时序。电池存档另需 HPS 读写持久化文件。[现有总线与资源分析](fpga-resource-audit-2026-09-27.md) · [FamiSoC IRQ 接线](../src/main/scala/famisoc/FamiSoC.scala) · [官方 NES 核心的 SDRAM 接线](https://github.com/MiSTer-devel/NES_MiSTer/blob/master/NES.sv#L897-L929)

仓库自身使用 MIT。引入模板时记录上游版本、保留实际采用文件的许可与版权声明，发布 RBF 时一并准备对应源码和构建说明。官方模板仓库列 GPL-2.0，NES 核心仓库列 GPL-3.0。本方案只将后者作为接口参考。[FamiSoC 许可证](../LICENSE) · [模板许可证](https://github.com/MiSTer-devel/Template_MiSTer/blob/master/LICENSE) · [NES 核心许可证](https://github.com/MiSTer-devel/NES_MiSTer/blob/master/COPYING)
