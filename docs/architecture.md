# 架构与实施顺序

## 时钟与复位

初期以 NTSC Famicom 为目标。参考
[NESdev 时序表](https://www.nesdev.org/wiki/Clock_rate)，主时钟约为 21.477272 MHz，
每个 CPU 周期包含 12 个主时钟，每个 PPU dot 包含 4 个主时钟。

`FamiConsole` 在 `FamiSoC` 的时序、2A03 CPU、OAM DMA、CPU 总线、RAM 和 APU 上集成 `PpuCore`。输入 `clock` 表示主时钟，`reset` 是高有效同步复位，
板级复位的同步与时钟生成由未来板级封装负责。所有模块共用主时钟，使用 enable 推进状态。
使能是在上升沿采样的单主时钟脉冲；复位期间使能为低。
复位释放后的第 4、8、12…个上升沿推进 PPU，第 12、24…个上升沿推进 CPU/APU。
CPU 总线在第 6、18、30…个上升沿先锁存请求并启动同步 RAM 读取，完成时刻仍为第 12、24、36…个边沿。

独立 `ApuSynth` 顶层观察每一个 CPU 周期，已在 APU 内实现各声道分频和 frame sequencer；
不能把所有 APU 行为统一降到 CPU 的一半频率。

这里的固定初相位只是初始工程约定，尚未模拟真机上电相位、CPU 半周期总线时序、
PPU 寄存器访问竞争或模拟电气行为。分频比正确不等于整个 SoC 已达到 clock accuracy。
后续实现需要结合逐周期 trace 与测试 ROM 验证这些边界。

## 模块边界

- CPU：2A03 中的 6502 核心，逐周期执行，包含 dummy access、中断、DMA stall 与无十进制算术的行为。
- PPU：2C02 寄存器、逐 dot 取数、背景/精灵渲染、vblank/NMI 及奇数帧时序。
- APU：pulse、triangle、noise、DMC、frame sequencer、IRQ 和混音输出。
- 总线：CPU RAM 与镜像、PPU/APU 寄存器、手柄、OAM/DMC DMA 仲裁和卡带接口。
- 板级封装：主时钟、复位同步、存储器、视频和音频输出。

CPU 停顿不应停止 PPU 或 APU 的时间推进。卡带接口应保留逐周期地址与读写语义，
以便后续支持依赖 PPU 访问时序的 mapper。当前 CPU 周期接口、译码及设备端口见 [总线契约](bus.md)。

## 里程碑

交互模拟器使用独立的 `NativeConsole` 顶层：每个仿真时钟推进一个 PPU dot，每三个 dot 推进 CPU/APU，沿用快速 harness 的内存语义。
Zig 通过 C ABI 批量推进 Verilator 共享库，负责 ROM 校验、会话线程、调色板转换、PCM 与 SDL3 窗口；ROM 初始化端口允许换 ROM 时复用同一模型产物。
完整帧与音频留在有界内存缓冲中，Scala/ChiselSim 仅用于硬件回归、离线工具和差分参考。
调试窗口使用模型线程上的只读快照接口，串行读取 PPU 地址空间；PPU 调色板检查端口只在原生顶层启用，默认 FPGA/回归顶层不增加此端口。
桌面入口、依赖与基准见 [原生 simulator](simulator-video.md)。

1. 工程初始化：固定工具链，编译、elaboration、RTL 生成及基础时序仿真。
2. APU 与总线：四声道、frame sequencer、状态/IRQ、非线性混音及 48 kHz PCM；
   已接入 CPU 总线、RAM 镜像和外设预留端口。详见 [APU](apu.md) 与 [总线](bus.md)。
3. CPU：官方指令、IRQ/NMI/RESET、逐周期总线和 OAM DMA 仲裁；
   非官方 opcode 除 KIL 外暂按 NOP 处理，后续再按测试 ROM 补齐。
4. PPU 与 DMC（当前）：PPU 寄存器、背景逐 dot 取数/滚动、每扫描线 8 个精灵的选择/取数/合成、vblank/NMI、奇数帧和 256×240 像素输出已完成；下一步接入 DMC 播放和 DMA。
5. 整合：NROM 卡带、RAM、手柄，运行测试 ROM 并与参考逐周期 trace 对照。
6. FPGA：AX4010 已有完整 CPU/APU 综合工程；后续连接实际视频/音频输出并扩展 mapper。

仓库不附带游戏 ROM。当前验证包括时钟、总线译码与 APU 集成、APU 定向周期测试、PCM 采样率与频带检查，
尚未运行完整 APU 测试 ROM 或对照真实板卡录音，不代表整机兼容性已经通过。
