# AX4010 FPGA 资源调查 — 2026-09-27

实施结果：三项优化已落地，正式生成 RTL 的完整 Quartus fit 为 **8,328 LE、35 M9K**，比原始基线节省 **958 LE、4 M9K**，剩余 **1,992 LE、11 M9K**。这给基础 mapper、手柄和 SD 留出了更多空间；仍需设计并验证共享 SDRAM 的最坏访问延迟，不能据此承诺所有 mapper 和扩展音源同时装入。

调查基线为 `f7431c1` 工作树、现存生成 RTL，以及同日 22:31 的完整 Quartus Prime Lite 25.1 报告。先前实验使用该 RTL 的隔离副本；下文保留当时的测量和验证边界，正式实现结果见最后一节。资源数字、报告路径与 SHA-256 保存在 [测量记录](fpga-resource-audit-2026-09-27.json)。完整实验产物在本地忽略目录 `build/ax4010/resource-audit/`，不随本文进入 Git。本次没有烧写板卡。

## 调查时的基线容量与热点

数据来自归档的 `build/ax4010/resource-audit/baseline/output_files/famisoc_ax4010.fit.rpt`，不是 map 阶段的估算。

| 资源 | 使用 / 容量 | 剩余 |
| --- | ---: | ---: |
| Logic elements | 9,286 / 10,320，90% | 1,034 |
| M9K 物理块 | 39 / 46，85% | 7 |
| 有效 memory bits | 282,112 / 423,936，67% | 不能直接换算成可新增 RAM |
| 9-bit multiplier elements | 20 / 46，43% | 26；当前使用相当于 10 个 18×18 |
| PLL | 2 / 2 | 0 |
| I/O pins | 64 / 180 | 116，实际受板级接线和 bank 限制 |

633/645 个 LAB 部分或全部被使用，说明布局已较分散；不能把“98% LAB”直接解释成只剩 2% LE。原设计所有 STA corners 通过，最差 setup/hold slack 为 1.648/0.140 ns。扩展不能只看能否综合，还要持续检查布线与时序。

