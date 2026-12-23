# CPU 总线与 APU 集成

`FamiSoC` 现在连接 `NtscTiming → Cpu6502/CpuDma → CpuBus → ApuAudio`。
`BusSoC` 保留 `io.cpu` 外部主设备，供总线测试和 APU 寄存器 trace 使用。`ApuAudio` 包含现有 APU、
非线性混音和 48 kHz PCM；独立入口 `ApuSynth` 也使用同一模块。

## 请求与完成时序

| CPU 端口 | 方向（相对 SoC） | 含义 |
| --- | --- | --- |
| `valid` | 输入 | 准备边沿是否提交请求 |
| `write` | 输入 | 1 写、0 读；仅在 valid 时有意义 |
| `address` | 输入 | 16-bit CPU 地址 |
| `writeData` | 输入 | 8-bit 写入值 |
| `readData` | 输出 | 已合并 open bus 的 8-bit 读值 |
| `prepare` | 输出 | 本边沿锁存 valid 与全部请求字段 |
| `accept` | 输出 | `pending && cpuEnable && !reset`，本边沿完成已锁存请求 |

主时钟 RTL 和逐 dot 模拟器共用 `CpuPhase`。默认冷启动后，第 4、16、28…个主时钟
上升沿准备请求，第 12、24、36…个上升沿完成 CPU 访问。启用 `lateStrobe` 可将准备
边沿推迟到第 8、20、32…个上升沿，完成边沿不变。`dotOffset` 则把两组边沿一起推迟
指定的 PPU dot 数，每个 dot 为 4 个主时钟。

`CpuBus` 在 `prepare` 为高的上升沿锁存地址、方向和写数据。此后主设备可释放输入
或准备下一笔请求，撤销 valid 不取消已提交访问。下表使用默认相位。

| 一个 CPU 周期内的主时钟边沿 | 操作 |
| --- | --- |
| 1–3 | CPU 准备请求 |
| 4 | 第一个 dot，锁存请求，同步采样 RAM 读地址 |
| 5 | 保存 RAM 响应，以便停止读取后仍保持稳定 |
| 8 | 第二个 dot，推进 PPU |
| 12 | 第三个 dot，CPU 采样读结果，提交 RAM 写入和设备访问，更新 open bus，清除 pending |

CPU 仅在 `accept` 且**先前提交的是读操作**时采样 `readData`；此时实时输入 `write`
可能已经改变，不能用它判断当前响应的方向。空闲时读值没有事务含义。
PPU 额外接收准备阶段的 `readStart/writeStart`，表示 M2 起始事件在 dot 上的采样。
`$2002` 在 readStart 锁存并清除 VBlank，精灵标志仍在完成阶段取值。
若 readStart 落在扫描线 241 的 dot 0 或 1，就会抑制该帧的 VBlank 置位。
PPUCTRL/PPUMASK 的写信号也由 writeStart 提前进入 PPU 同步路径。
APU/手柄的读操作和 CPU 数据采样仍在完成阶段发生。

没有 ready/wait-state 握手，最多一笔已锁存请求。`valid` 连续保持多个准备边沿，
表示每个 CPU 周期提交一次访问，可在相邻 CPU 周期连续读写，无需插入等待周期。
准备时 valid 为零表示该周期没有访问；准备边沿之后才到达的请求须等待下一准备边沿。
复位清除 pending，因此未完成的 RAM 写入或 I/O 操作会被取消。独立驱动 `CpuBus` 时，
必须分别提供准备和完成脉冲，并留出同步 RAM 的响应时间；不能让两个脉冲在同一边沿发生。
外设 `read/write` 仅在相应 CPU 边沿前的最后一个主时钟周期有效，外设在主时钟
上升沿以该信号使能副作用，不能再假设它们会持续整整 12 个主时钟。

`cpuEnable`/`apuEnable` 和 `ppuEnable` 不依赖 `valid`。CPU 暂无请求时 APU、
frame counter 和 PCM 继续运行。`CpuDma` 仲裁 CPU、OAM DMA 和 DMC DMA 对总线的占用；
DMA 期间 CPU 状态冻结，公共时钟、PPU enable 和 APU enable 不停顿。

## 地址译码

