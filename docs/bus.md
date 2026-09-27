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

所有逻辑使用 NTSC 主时钟。复位释放后的第 6、18、30…个上升沿准备请求，
第 12、24、36…个上升沿完成 CPU 访问。`prepare` 和 `accept` 都是组合的边沿使能，
不是边沿之后返回的通知。请求字段只需在准备边沿前稳定；之后总线使用锁存的
地址、读写方向和写数据。CPU 可释放输入或准备下一笔请求，撤销 valid 不取消已提交访问。

| 一个 CPU 周期内的主时钟边沿 | 操作 |
| --- | --- |
| 1–5 | CPU 准备请求，总线没有设备副作用 |
| 6 | 锁存请求；RAM 读请求同步采样地址 |
| 6 之后 | 同步 RAM 响应可用 |
| 7 | 保存 RAM 响应，以便停止读取后仍保持稳定 |
| 12 | CPU 采样读结果；RAM 写入、设备副作用、open-bus 更新；清除 pending |

CPU 仅在 `accept` 且**先前提交的是读操作**时采样 `readData`；此时实时输入 `write`
可能已经改变，不能用它判断当前响应的方向。空闲时读值没有事务含义。
PPU 额外接收准备阶段的 `readStart/writeStart`，分别表示 M2 起始边沿。
`$2002` 在 readStart 锁存并清除 VBlank，而精灵标志仍在完成阶段取值；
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
| `$4020–$FFFF` | 卡带预留端口 | 卡带预留端口 |

RAM 为 2048 字节，地址只使用低 11 位，因此有四份镜像。独立 `CpuRam` 使用
Chisel `SyncReadMem`，一个同步读端口和一个同步写端口，便于综合为 FPGA Block RAM。
读端口只在准备 RAM 读请求时使能；模块用响应周期旁路和保持寄存器稳定输出，
不依赖 `SyncReadMem` 在读使能关闭后的输出值。首次读取前的输出未定义。
总线把读和写安排在不同阶段，不依赖同地址同时读写的厂商特定语义。

RAM 上电内容未定义，测试和程序必须先写再读；复位不清除 RAM，仅取消 pending 并
复位总线锁存及 APU/时序状态。没有逐字节复位或把 RAM 展开成 FF 数组。
尚未选定 FPGA、添加厂商原语或资源属性；是否映射到 BRAM，仍需由目标器件的综合报告确认。

PPU 端口把镜像地址规范到 `$2000 | (address & 7)`。手柄和卡带端口保留完整地址。
每个 `DevicePort` 都输出 `address/writeData/readStart/writeStart/read/write`，输入 `readData/readMask`。
读数据按位提供驱动掩码，未连接设备必须将两个输入都接零；即使未选设备意外提供
非零响应，路由器也不会采纳。`FamiConsole` 已把该端口连接到 `PpuCore`；
保留独立端口的 `FamiSoC`/`BusSoC` 仍可用于聚焦总线测试。

`oamDmaWrite` 表示 `$4014` 写入事件，同边沿的 `oamDmaPage` 是页号。
`FamiSoC` 中的 `OamDma` 锁存该请求，完成一个 halt 周期、必要的奇偶对齐周期，随后交替执行
256 次源页读取和 `$2004` 写入，总计停顿 CPU 513 或 514 个周期。
DMC 取数可延长 OAM DMA；内部 APU/手柄译码保留 CPU 被暂停时的高地址，
再结合 DMA 总线的低地址，因此 DMA 期间也可能触发寄存器读取和手柄时钟。
卡带端口当前只响应 `$4020` 以上，尚不支持卡带监听其他地址、扩展低地址映射、
bus conflict 或 mapper IRQ。顶层 `irq` 当前只来自 APU。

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
总线测试还会在准备后改变 CPU 输入，验证请求快照、晚到请求拒绝和复位取消 pending。
集成测试还验证无请求期间 Triangle 继续推进、关闭时 DAC 保持，以及每个 PCM 样本的
主时钟期限与混音值。完整音频回归继续经过共享的 `ApuAudio`。

译码与总线行为参考 [NESdev CPU memory map](https://www.nesdev.org/wiki/CPU_memory_map)、
[APU status](https://www.nesdev.org/wiki/APU_Status) 和
[Open bus behavior](https://www.nesdev.org/wiki/Open_bus_behavior)。
