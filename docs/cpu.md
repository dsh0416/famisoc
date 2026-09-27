# 2A03 CPU 与 OAM DMA

`Cpu6502` 是按 CPU 总线周期推进的 NMOS 6502 核。它实现全部官方 opcode 与寻址模式、
二进制 ADC/SBC、页跨越附加周期、分支 dummy read、读改写双写、6502 间接 JMP 页内回绕、
栈、RESET、IRQ、边沿锁存 NMI 和 KIL 停机。2A03 不含十进制运算电路，因此 D 标志仍可由
SED/CLD 和栈操作读写，但不会改变 ADC/SBC。非官方指令包含复合 RMW、LAX/SAX、立即数运算、
高字节存储及其跨页/DMA 行为，NOP 保留各自的长度、寻址和 dummy read；十二个 KIL opcode 会停机直到复位。
IRQ/NMI 在指令周期中采样，NMI 可在 BRK/IRQ 推栈期间改选中断向量。

CPU 在每个周期持续给出一笔请求。`CpuBus` 在半周期准备边沿锁存请求，在 CPU enable 边沿
返回读数据并产生设备副作用。OAM DMA 获得总线时只屏蔽 CPU 的 accept，CPU 寄存器与微状态
保持不变，APU/PPU 时基继续推进。

写 `$4014` 后，`OamDma` 等待下一个读周期接管总线，连续写入仍可更新页号。它先执行 halt 周期；根据开始时 CPU 周期
奇偶性增加一个对齐周期，然后从 `$xx00–$xxFF` 逐字节读取并写到 `$2004`。因此 DMA 包含
256 个读周期和 256 个写周期，CPU 总停顿为 513 或 514 个周期。
`CpuDma` 统一仲裁 OAM 与 DMC 请求：DMC 取数优先，halt/dummy/alignment 可与 OAM 重叠，
同时保留被重复读取地址的外设副作用及 DMC 显式/隐式中止行为。

`CpuDebug` 暴露 PC、A/X/Y/S/P、最近 opcode、指令取指 `sync` 和 `jammed`，只用于验证和板级
可观测性，不参与执行。

## 逐指令验证

在已安装 Verilator、g++、make 的 Linux/WSL 中执行 `mise run sim:cpu`。
`CpuInstructionSpec` 对全部 **151 个官方 opcode** 运行固定的 9664 组独立向量，
另用 `CpuEdgeVectors` 的 17 组定向用例补充比较、RMW、零页/栈回绕、间接 JMP、
反向分支跨页和 D 标志边界，共 9681 组。
测试已纳入 `mise run sim`，CI 会执行；`mise run check` 只编译仿真代码，不执行动态仿真。

向量来自 [SingleStepTests 的 NES 6502 数据集](https://github.com/SingleStepTests/65x02/tree/2f6980a2d95757486c7bee24355c360e40e2a224/nes6502)，
固定提交 `2f6980a2d95757486c7bee24355c360e40e2a224`，每个 opcode 取前 64 组。
数据和 MIT 许可随仓库保存；运行测试不需要网络。`scripts/import_cpu_vectors.py` 可复现此子集。

测试专用子类在取指前注入 PC/A/X/Y/S/P；这些端口不进入产品 RTL。每组检查：

- 每个周期的地址、读写方向、读/写数据和 SYNC，包含 dummy read 和 RMW 旧值/新值双写。
- 指令结束的精确周期数以及 PC/A/X/Y/S/P，含未被该指令修改的标志位。
- 实际写操作更新后的 RAM；读取来自初始 RAM 和 DUT 的真实写入，不用预期 trace 充当数据源。

覆盖断言确保八种分支均有不跳转、同页跳转和跨页跳转，索引读取有跨页/不跨页情况，
ADC/SBC 含 D=1 的向量。失败信息提供 opcode、向量序号、名称和具体周期/寄存器差异。
B/U 在寄存器 P 比较时按硬件语义规范化，推栈数据仍逐位严格检查。

`CpuSpec` 另检查 ALU、复位向量、连续程序的 JSR/RTS/栈和 OAM DMA 的两种长度。
本轮逐指令向量不覆盖非法 opcode、中断输入的采样边界、DMA 仲裁或 SoC 地址映射，
也不等同于跑完上游每 opcode 的全部 10000 组测试或游戏兼容性验证。
这些边界另由 [AccuracyCoin 原生 RTL 回归](accuracycoin.md) 检查。