| CPU 地址 | 读 | 写 |
| --- | --- | --- |
| `$0000–$1FFF` | 内部 RAM | 内部 RAM |
| `$2000–$3FFF` | `PpuCore` 寄存器端口 | `PpuCore` 寄存器端口 |
| `$4000–$4013` | open bus | APU（未实现寄存器由 APU 忽略） |
| `$4014` | open bus | `oamDmaWrite` 页请求脉冲 |
| `$4015` | APU 状态 | APU 声道使能 |
| `$4016` | 手柄端口 | 手柄 strobe 端口 |
| `$4017` | 手柄端口 | APU frame counter |
| `$4018–$401F` | open bus | 暂无设备副作用 |
| `$4020–$5FFF` | 当前支持的卡带均返回 open bus | 忽略 |
| `$6000–$7FFF` | 可选 PRG-RAM，缺失或禁用时 open bus | 仅在启用且未写保护时写入 |
| `$8000–$FFFF` | 当前映射的 PRG-ROM | Mapper 寄存器，NROM 忽略 |

RAM 为 2048 字节，地址只使用低 11 位，因此有四份镜像。独立 `CpuRam` 使用
Chisel `SyncReadMem`，一个同步读端口和一个同步写端口，便于综合为 FPGA Block RAM。
读端口只在准备 RAM 读请求时使能；模块用响应周期旁路和保持寄存器稳定输出，
不依赖 `SyncReadMem` 在读使能关闭后的输出值。首次读取前的输出未定义。
总线把读和写安排在不同阶段，不依赖同地址同时读写的厂商特定语义。

板级封装可在冷复位期间通过 `PowerOn.loadRam`、`address` 和 `data` 逐字节写入 RAM。
未初始化的字节没有规定的上电值。软复位取消 pending 并复位总线锁存，保留 RAM 内容。

PPU 端口把镜像地址规范到 `$2000 | (address & 7)`。手柄和卡带端口保留完整地址。
每个 `DevicePort` 都输出 `address/writeData/readStart/writeStart/read/write`，输入 `readData/readMask`。
读数据按位提供驱动掩码，未连接设备必须将两个输入都接零；即使未选设备意外提供
非零响应，路由器也不会采纳。`FamiConsole` 已把该端口连接到 `PpuCore`；
保留独立端口的 `FamiSoC`/`BusSoC` 仍可用于聚焦总线测试。

`oamDmaWrite` 表示 `$4014` 写入事件，同边沿的 `oamDmaPage` 是页号。
`FamiSoC` 中的 `OamDma` 锁存该请求，完成一个 halt 周期、必要的奇偶对齐周期，随后交替执行
256 次源页读取和 `$2004` 写入。无竞争时 CPU 停顿 513 或 514 个周期。
DMC 取数可延长 OAM DMA。内部 APU/手柄译码保留 CPU 被暂停时的高地址，
再结合 DMA 总线的低地址，因此 DMA 期间也可能触发寄存器读取和手柄时钟。

## 卡带接口

[CartridgeBus](../src/main/scala/famisoc/cart/Nrom.scala) 把 `FamiConsole` 的 CPU 卡带端口、
PPU 物理地址总线、两个时钟使能和高有效的 `cartridgeIrq` 组合在一起。
Mapper 使用 `Flipped(new CartridgeBus)`。CPU 的 `read/write` 完成脉冲覆盖 `$4020–$FFFF`，
卡带端口的 `readStart/writeStart` 当前固定为低。
PPU 的 14 位地址在镜像之前提供。当前仅 MMC3B 驱动卡带 IRQ。
顶层 `irq` 输出 APU 与卡带 IRQ 当前电平的逻辑或。
[CPU 轮询](../src/main/scala/famisoc/FamiSoC.scala)使用上一 φ2 采样的卡带 IRQ 与当前 APU IRQ 的逻辑或。DMA 期间仍采样卡带引脚。

### Mapper 与容量

原生模拟器三个后端和离线 `FastRomAudio` 共用 [MapperPrg](../src/main/scala/famisoc/cart/Mapper.scala) 的换页和镜像逻辑。
表中容量和页大小单位均为 KiB，ROM 容量必须是 2 的幂。CHR-ROM 与 CHR-RAM 二选一。

