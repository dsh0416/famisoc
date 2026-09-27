# 独立 NTSC 2A03 APU

## 范围与时钟契约

`ApuCore` 实现两个 Pulse、Triangle、Noise、包络/长度/线性计数器、sweep、
4/5-step frame counter、frame IRQ，以及 DMC 的采样缓冲、移位播放、7-bit DAC、循环和 IRQ。
DMC 通过 `io.dma` 请求内存数据，由 `CpuDma` 与 OAM DMA 统一仲裁。
独立 APU 使用者需要接入该内存接口；纯寄存器回放可将 accept 保持为 false。

`ApuSynth` 是独立音频顶层，输入时钟为 `236250000/11 Hz`，内部分频 12 得到 CPU enable。
所有硬件仍使用这个主时钟，没有生成派生逻辑时钟。`FamiSoC` 已通过 CPU 总线接入
共享的 `ApuAudio`，并由公共 `NtscTiming` 提供 enable；`FamiConsole` 进一步接入 PPU。
独立回放入口保持兼容，总线集成见 [总线文档](bus.md)。

`ApuCore` 的 `cpuEnable` 也可外部驱动；单元仿真把它保持为 1 来加速。
CPU 因 DMA 等原因停顿时，APU 的 enable 继续运行。
`Pcm48k` 要求每 12 个主时钟有一次 CPU enable，不能使用这种加速方法。

复位是高有效同步冷复位：清空寄存器与计数器、Noise LFSR 初始化为 1，Triangle 相位初始化为 0
（DAC=15）。这是可重现的启动约定；尚未区分真机 warm reset、随机上电状态和晶体管级相位。

## 总线

`io.bus.address/write/writeData/read` 在 `cpuEnable` 所在的上升沿采样。
一次 CPU 周期至多发起一个读或写；请求方在该边沿前准备地址和数据。
读取结果在采样边沿前观察，寄存器副作用在该边沿后可见。

- `$4000–$4007`：Pulse 1/2。
- `$4008/$400A/$400B`：Triangle；`$4009` 忽略。
- `$400C/$400E/$400F`：Noise；`$400D` 忽略。
- `$4010–$4013`：DMC 速率/循环/IRQ、DAC 电平、采样地址与长度；`$4011` 独立于声道使能。
- `$4015`：写入使能/清除长度及 DMC IRQ；读取长度非零、DMC 剩余字节及 frame/DMC IRQ。
- `$4017`：写入帧序列模式与 IRQ inhibit；读取由手柄总线处理。

`readMask` 明确哪些位被 APU 驱动。读 `$4015` 时为 `0xDF`，bit 5 保留 open bus；
其他地址为 0。总线拥有者使用 `(readData & readMask) | (openBus & ~readMask)` 合并，
不要把未驱动位误当作芯片输出的零。

## 声道与竞争边界

Pulse 每两个 CPU 周期推进一次计时器，序列周期为 `16*(period+1)` 个 CPU 周期。
四种 duty 使用 8 步数字序列。写高周期寄存器会重置序列相位并请求包络重启，但不重置计时器。
sweep 的负方向在 Pulse 1 使用额外减 1；即使 sweep 未启用，目标周期溢出仍可静音。

Triangle 的计时器每个 CPU 周期推进，序列周期为 `32*(period+1)`：

```text
15 14 13 ... 2 1 0 0 1 2 ... 13 14 15
```

这是一条 32 步、16 电平的阶梯序列，两个端点各停留两步。
线性计数器或长度计数器为零时仅停止相位推进，DAC 保持原值。写 `$400B` 也不重置相位。
周期 0/1 正常产生超声波阶梯，交给音频后级处理，不在声道内部硬静音或替换为常数。

Noise 使用 15-bit LFSR，bit 0 与 bit 1（长模式）或 bit 6（短模式）异或并送入 bit 14。
NTSC 周期表以 CPU 周期计，不再额外乘 2。写模式或周期不会重置 LFSR 或当前倒计时。

帧时钟采用以下 CPU 周期位置（复位释放后的首个 enable 为 cycle 1）：

| 模式 | quarter-frame | half-frame | 周期长度 |
| --- | --- | --- | --- |
| 4-step | 7457, 14913, 22371, 29829 | 14913, 29829 | 29830 |
| 5-step | 7457, 14913, 22371, 37281 | 14913, 37281 | 37282 |

4-step 在 29828、29829、29830 三个周期产生 IRQ 设置事件。
`$4017` 写入后延迟 3/4 个 CPU 周期重启序列，取决于 pulse/APU 相位；inhibit 写入立即清除 IRQ。
5-step 重启会触发 quarter/half，但相邻已有的帧时钟不会重复触发。

同一采样边沿先以旧寄存器值处理计时器和帧时钟，再应用寄存器写入：