M9K 有固定深度、宽度、端口配置，并不是可任意切割的 SRAM 池；参见 [Cyclone IV Memory Blocks 手册](https://www.intel.com/programmable/technical-pdfs/654744.pdf)。一个独立 8 KiB、8-bit 的 CHR RAM 通常就需要 8 块 M9K，已超过当前 7 块余量。

| 主要模块 | Fitter hierarchy logic cells | M9K | 说明 |
| --- | ---: | ---: | --- |
| CPU | 1,751 | 0 | 其中 ALU 98、decoder 100 |
| PPU | 3,071 | 4 | palette 独占 315 LC/192 registers；primary OAM 占 4 块 |
| APU 声道/时序核心 | 918 | 0 | 保留 NES 行为的必要逻辑 |
| 非线性 mixer | 1,053 | 0 | 大异步查表，优先优化 |
| PCM 后处理 | 1,159 | 21 | FIR 系数 20 块、history 1 块；含 205 LC divider |
| CPU bus / RAM | 263 | 2 | 2 KiB CPU RAM 已在块 RAM |
| CPU DMA | 163 | 0 | 含 OAM/DMC 仲裁 |
| VGA / SDRAM / CDC FIFO | 795 | 2 | 已相当紧凑 |
| Boot PRG / CHR / CIRAM | 16 | 10 | PRG/CHR 各 4 块，CIRAM 2 块 |

Hierarchy LC 统计存在跨层共享，表中各项不可直接求和作为全局 LE。旧的 61% 资源记录不代表本次实现。Boot 接入占用额外 RAM，也让原先固定输入下可裁剪的 CPU/PPU 路径成为实际逻辑，不能将全部增长归咎于 Boot ROM 本身。

## 已做的隔离综合实验

下表单项实验分别修改原始基线，最后一行组合实验同时应用分 bank FIR、PPU 分组、pulse 保留逻辑的同步 mixer；全部使用相同器件、板级约束和完整 Quartus compile。单项节省不能简单相加；FIR 两种方案是互斥替代，组合收益不能与单项重复计算。

| 实验 | Fitted LE | M9K | 相对基线 | 验证边界 |
| --- | ---: | ---: | --- | --- |
| 原始设计 | 9,286 | 39 | — | 已有完整 fit/STA |
| FIR 系数 20 → 17 位 | 9,294 | 36 | +8 LE、−3 M9K | 系数精确、单周期接口不变 |
| FIR 按 tap 分成 8 个不同宽度的 bank | 9,378 | 33 | +92 LE、−6 M9K | 系数精确，增加选 bank 的逻辑 |
| PPU 衰减计数器显式合并为三组 | 9,170 | 39 | −116 LE、−84 registers | 按组相同状态递推；未运行完整 PPU 回归 |
| Mixer 同步 ROM 初版 | 8,305 | 42 | −981 LE、+3 M9K | 增加一个 master clock 延迟，需对齐采样和回归 |
| Mixer 同步 ROM，pulse 表保留逻辑 | 8,351 | 41 | −935 LE、+2 M9K | 更适合 M9K 紧张的当前器件，同样需音频回归 |
| 上述三项组合 | **8,270** | **35** | **−1,016 LE、−4 M9K** | 实际合并 fit；保留 mixer 延迟验证边界 |

这些实验的 setup/hold 均通过；对应最差 setup/hold：17-bit FIR 为 1.648/0.140 ns，分 bank FIR 为 1.648/0.119 ns，PPU 分组为 1.648/0.141 ns，mixer 初版为 1.648/0.145 ns，pulse 保留逻辑版为 1.648/0.140 ns。

组合实验使用 80% LE、76% M9K，留下 **2,050 LE、11 块 M9K**；DSP/PLL 仍为 20/46、2/2。最差 setup/hold 为 1.648/0.142 ns，LAB 使用数从 633 降至 590。已经证明这些结构优化能同时放入器件，但尚未证明完整音频/游戏行为等价，也没有新增 SD/mapper 功能。组合脚本为 `probe-mixer-rom.ps1 -Combined`，依赖前两个探针准备好的本地 RTL。

### FIR：无需降低音质就能回收存储

`src/main/scala/famisoc/apu/Audio.scala` 生成 64 phases × 128 taps 的 8,192 个系数。当前 `ax4010_fir_rom.v` 全部按 20 位存储，实际范围只有 **−8,521 到 42,182**，17 位有符号数即可精确表示。

进一步每 16 个连续 tap 分一组，组内跨越全部 64 phases，所需宽度依次为 `8, 11, 13, 17, 17, 13, 11, 7`。各组 1,024 项，实测合计 14 块 M9K，原系数表为 20 块。读取地址拆成 `{phase, tap低4位}`，bank 为 tap 高三位；bank 选择与数据同拍寄存，输出仍符号扩展至 20 位，enable 关闭时保持结果。

两个 FIR 探针都验证了全部系数编码/解码，并用 WSL Verilator 分别检查了 16,384 次读取和 16,384 次禁用保持：顺序遍历全部地址，再按置换顺序遍历全部地址，覆盖任意跨 bank 跳转。均通过。没有改 taps、phases、截止频率、系数量化值或 MAC 运算，因此没有使用降低滤波质量换空间的方案。

探针的 hex 初始化会产生按字面量宽度截断的 Quartus warning；舍弃位为零，符号由显式扩展恢复，逐项比较已覆盖。落地时宜生成精确 WIDTH 的 MIF/二进制初始化以去掉这些噪声，不能靠屏蔽 warning 替代检查。

可复现脚本：`prepare-fir17.ps1`、`prepare-fir-banked.ps1`、`verify-fir.py`；前两者准备隔离工程，随后在相应目录运行 `quartus_sh --flow compile famisoc_ax4010`。`verify-fir.py` 在 WSL/Linux 下运行。

### Mixer：用少量 M9K 换回约一千 LE

当前 TND 查表为 981×16 的 `VecInit` 异步组合选择，并没有推断成块 ROM。初版探针把它变为同步 M9K ROM，并将 pulse 路径寄存到同一拍；Quartus 又把小 pulse 表自动识别成 ROM，所以初版实际增加 3 块 M9K。第二版用 `ramstyle="logic"` 保留很小的 pulse 表，整个 mixer 成为 95 LC/2 M9K，整板省下 935 LE。两个版本确认大部分 1,053 LC 能被回收。脚本为 `probe-mixer-rom.ps1`。

用 WSL Verilator 将原组合 mixer 与新同步 mixer 对比，枚举全部 31 个 pulse sum ×16 triangle ×16 noise ×128 DMC，共 **1,015,808** 种组合，检查下一时钟结果和时钟间输出保持，全部通过。`verify-mixer.py` 和 `mixer-verify/result.log` 保存在探针目录。

这是资源可行性原型，尚不是可以直接替换的整机等价实现。查表值与单周期延迟已验证，但还必须明确 `io.mixed` 的新延迟、CPU enable 边沿取样以及复位/启动时的有效性，并通过 PCM 差分、音频频谱和 APU 回归。不能把“整板 fit 和 STA 通过”或“所有查表输入通过”当作完整音频行为验证。

### PPU：计数器合并是可明确论证的优化

`PpuCore.scala` 为八个 open-bus 位各配置 21-bit 衰减计数器，但刷新事件只有三组：bits 0–4、bit 5、bits 6–7。组内复位值、递减 enable 和刷新条件完全相同。当前 Quartus 仅自行合并 bits 6–7；显式只保留三组消除了另外四个计数器。

探针将本地生成 RTL 中 bits 1–4 alias 到 bit 0、bit 7 alias 到 bit 6。省下 116 LE 和 84 registers。正式改动应在 Chisel 源码完成，并运行 PPU/open-bus 回归。脚本为 `ppu-age/run-probe.ps1`。

## 下一批优化，尚未证明综合收益

1. **PCM phase divider。** 当前除以 132 的组合电路占 205 LC。利用每 12 master clocks 一个 CPU enable 的现有契约，可维护 CIC sample age 的商/余数，或缩小算术宽度。必须覆盖 phase endpoint、reset、decimate 与 request 同拍，不应直接换近似除法。它比重写整个 CPU 更适合作为下一步。
2. **Palette RAM。** PPU 的 32×6 palette 目前为 315 LC/192 registers，两个异步读使它留在逻辑中。可研究一块 M9K、CPU/pixel 两端口和利用四个 master clocks/PPU dot 的访问排程；但 CPU palette 读、渲染取色和读写碰撞必须保留。315 是整个现有模块成本，不是已证明可全部省下的数字。
3. **Primary OAM 端口几何。** 32×64、带 byte enable 的 true-dual-port RAM 只有 2,048 有效 bits，却占 4 块 M9K。改窄并分时处理整行 corruption/refresh 有机会降至 1–2 块，但需要重排两个读口和写操作，不能仅改变 primitive 参数。
4. **Secondary OAM 写入 mux。** 32×8 register array 有多个动态写入口，综合报告显示各字节重复宽 mux。先合并可共享的 clear/evaluation 数据选择；正常写和 corruption 可能同时写不同地址，不能用全局优先写悄悄丢掉其中一个。
5. **Boot ROM 常量页。** 已有 1 KiB page 去重，把 16 KiB PRG/8 KiB CHR 各压为 4 KiB 物理 ROM，不能再按原始容量估算收益。当前 CHR 物理页中还有零填充，PRG 也有 FF filler 和稀疏 vectors，可进一步用常量 bypass/稀疏译码换出少量 M9K。另一个方向是游戏模式复用 Boot RAM，但需要返回菜单时的恢复机制。
6. **CPU 更新 mux。** CPU 本体有大型 PC/SP/寄存器更新 mux；统一 `executeRead`、PC increment/load 等候选数据可能有收益。decoder 只占 100 LC，ALU 只占 98 LC，优先级低于音频和 PPU。非官方指令、中断、dummy access、DMA 边界都需要回归。
7. **DSP 位宽。** FIR 乘法和 40-bit DC blocker 分别占 3、7 个 18×18 单元。显式有符号窄乘法或常数移位加减可能减少 DSP，但当前瓶颈是 LE/M9K。若增加大量 LE 换 DSP，方向可能相反。
8. **VGA palette 共用。** 主画面和诊断图分别实例化 palette，诊断那份占 81 LC；先选输入色号再查表可能避免重复。整个视频模块只有 795 LC/2 M9K，不宜先大改 framebuffer 来节省逻辑。

不建议删除 debug XOR 来制造资源下降：`ax4010_top.sv` 用它保留完整 CPU/APU/PPU，删掉后可能裁掉当前无音频输出或固定 Boot 配置未使用的功能。也不建议把 sprite fetch 的各 slot 状态贸然标量化，渲染中途开关会暴露旧 slot 状态。

## 扩展需要多少余量

以下是设计预留区间，不是综合结果，不包含各 mapper 的游戏存储容量；不能把它们当作准确预测逐项相加。

| 功能 | 初始 LE 预算 | M9K/其他约束 |
| --- | ---: | --- |
| 两只标准串行手柄 | 50–150 | 同步/扫描逻辑，无 M9K；不包含 USB Host |
| NROM/UxROM/CNROM/AxROM 共享 bank 译码 | 数十至约 150 | 大容量 PRG/CHR 另算 |
| MMC1 / MMC3 | 每类约 100–400 | IRQ/PPU 地址观察、RAM 另算 |
| SPI + MMIO + 简单 SD DMA | 200–500 | 扇区缓冲约 1–2 M9K |
| SDRAM 仲裁、CDC、请求队列/小缓存 | 数百至约千级 | 依延迟方案可能需要数块 M9K |
| MMC5、VRC7、N163 等复杂扩展 | 应逐个综合 | 扩展音源、额外 RAM 和 PPU 行为另立预算 |

手柄的 `ControllerPorts.scala` 已有实现，核心状态只有 26 bits；板级尚未接入。mapper 不应全部复制独立的通用存储后端，宜共用 PRG/CHR 地址翻译与 RAM 服务。运行时 `mapper_id` 或 clock enable 不会把已综合的其他 mapper 电路变成零面积。MMC5 等的额外图形逻辑和音源确实超出普通 bank 译码范围，功能边界参见 [MMC5 开发文档](https://www.nesdev.org/wiki/MMC5) 与 [MMC5 audio](https://www.nesdev.org/wiki/MMC5_audio)。

第一阶段可按 **1,500–2,500 LE、6–12 M9K** 为基础 mapper 集合、SD 与卡带桥接留空间；这个区间用于规划后续分阶段综合，不是“保证全部能装下”。当前 1,034 LE/7 M9K 的余量偏紧；复杂扩展音源不在该预算中。

## SD 与卡带内存的关键是最坏延迟

板载 SDRAM 为 32 MiB，两页 framebuffer 共 240 KiB，仅占约 0.73%。50.4 MHz ×16-bit 原始带宽为 100.8 MB/s，按每秒完整写/读各 60 帧估计 framebuffer payload 约 14.75 MB/s。容量和平均 payload 带宽都有余量，但这些数字不包含命令、刷新、仲裁与 bank 切换开销。

当前 `ax4010_sdram.sv` 仅接受 17-bit 字地址，bank 固定为零，数据有效宽度只有 9 bits，并以 256 words 一次完整 burst 服务视频。纯数据阶段就占 **5.08 µs**。相比之下 CPU 周期约 559 ns，当前 prepare→accept 约 279 ns；PPU dot 约 186 ns，正常外部读取每两个 dots 一次。CPU PPUDATA 覆盖渲染地址时甚至可能更晚才得到最终地址。现有 CPU/PPU 外部端口没有任意等待的 ready/response 协议。

因此不能仅把游戏 ROM 装进 SDRAM，再把当前视频 SDRAM 端口接到 CPU/PPU。建议：

1. 把 SDRAM 控制器从 video 内部提升为共享服务，扩展完整地址、16-bit 数据与 byte enable。
2. CPU/PPU 服务优先，framebuffer 改短且有最长等待保证的 burst，SD DMA 在游戏运行时最低优先。重新计算 refresh 与 scanline 预取边界。
3. 明确提前请求、返回锁存和截止时间。缓存要覆盖 bank switch 后首读、CHR-RAM 写后读、DMC/OAM DMA，不能靠平均命中率隐藏不满足的时限。
4. 若 50.4 MHz 无法覆盖最坏延迟，再评估提高 SDRAM 时钟及相关时钟域设计；需要重新 STA、CDC 和板测。现有两个 PLL 已用满，新增接口尽量用已有时钟的 enable/输出分频。
5. CPU RAM、CIRAM、OAM 保留片内；PRG/CHR 内容与游戏 RAM 放外部 SDRAM或复用片内缓存。不要为每种 mapper 独立预留一份大 BRAM。
6. SD 用 SPI 引擎与块传输硬件，FAT 目录/文件解析由已有 6502 Boot 固件执行，避免再加软核 CPU 和硬件文件系统。SDHC/SDXC 的 512-byte block 与 SPI 命令模式可查 [SD Association Physical Layer Specification](https://www.sdcard.org/cms/wp-content/themes/sdcard-org/dl.php?f=Part1_Physical_Layer_Simplified_Specification_Ver5.10.pdf)。加载阶段仍要服务菜单的视频、CPU/CHR 读取；切换游戏前完成初始化。游戏模式关闭管理 MMIO，Boot ROM 变大时同步评估其存储布局。

另一个接口缺口是 `FamiSoC.scala` 目前将 CPU IRQ 直接接 APU IRQ，没有 mapper IRQ 输入；MMC3 等需要补 IRQ 合并及准确的 PPU A12 观察时序。这是功能边界，不能只增加 bank 寄存器就宣布支持。参见 [MMC3 开发文档](https://www.nesdev.org/wiki/Programming_MMC3) 与 [MMC3 硬件行为](https://www.nesdev.org/wiki/MMC3)。

## 建议实施顺序与验收

先落地 FIR 精确压缩、PPU 三组计数器，再完成同步 mixer 的时序契约和音频差分；下一批处理 phase divider、palette 与 Boot/OAM 的 RAM 布局。以常用 mapper 为目标，争取先将基础系统压到约 75% LE，并留下约 10–12 块 M9K；这是目标而非本次已完成结果。

随后先定义并验证卡带 SDRAM 最坏延迟，再接标准手柄、基本 mapper、SD 固件加载，最后逐项加入 MMC3 IRQ 和复杂扩展。每批都保留 map/fit/STA 数字；存储改动跑 byte-exact/mirroring/collision 测试，CPU/PPU 改动跑现有回归及 AccuracyCoin，音频改动跑 PCM 差分与频响测试，SDRAM 改动跑 refresh、满负载延迟与板级视频检查。

以上为调查阶段的建议与边界，后续三项生产实现和验证记录如下。

## 三项优化的正式实现与验证

正式实现直接修改 Chisel 源码，重新生成 console/native RTL，并完成 Quartus 全流程。最终数字与隔离原型的 8,270 LE 有所不同，以本节正式报告为准。

| 资源 | 原始基线 | 正式实现 | 剩余 |
| --- | ---: | ---: | ---: |
| LE | 9,286 | **8,328** | **1,992 / 10,320** |
| M9K | 39 | **35** | **11 / 46** |
| Memory bits | 282,112 | 233,984 | 物理分配以 M9K 为准 |
| Registers | 2,757 | 2,691 | — |
| DSP9 | 20 | 20 | 26 / 46 |
| PLL | 2 | 2 | 0 / 2 |

598/645 个 LAB 部分或全部被使用。三个 STA corners 的 setup、hold、recovery、removal 和 minimum pulse width 均通过，TNS 全部为零；最差 setup/hold 为 **1.648/0.152 ns**，未约束时钟和输入/输出路径均为零。FIR 系数占 14 块 M9K，TND mixer 占 2 块；整板净回收 4 块。

实现要点：

- `FirCoefficients.scala` 从原始系数自动推导八个 bank 的有符号位宽，以精确宽度的二进制常量嵌入生成 RTL。输出仍为 20-bit，一拍读取，关闭 enable 时保持。所有 8,192 项与原值一致，滤波器参数、MAC 与量化保持不变。
- `PpuCore.scala` 将 open-bus age 从八个计数器改成 bits 0–4、bit 5、bits 6–7 三组，保留按 PPU enable 衰减以及各类读写刷新条件。
- `MixerRom.scala` 将 TND 表放入同步 M9K，pulse 表保留逻辑，输出延后一拍。APU DAC 只在 CPU enable 更新，因而板级 12 拍及原生模拟器 3 拍节奏的 CPU 边沿仍读取相同值。PCM enable 与输出时刻保持不变；复位期间混音输出为零。
- 仿真采集器对齐 DAC 数值和混音结果，同时保留原始事件时间戳。console、native、板级仿真共享生成 ROM；移除旧板级 FIR 包装和 `pcm-fir.hex` 依赖，QSF/filelist 同步更新。

验证记录和完整日志在 `build/ax4010/resource-audit/`：

- `implementation-build.log` / `implementation-verified.log`：依赖锁检查、编译、6 项静态测试、console/native RTL 生成；全部 FIR 系数的一拍读取及禁用保持验证；3/12 拍 mixer 差分；五声道、DMC DMA、在途 FIR 复位场景的逐 PCM 值和 deadline 差分；PCM 数值/频响、APU 事件回放、SoC bus 集成回归。30 kHz 输入相对 1 kHz 的抑制为 80.10 dB，48 kHz deadline 和 129 master clocks 延迟保持不变。
- `implementation-audio-tail.log`：9 月 28 日完成最后一轮 2 项音频导出回归，验证排空 mixer/recorder 两拍延迟后仍导出准确的 PCM 数量，结束边界的最后一次 DAC 变化不丢失，原始时间戳不变且不纳入区间外事件。
- `implementation-sim.log`：6 项 PPU 回归通过，包括真实 1,786,840-dot 衰减边界、enable 停顿、饱和和部分刷新。该首轮运行的 FIR 相关测试曾因 Verilator 拒绝隐式符号扩展失败，改成显式扩展后在 `implementation-verified.log` 全部通过。
- `implementation-scripts.log`：12 项 Python 脚本测试通过。
- `implementation-boot.log`：实际板级内存桥与生成 CPU/PPU 的启动仿真通过，覆盖全部 PRG/CHR bytes、镜像、写保护、保留 RAM 的 warm reset，以及 8 帧 / 491,520 个菜单像素。
- `implementation-native-model.log` / `implementation-native-app.log` / `implementation-native-test.log`：Windows 原生模型与应用重建、Zig 测试及 native integration self-test 通过。
- `generated/accuracycoin-resource-optimization/report.json`：AccuracyCoin 第 17 页 PPU Behavior 的 5 项全部 PASS，包括 PPU I/O open bus；本轮没有运行全部 22 页。
- `production-quartus.log`：完整 Quartus compile 成功。正式报告归档于 `production/output_files/`，记录 SHA-256。

尚未烧写或板测新的 bitstream；新增手柄、mapper、SD 功能及它们的资源/最坏延迟验证不属于这三项实现。