| Mapper | PRG-ROM | CHR-ROM | CHR-RAM | 换页与名称表镜像 |
| --- | ---: | ---: | ---: | --- |
| 0 NROM | 16 / 32 | 8 | 8 | PRG 固定，16 KiB 时上下半区镜像，水平或垂直 |
| 1 MMC1 | 32–256，SUROM 可用 512 | 8–128 | 8 | PRG 16 / 32，CHR 4 / 8，水平、垂直或单屏 |
| 2 UxROM | 32–512 | 8 | 8 | `$8000` 切换 16，`$C000` 固定末页，水平或垂直 |
| 3 CNROM | 16 / 32 | 8–256 | — | PRG 固定，CHR 切换 8，水平或垂直 |
| 4 MMC3B | 32–512 | 8–256 | 8 | PRG 8，CHR 2×2 + 4×1，动态水平/垂直或固定四屏 |
| 7 AxROM | 32–256 | 8 | 8 | D0–D2 切换 32，D4 选择单屏页 0 或 1 |

- MMC1 从最低位开始串行写入 D0，第五次写提交。连续 CPU 写周期只接收第一次的 D0，D7 复位始终有效。
  使用 CHR-RAM 时，CHR A16 在 SNROM 上可禁用 PRG-RAM，在 512 KiB SUROM 上选择包含固定页在内的 256 KiB PRG 区。512 KiB 只接受 CHR-RAM。
- MMC3B 的 `$8000/$8001` 选择和写入页寄存器，可交换 `$8000` 与 `$C000` 窗口、互换 CHR 两个 4 KiB 半区。`$A000` 选择镜像，四屏接线优先。`$A001` 控制 PRG-RAM 使能和写保护。
  PPU A12 保持低电平经过至少三个 M2 下降沿后，下一个 A12 上升沿驱动 IRQ 计数器，即使没有读写脉冲也会采样。`$C000/$C001` 设置锁存值和请求重装，`$E000` 禁用并应答 IRQ，`$E001` 启用 IRQ。未实现 MMC6。

### ROM 头与 RAM

