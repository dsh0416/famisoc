# 架构与实施顺序

## 时钟与复位

初期以 NTSC Famicom 为目标。参考
[NESdev 时序表](https://www.nesdev.org/wiki/Clock_rate)，主时钟约为 21.477272 MHz，
每个 CPU 周期包含 12 个主时钟，每个 PPU dot 包含 4 个主时钟。

`FamiConsole` 在 `FamiSoC` 的时序、2A03 CPU、DMA、总线、RAM 和 APU 上集成 `PpuCore`。
板级封装提供主时钟 `clock` 和高有效同步复位 `reset`。默认冷复位释放后，
第 4、8、12…个上升沿推进 PPU，第 12、24、36…个上升沿推进 CPU/APU。
主时钟 RTL、逐 dot 整机和分区后端共用 [CpuPhase](../src/main/scala/famisoc/NtscTiming.scala)。
每个 CPU 周期默认在第一个 dot 锁存请求，在第三个 dot 完成访问。这样 `$2002` 读取和
VBlank 置位的先后关系取决于选定的采样相位。详见[总线时序](bus.md)。

独立 `ApuSynth` 顶层观察每一个 CPU 周期，已在 APU 内实现各声道分频和 frame sequencer；
不能把所有 APU 行为统一降到 CPU 的一半频率。

## 上电配置

[PowerOn](../src/main/scala/famisoc/PowerOn.scala) 把机型、CPU/PPU 对齐和芯片初始状态作为输入。
模拟器支持下列参数，时序参数按离散的 dot 和 CPU 周期变化，无法覆盖所有模拟电气差异。

| 模拟器参数 | 默认值 | 行为 |
| --- | --- | --- |
| `--console famicom` 或 `--console nes` | `famicom` | 选择复位接线和[手柄连续读取](bus.md#双手柄串行时钟)行为 |
| `--dot-offset` | 0 | CPU 首个周期前让 PPU 先推进 0、1 或 2 个 dot |
| `--late-strobe` | 关闭 | 改在第二个 dot 采样总线请求 |
| `--put-first` | 关闭 | 首个 CPU 周期使用 put 相位，默认从 get 开始 |
| `--dmc-reload` | 关闭 | DMC 计时器从 0 开始，在首个 get 重载，默认从 213 倒计时 |
| `--ppu-flags` | `0` | bit 7、5、0 分别设置初始 VBlank、精灵溢出和奇帧，其余位必须为 0 |
| `--ane-mask`、`--lxa-mask` | 各 `0xEE` | 两条非官方指令的独立掩码，可输入十进制 0–255 或带 `0x` 前缀的十六进制值 |

需要指定初始内存时，C 调用者在 `fami_load_cart` 或兼容接口 `fami_load`、`fami_load_nrom` 前调用
[`fami_set_power`](../native/model.h)。模型复制配置，下一次加载时写入 2048 字节 CPU RAM、
256 字节 OAM 和 32 字节调色板。调色板只保留低 6 位。`ppu_flags` 的 bit 7、5、0
分别选择初始 VBlank、精灵溢出和奇帧。模拟器默认清零这些内存和标志。
直接驱动 `FamiConsole` 做冷启动预置时，CPU RAM 使用 `loadRam`。要预置 PPU 内存，
整个冷复位期间还需保持 `ppuFlags(1)` 为高，使用 `loadOam` 和 `loadPalette` 写完所有字节。

冷启动时 PPU 从扫描线 0、dot 0 开始。直到预渲染线 (261,1) 结束，
`$2000/$2001/$2005/$2006` 写入只刷新 I/O 锁存值，不改变相应寄存器或滚屏写入次序。
测试 ROM 先读 `$2002` 清除可能存在的上电标志，再等两次 VBlank 才开始配置画面。
硬件背景见 [NESdev PPU power up state](https://www.nesdev.org/wiki/PPU_power_up_state)。

模拟器的 **R** 重建会话并冷启动，**F2** 在当前会话中软复位。
软复位保留 CPU 的 A、X、Y，置位中断屏蔽位，栈指针经过三次只读栈访问后减 3。
两种机型都保留 CPU RAM、OAM、调色板、卡带 RAM 和 Mapper 寄存器。Famicom 模式下 PPU 继续扫描，
NES-001 模式下 PPU 也收到复位，重新从 (0,0) 扫描并经历预热窗口。

## 模块边界

- CPU：2A03 中的 6502 核心，逐周期执行，包含 dummy access、中断、DMA stall 与无十进制算术的行为。
- PPU：2C02 寄存器、逐 dot 取数、背景/精灵渲染、vblank/NMI 及奇数帧时序。
- APU：pulse、triangle、noise、DMC、frame sequencer、IRQ 和混音输出。
- 总线：CPU RAM 与镜像、PPU/APU 寄存器、手柄、OAM/DMC DMA 仲裁和卡带接口。
- 板级封装：主时钟、复位同步、存储器、视频和音频输出。

CPU 停顿时 PPU 和 APU 继续推进。`CartridgeBus` 提供 CPU 卡带读写、PPU 地址与访问脉冲、
CPU/PPU 时钟使能和卡带 IRQ。独立顶层 `MapperCartridge` 生成到 `generated/cartridge/`。
`MapperPrg` 负责 PRG 映射、寄存器和 IRQ，输出 CHR 页号和名称表镜像，供 `MapperChr` 或实时后端的 C++ PPU 使用。
容量、子型号和 RAM 规则见[总线契约](bus.md#卡带接口)。

## 里程碑

交互模拟器默认使用分区 CPU RTL 和 C++ PPU。整机 RTL 使用独立的 `NativeConsole` 顶层，
每个仿真时钟推进一个 PPU dot，CPU/APU 每三个 dot 推进一次，沿用快速 harness 的内存语义。
Zig 通过 C ABI 批量推进 Verilator 共享库，负责 ROM 校验、会话线程、调色板转换、PCM 与 SDL3 窗口；ROM 初始化端口允许换 ROM 时复用同一模型产物。
完整帧与音频留在有界内存缓冲中，Scala/ChiselSim 仅用于硬件回归、离线工具和差分参考。
调试窗口使用模型线程上的只读快照接口，串行读取 PPU 地址空间；PPU 调色板检查端口只在原生顶层启用，默认 FPGA/回归顶层不增加此端口。
桌面入口、依赖与基准见 [原生 simulator](simulator-video.md)。

1. 工程初始化：固定工具链，编译、elaboration、RTL 生成及基础时序仿真。
2. APU 与总线：四声道、frame sequencer、状态/IRQ、非线性混音及 48 kHz PCM；
   已接入 CPU 总线、RAM 镜像和外设预留端口。详见 [APU](apu.md) 与 [总线](bus.md)。
3. CPU：官方与非官方指令、IRQ/NMI/RESET、逐周期总线和 OAM/DMC DMA 仲裁。
4. PPU 与 DMC：PPU 寄存器、背景逐 dot 取数/滚动、主/次级 OAM 评估和精灵合成、vblank/NMI、奇数帧和 256×240 像素输出；DMC 播放、DMA、循环和 IRQ 已接入。
5. 原生模拟器已接入 Mapper 0、1、2、3、4、7、双手柄接口和[电池存档](simulator-video.md#电池存档)。
6. AX4010 和 MiSTer 沿用固定启动卡带，可换页卡带尚未接入板级存储。

仓库不附带游戏 ROM。当前验证包括时钟、总线译码与 APU 集成、APU 定向周期测试、PCM 采样率与频带检查，
另有 [AccuracyCoin 测试 ROM 回归](accuracycoin.md)。尚未对照真实板卡录音，不代表整机兼容性已经通过。