- 非零且未 halt 的长度计数器在 half-frame 上递减时，重合的装载被忽略；零计数器可装载。
- halt 改动在当前 half-frame 之后生效。
- 包络/线性 reload 写入在后续 quarter-frame 消费。
- `$4015` disable 最终清空长度计数器；不会把 Triangle DAC 清零。
- status read 清除 frame IRQ；若与新的 IRQ 设置事件重合，设置事件优先；inhibit 写入优先清除。

以上是当前 CPU 边沿级模型。接入现有 CPU 后仍需用真实总线 trace 和测试 ROM 校准
半周期访问、复位及 IRQ 边界；当前并不宣称通过所有 2A03 硬件兼容性测试。

## 混音与 PCM

混音采用 NESdev 的两个非线性分支公式，离线生成整数查表：

```text
pulse = 95.88 / (8128/(p1+p2) + 100)
tnd   = 159.79 / (1/(t/8227 + n/12241 + d/22638) + 100)
```

输入和为零时该分支为零。分支分别量化到以 32767 为满量程的整数后相加。
TND 沿 `14*T+9*N+5*D` 的校准导纳轴使用 981 项查表，保留 `$4011` 对
Triangle/Noise 增益的非线性影响；对全部输入组合，相对于上式的最大 Q15 误差为
137（满幅的 0.42%）。这是现有模型的量化选择，不是本次存储压缩新增的误差。
它仍是经验模拟电路模型，不是某块主板的实测标定。

`NonlinearMixer` 使用一拍同步 ROM：TND 占两块 M9K，小 pulse 表保持逻辑实现，
两支在同一边沿取样。`mixed` 在复位时为零，第一个非复位边沿之后有效；它比
APU DAC debug 电平晚一个主时钟。DAC 寄存器只在 CPU enable 边沿改变，因此在
下一次 CPU enable 之前早已稳定。PCM 的 CPU 取样使能和输出期限保持不变。
仿真 DAC 日志延后存储以对齐查表结果，但记录的时间戳仍是原 DAC 事件边沿。

音频链路由 Scala/Chisel 生成，ROM 使用内联 SystemVerilog：

1. CPU 频率取样，三级 CIC /8，DC 增益归一化，抑制降采样镜像。
2. 128-tap Blackman 窗 sinc FIR，18 kHz 截止，64 分数相位间隔，18 位小数系数。
3. 主时钟相位累加器每次加 88、模 39375，产生精确平均 48 kHz 的采样期限。
4. 在期限后锁定历史窗口的指针，用一个乘加单元处理 128 taps。`pcmValid` 在对应期限后第 129 个主时钟出现，
   间隔为 447 或 448 个主时钟；滤波群延迟另外约 0.29 ms。
5. 90 Hz 一阶 DC blocker（内部保留 8 位小数）、饱和到 signed 16-bit PCM。

这是可综合的固定点音频后级，没有在仿真程序中生成波形或重采样。
滤波器是当前数字输出的设计选择，不是对某版 Famicom 模拟滤波器的逐元件复刻。
系数截断、CIC 通带衰减与分数相位量化均是已知近似。

FIR 的 `64 × 128 = 8192` 个系数按每 16 个 tap 分为八个同步 ROM bank，
各 bank 跨越全部 64 个 phases，宽度由实际系数自动推导，当前依次为
`8, 11, 13, 17, 17, 13, 11, 7` 位。读取后符号扩展回 20 位，所有系数、
phase/tap 数量、乘加运算及滤波频响不变。bank 选择与数据同拍寄存，禁用读取时
保持原输出；在 AX4010 上系数存储从 20 块 M9K 降至 14 块。
历史样本存入 `256 × 16 bit`
同步循环 RAM，不再移动 128 个样本或复制整组 snapshot。每次仅使用最近 128 个样本，
额外槽位防止 MAC 读取期间的新 CIC 写入覆盖旧窗口，并允许使用自然回绕的 8-bit 地址。
历史覆盖约 0.572 ms；256 槽的物理容量不增加滤波延迟，也不是声卡播放缓冲。
同步读提前一个主时钟发起，仍保持原来的 129 周期输出时刻。
复位只清空有效样本计数和控制状态，未填充的历史按零参与运算，RAM 本身不清零。

Scala 将 FIR 和 mixer 的定宽初始化常量直接写入生成的 `FirCoefficientRom.sv` 和
`MixerRom.sv`。仿真与 FPGA 使用相同 ROM 模块，不再需要板级 FIR 替代实现、
运行时 hex 文件或展开机器的绝对路径。生成 RTL 可直接在 Windows/WSL 之间使用。
音频 ROM 初始化不依赖 `ENABLE_INITIAL_MEM_`；其他生成模块仍沿用文件清单中的宏配置。