[原生加载器](../native/src/core.zig)和[离线加载器](../src/sim/scala/famisoc/sim/CartridgeImage.scala)接收 NTSC iNES 和 [NES 2.0](https://www.nesdev.org/wiki/NES_2.0)。
文件长度必须等于 16 字节头加上声明的 PRG-ROM、CHR-ROM。拒绝 trainer、VS/PlayChoice、扩展容量、附加 ROM 和非易失 CHR-RAM。

- Mapper 2、3、7 接受子型号 0、1、2。iNES、子型号 0 和 1 默认无总线冲突。子型号 2 将 CPU 写入值与旧映射下同地址的 PRG-ROM 字节按位与后锁存。其余 Mapper 仅接受子型号 0。
- iNES 缺少 CHR-ROM 时使用 8 KiB CHR-RAM。字节 8 为 1 时配 8 KiB PRG-RAM，为 0 时仅 MMC1、MMC3B 或带电池标志的卡带默认配 8 KiB，其余不配。
- NES 2.0 字节 11 在使用 CHR-RAM 时必须为 7，有 CHR-ROM 时为 0。字节 10 低半字节指定易失 PRG-RAM，高半字节指定电池 PRG-RAM。`0/5/6/7` 对应无、2/4/8 KiB，两者不能同时非零，电池标志须与高半字节一致。

PRG-RAM 按容量镜像填满 `$6000–$7FFF`。PPU 的 `$0000–$1FFF` 由八个 1 KiB CHR 页组成。
水平镜像用 A11 选择名称表，垂直用 A10，四屏用 A11 和 A10。软复位保留 Mapper 寄存器、卡带 RAM 和 CIRAM。
冷启动清零易失 RAM，原生前端按需恢复[电池存档](simulator-video.md#电池存档)。
AX4010 和 MiSTer 仍使用固定启动卡带，未接入上述可配置 Mapper。

## 双手柄串行时钟

`ControllerPorts.io.nesMode` 选择标准 4021 手柄的时钟接线。两个端口都保留 8 个按键，
按 A、B、Select、Start、上、下、左、右的顺序读出，之后返回 1。
`$4016` 写入的 bit 0 在 APU get 结束时生效。高电平持续采样两个手柄，低电平允许移位。
两种接线共用标准手柄输入和 `$1F` 驱动掩码。此处没有模拟原版 Famicom 二号手柄的麦克风和扩展口。

- Famicom 模式下每个读周期都移一位。
- NES-001 模式下同一端口连续读取时 `/OE` 保持低电平，读到相同的 bit。
  切换端口或插入其他访问才会让该端口移一位。DMA 停顿和恢复也遵循同一规则。
  例如 DMC 取数若仍译码到同一手柄端口，整段连读只消耗一位。

参见 [NESdev 手柄读取](https://www.nesdev.org/wiki/Controller_Reading)和
[AccuracyCoin 的连续读取测试](https://github.com/100thCoin/AccuracyCoin/blob/673ef550db296136d52229961e7d39366116882a/AccuracyCoin.asm#L13917-L14056)。

## Open bus

锁存值在复位时确定为零。每个有效写周期（包括未映射地址）锁存全部写入数据；
普通读取按 `(readData & readMask) | (held & ~readMask)` 合并，并锁存合并结果。
未驱动的读取、无效请求、非 CPU 边沿不会改变锁存值。不模拟电容衰减或电气上拉。

`$4015` 读取为特殊情况：它是 2A03 内部寄存器，bit 5 取内部数据总线的保持值，
读取本身不刷新外部总线锁存。内部与外部保持值分别记录，以处理 DMA 时的译码冲突。
APU 在接受读取后按 get/put 相位处理 IRQ 清除，
同时发生的 IRQ 设置事件优先级继续由 APU 决定。

## 验证

`mise run sim:bus` 运行 Scala/ChiselSim 总线与 SoC 集成测试；`mise run sim` 包含全部测试。
覆盖地址边界和读写分流、RAM 地址线与四份镜像、非选中设备响应隔离、部分驱动、
未映射读写、`$4015` 锁存例外、复位与无效周期、APU 状态和 IRQ 副作用。
同步 RAM 专项测试检查地址变化不会触发异步读、连续读取、响应保持、写后读和复位保留。
`CartridgeSpec` 覆盖 NROM 的镜像、写保护、RAM 保留，并让 CPU 从测试卡带的
`$FFFE` 中断向量进入应答程序，验证卡带 IRQ 整条路径。
`ControllerPortsSpec` 覆盖 strobe 采样、两端口独立移位、连续读取以及 DMC 取数是否与手柄译码冲突。
总线测试还会在准备后改变 CPU 输入，验证请求快照、晚到请求拒绝和复位取消 pending。
集成测试还验证无请求期间 Triangle 继续推进、关闭时 DAC 保持，以及每个 PCM 样本的
主时钟期限与混音值。完整音频回归继续经过共享的 `ApuAudio`。

`mise run native:mappers` 用[合成测试 ROM](../scripts/mapper_test.py)检查 Mapper 1、2、3、4、7 的换页、镜像、总线冲突、PRG-RAM 和渲染期间的 MMC3B IRQ，同时通过原生前端验证两种 ROM 头的存档回读和基准模式隔离。
如已下载 [Blargg 的 mmc3_test_2](https://github.com/christopherpow/nes-test-roms/tree/95d8f621ae55cee0d09b91519a8989ae0e64753b/mmc3_test_2)，可指定 `rom_singles` 目录加跑第 1–5 项。

```sh
mise run native:mappers -- --mmc3-tests path/to/mmc3_test_2/rom_singles
```

换页与时序参考 NESdev 的 [MMC1](https://www.nesdev.org/wiki/INES_Mapper_001)、[MMC3](https://www.nesdev.org/wiki/MMC3)、[子型号](https://www.nesdev.org/wiki/Submapper)、[PPU 取数](https://www.nesdev.org/wiki/PPU_rendering)和 [CPU 中断采样](https://www.nesdev.org/wiki/CPU_interrupts)。
译码与总线行为参考 [NESdev CPU memory map](https://www.nesdev.org/wiki/CPU_memory_map)、
[APU status](https://www.nesdev.org/wiki/APU_Status) 和
[Open bus behavior](https://www.nesdev.org/wiki/Open_bus_behavior)。
