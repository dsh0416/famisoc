# CPU 总线与 APU 集成

`FamiSoC` 现在连接 `NtscTiming → CpuBus + ApuAudio`。Scala 测试程序通过
`io.cpu` 充当总线主设备，尚未接入 6502 指令执行。`ApuAudio` 包含现有 APU、
非线性混音和 48 kHz PCM；独立入口 `ApuSynth` 也使用同一模块。

## 请求与完成时序

| CPU 端口 | 方向（相对 SoC） | 含义 |
| --- | --- | --- |
| `valid` | 输入 | 当前周期存在请求 |
| `write` | 输入 | 1 写、0 读；仅在 valid 时有意义 |
| `address` | 输入 | 16-bit CPU 地址 |
| `writeData` | 输入 | 8-bit 写入值 |
| `readData` | 输出 | 已合并 open bus 的 8-bit 读值 |
| `accept` | 输出 | `valid && cpuEnable && !reset`，本边沿消费请求 |

所有逻辑使用 NTSC 主时钟。复位释放后的第 12、24、36…个上升沿是 CPU 边沿。
主设备在边沿前保持请求稳定，读数据也在边沿前采样；RAM 写入、设备读写副作用及
open-bus 锁存在该边沿更新。`accept` 是组合的边沿使能，不是下一周期返回的确认。
只在 `accept && !write` 时使用 `readData`；空闲时读值没有事务含义。

没有 ready/wait-state 握手，也没有流水化响应。`valid` 连续保持多个 CPU 周期，
表示每个周期都有一次访问；一次请求完成后应撤销 valid 或更换为下一次请求。
外设 `read/write` 仅在相应 CPU 边沿前的最后一个主时钟周期有效，外设在主时钟
上升沿以该信号使能副作用，不能再假设它们会持续整整 12 个主时钟。

`cpuEnable`/`apuEnable` 和 `ppuEnable` 不依赖 `valid`。CPU 暂无请求时 APU、
frame counter 和 PCM 继续运行。将来的 DMA 仲裁应决定哪个主设备占用这些总线周期，
不能通过停止公共时钟或 APU enable 实现 CPU 停顿。

## 地址译码

| CPU 地址 | 读 | 写 |
| --- | --- | --- |
| `$0000–$1FFF` | 内部 RAM | 内部 RAM |
| `$2000–$3FFF` | PPU 预留端口 | PPU 预留端口 |
| `$4000–$4013` | open bus | APU（未实现寄存器由 APU 忽略） |
| `$4014` | open bus | `oamDmaWrite` 页请求脉冲 |
| `$4015` | APU 状态 | APU 声道使能 |
| `$4016` | 手柄端口 | 手柄 strobe 端口 |
| `$4017` | 手柄端口 | APU frame counter |
| `$4018–$401F` | open bus | 暂无设备副作用 |
| `$4020–$FFFF` | 卡带预留端口 | 卡带预留端口 |

RAM 为 2048 字节，地址只使用低 11 位，因此有四份镜像。采用 Chisel `Mem` 的
异步读取、同步写入；上电内容未定义，测试和程序必须先写再读。复位不清除 RAM，
仅清除总线锁存及 APU/时序状态。尚未针对 FPGA 板卡做同步 BRAM 时序适配。

PPU 端口把镜像地址规范到 `$2000 | (address & 7)`。手柄和卡带端口保留完整地址。
每个 `DevicePort` 都输出 `address/writeData/read/write`，输入 `readData/readMask`。
读数据按位提供驱动掩码，未连接设备必须将两个输入都接零；即使未选设备意外提供
非零响应，路由器也不会采纳。PPU 自身的 I/O latch 和寄存器副作用属于未来 PPU 实现。

`oamDmaWrite` 仅表示 `$4014` 写入事件，同边沿的 `oamDmaPage` 是页号。
尚无 DMA 搬运、CPU 停顿或 pending 队列；集成 DMA 控制器时需在该边沿锁存请求。
卡带端口当前只响应 `$4020` 以上，尚不支持卡带监听其他地址、扩展低地址映射、
bus conflict 或 mapper IRQ。顶层 `irq` 当前只来自 APU。

## Open bus

锁存值在复位时确定为零。每个有效写周期（包括未映射地址）锁存全部写入数据；
普通读取按 `(readData & readMask) | (held & ~readMask)` 合并，并锁存合并结果。
未驱动的读取、无效请求、非 CPU 边沿不会改变锁存值。不模拟电容衰减或电气上拉。

`$4015` 读取为特殊情况：它是 2A03 内部寄存器，bit 5 取外部总线的保持值，
但读取本身不刷新外部总线锁存。APU 仍在接受读取的边沿处理 IRQ 清除，
同时发生的 IRQ 设置事件优先级继续由 APU 决定。

## 验证

`mise run sim:bus` 运行 Scala/ChiselSim 总线与 SoC 集成测试；`mise run sim` 包含全部测试。
覆盖地址边界和读写分流、RAM 地址线与四份镜像、非选中设备响应隔离、部分驱动、
未映射读写、`$4015` 锁存例外、复位与无效周期、APU 状态和 IRQ 副作用。
集成测试还验证无请求期间 Triangle 继续推进、关闭时 DAC 保持，以及每个 PCM 样本的
主时钟期限与混音值。完整音频回归继续经过共享的 `ApuAudio`。

译码与总线行为参考 [NESdev CPU memory map](https://www.nesdev.org/wiki/CPU_memory_map)、
[APU status](https://www.nesdev.org/wiki/APU_Status) 和
[Open bus behavior](https://www.nesdev.org/wiki/Open_bus_behavior)。