`pcmValid` 仅持续一个主时钟，没有 ready/backpressure。接收方必须接收每个样本；
I2S 或其他独立时钟音频设备应使用 FIFO/跨时钟接口，不能把这个带单周期抖动的使能当外部音频时钟。

## 验证与试听

```text
mise run check
mise run sim:apu
```

第二步需要 Verilator、C++ 编译器和 make；测试程序与文件处理全部使用 Scala。
音频仿真通过 `AudioSimulation.settings` 保留 ROM 的显式初始化：当前 firtool 会在
`$readmemh` 之后随机化内存，因此这些测试关闭内存随机化，仍保留寄存器随机化。
Windows 使用 WSL，在 WSL 内安装 mise 工具链后运行同一任务。
只运行快速 APU 状态机测试：`sbt "Sim/testOnly famisoc.sim.ApuCoreSpec"`。
`Sim` 是独立 sbt 配置，源码位于 `src/sim/scala`；普通 `sbt test` 不启动原生仿真器。

Scala 检查展开、混音量化和所有 FIR 相位的 DC 增益及阻带。
`FirCoefficientStorageSpec` 检查八个 bank 精确重建全部系数；`FirCoefficientsSpec`
检查所有地址的一拍读、符号扩展、跨 bank 选择和禁用保持。`AudioEquivalenceSpec`
比较同步 mixer 与旧组合查表在 3/12 时钟采样间隔下的输入一致性，并在真实
APU/PCM 上逐样本比较寄存器写入、DMC DMA/IRQ 与 warm reset 前后的 PCM 和期限。
ChiselSim 驱动 Verilator 对生成的 RTL 验证帧时间线、3/4 周期写延迟、IRQ、长度装载竞争、
Pulse duty/周期/sweep、包络、Triangle 32 步/保持/超声波、Noise 两种模式全部 16 个周期及 open bus。
独立 PCM 测试检查每个样本的绝对主时钟位置、DC 衰减、1 kHz 通带及 30 kHz 混叠抑制，
并在循环 RAM 多次回绕、MAC 正在运算时复位，验证输出与冷启动逐样本一致。

默认试听 `generated/audio/apu-demo.wav` 为 1 秒，依次包含 Pulse 1、Pulse 2、Triangle、Noise、
四声道混音，再改变 `$4011` 电平。`apu-demo-dac.csv` 记录 DAC 变化后的 CPU/master 时间戳，
可直接观察 Triangle 的原始阶梯，不受输出低通滤波影响。

Scala 渲染入口接受外部寄存器 trace（CPU 周期从 1 开始，严格递增，地址/数据为十六进制）；
在已激活 mise 的终端运行：

```text
sbt "Sim/runMain famisoc.sim.AudioRender examples/triangle.csv 48000 generated/audio/trace-triangle"
```

位置参数依次为 trace 文件、样本数（默认 48000）和输出路径前缀（默认 `generated/audio/trace`）。
不传参数则渲染内置 demo，也可运行 `mise run audio`。
trace 行格式为 `cpu_cycle,W,address,data` 或 `cpu_cycle,R,address,expected,mask`；mask 可省略，默认 FF。
读取比较只检查 APU 实际驱动的位。`examples/triangle.csv` 演示 220 Hz Triangle 与半秒后关闭。
该命令生成 `generated/audio/trace-triangle.wav`、同名 `.s16le` 以及 `trace-triangle-dac.csv`。
WAV 只是 Scala 对 RTL 已产生的 PCM 字节加文件头，不额外处理声音。
仿真专用的 Chisel 采集 RAM 保存 PCM、DAC 及原始时钟时间戳，Scala 分批读取并检查溢出；
这允许批量推进时钟，同时保留每个 DAC 跳变和 PCM 样本。采集逻辑不进入生产 RTL，
也不暂停 DUT。每个样本仍检查绝对时钟期限和非线性混音值。

## 参考

- [NESdev APU](https://www.nesdev.org/wiki/APU)
- [Pulse](https://www.nesdev.org/wiki/APU_Pulse)、[Sweep](https://www.nesdev.org/wiki/APU_Sweep)
- [Triangle](https://www.nesdev.org/wiki/APU_Triangle)、[Noise](https://www.nesdev.org/wiki/APU_Noise)
- [Frame counter](https://www.nesdev.org/wiki/APU_Frame_Counter)、[Length counter](https://www.nesdev.org/wiki/APU_Length_Counter)
- [Envelope](https://www.nesdev.org/wiki/APU_Envelope)、[Mixer](https://www.nesdev.org/wiki/APU_Mixer)
- [Mesen2 的 APU 实现](https://github.com/SourMesen/Mesen2/tree/master/Core/NES/APU)，用于核对周期和竞争语义；本项目硬件为独立实现。
