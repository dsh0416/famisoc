# AccuracyCoin 准确性测试

[AccuracyCoin](https://github.com/100thCoin/AccuracyCoin) 是面向 NTSC RP2A03G / RP2C02G 的 NROM 测试集。
此处固定上游提交 `673ef550db296136d52229961e7d39366116882a`，含 144 项有判定的测试及 5 项 DRAW 信息展示。
ROM、汇编源码、说明和 MIT 许可证下载到忽略的 `build/accuracycoin/`，逐个验证 SHA-256；不提交第三方二进制。

```text
mise run accuracycoin:test
```

这会构建当前源码的无 PGO 原生模拟器，再通过已有 C ABI 无窗口运行 ROM。
默认扫描全部 22 页，每页最多运行 1800 个 PPU 帧；启动和菜单导航时间不计入该预算。
VBlank Timing 页正常完成约需 1500 帧，旧的 600 帧预算不足。
输出位于 `generated/accuracycoin/`：`report.json`、`report.md`，以及每页的 PNG、菜单文本、原始 VRAM 和 CPU RAM 快照。
每完成一页就保存报告并打印进度。截图取自 RTL 实际输出像素，文字判定取自无副作用的 VRAM 检查接口。

只重跑指定页面或使用更长预算：

```text
mise run accuracycoin:test -- --pages 1 2 14 17 --max-frames 1800
mise run accuracycoin:test -- --console nes --output generated/accuracycoin-nes --require-pass
mise run accuracycoin:existing -- --pages 18 --max-frames 3600 --output generated/accuracycoin-vblank
mise run accuracycoin:existing -- --test TEST_2004_Stress --output generated/accuracycoin-oam
```

`accuracycoin:existing` 不构建，调用者需确保模型与待测源码一致；报告记录模型 DLL/SO 的 SHA-256、Git HEAD 和工作区状态。
`--test` 通过菜单选择单个汇编测试入口，适合保存不会被后续测试覆盖的 RAM 诊断数据。
`--console famicom` 为默认机型。`--console nes` 改用 NES-001 的手柄时钟和复位接线。
第 14 页两种机型的测试都可以通过，需核对页尾的 `LIKE FAMICOM` 或 `LIKE NES`。
`--model PATH` 可选择事先复制的 DLL/SO，对比不同版本，或在旧模型运行期间构建新版本。
默认命令完成记录即成功退出，即使 ROM 返回 FAIL。需要作为准确性门禁时添加 `--require-pass`，
只要所选页出现 FAIL、SKIP、TIMEOUT、JAM、NOT_RUN 或 UNREADABLE 就返回非零；工具本身出错也返回非零。
DRAW 不计为通过，也不参与门禁。

脚本每页创建全新模型，经手柄左右键切页，在页标题按 A 运行整页。
不修改 ROM、不注入 CPU RAM、不绕过测试前置检查。连续两次采样的最终判定一致后保存结果。
卡死或超时时，保留此前结果，将正在执行的项目记为 JAM/TIMEOUT，后续尚未执行的项目记为 NOT_RUN，然后重新上电运行下一页。
画面损坏或名称不匹配时记为 UNREADABLE，不能据此断言具体测试失败。
第 16 页仅保存 DRAW 菜单，不执行五项信息展示。

当前是**逐页独立执行**的基线，和一次按 Start 连续跑完整 ROM 的状态历史不同。
测试之间可能有前置依赖；FAIL 错误码须结合固定版本的 README 和汇编源码解释，不能将每个失败都当成独立硬件缺陷。
超时仅表示在给定预算内未完成，不等价于 ROM 返回 FAIL。
部分通过行为的蓝色变体编号通过精灵显示，JSON 不解码它们，需查看截图。

`accuracycoin:test` 使用整机模型 `NativeConsole`，其中 CPU/APU/PPU 来自 RTL，每 PPU dot 推进一个仿真时钟，
CPU RAM 使用模拟用异步接口。结果不代表严格主时钟、FPGA 同步总线或 AX4010 实板已通过。
CPU 已实现非官方指令及其总线访问，APU 包含 DMC 播放、取数、IRQ 和与 OAM DMA 的仲裁。
PPU 包含逐 dot 的主/次级 OAM 评估、取数地址锁存、渲染期间寄存器访问及 NMI 时序。
这些实现仍需通过下方的可复现测试评估；测试通过不等于覆盖了所有芯片行为。

在同一整机 RTL 后端交互查看原始 ROM。

```text
mise run accuracycoin:fetch
mise run native:rtl:run -- --rom build/accuracycoin/AccuracyCoin.nes
```

方向键移动；Z = A（运行一项或整页），X = B（标记跳过），Enter = Start（在页标题运行全部），右 Shift = Select（调试信息）。
完整错误码说明在下载的 `build/accuracycoin/README.md` 中。

## 主时钟与模拟器差分

`mise run native:timing` 使用同一批合成 ROM 测试 `FamiConsole` 和整机 RTL、分区 RTL、
实时 C++ PPU 三个原生后端。主时钟侧需要 Verilator，Windows 通过 WSL 调用。
启动后第一次 VBlank 位于 (241,1)。测试组合三种初始偏移、两个采样位置和三个相邻 CPU 周期，
逐项核对 `LDA $2002` 的结果、寄存器、PC 和光栅位置。默认相位下，按从零开始的 CPU 周期编号，
第 27393、27394、27395 周期分别读到 `$00`、`$00`、`$80`。

另外四组测试组合 APU 首周期奇偶和 DMC 分频器初值，启动 DMC、等待预热、打开渲染和 NMI，
再触发 OAM DMA。对照主时钟的混音电平及 `$FFFA` 读取周期，核对原生采样记录和中断服务入口。
两种主机的上电预置、手柄连读和软复位在三个原生后端分别检查。该组测试与 AccuracyCoin 逐页回归独立。

## 2026-12-23 时序与上电回归

Windows x64 无 PGO 模型逐页运行全部 22 页。三个组合分别是 Famicom 整机 RTL、
Famicom 实时后端和 NES-001 实时后端。每组均为 **144 PASS，5 项 DRAW 未执行**。
两个 Famicom 后端共 22 页的截图、菜单文本、VRAM 与 CPU RAM 快照共 88 个文件逐字节一致。
实时后端切换主机后，差异仅出现在第 13 和 14 页，两个页面的手柄连读说明都随机型变化。
第 22 页均识别到 `COMPOSITE PPU DETECTED`。主时钟 RTL 的验证范围见上面的合成 ROM 差分。

## 2026-09-27 修复后复测

全部 22 页完成：**144 PASS，0 FAIL，0 TIMEOUT，0 NOT_RUN；另有 5 DRAW 信息展示未执行**。
相比首轮的 24 PASS、116 FAIL 和 4 项未获得判定，全部有判定的项目现已通过。
报告位于 [`generated/accuracycoin-2c02-final/report.md`](../generated/accuracycoin-2c02-final/report.md)，
逐项 JSON、截图、VRAM 和 CPU RAM 快照在同一目录；原始基线仍保留在 `generated/accuracycoin/`。

最终模型 SHA-256：`10aca5f686593eb9e7b9113288aee1b48462edbe3190e97e12bd56823ac2e4b2`。
本轮使用相同模型和脚本，分别执行 1–12、13–18、19–22 页，再合并报告；
各页本来就从全新模型启动，因此并行分组不改变页内测试历史。
合并 JSON 的 `source_reports` 记录三组来源，`execution` 记录执行方式。
三个分组均以 `--require-pass` 成功退出；149 个条目已重新从原始 VRAM 解码核对，
并检查全部 22 份截图的格式和完整性、快照大小，以及 ROM、模型和脚本的哈希。

## 本次修复范围

- CPU：完整非官方 opcode 解码、复合 RMW、NOP 长度与 dummy read、高字节存储的跨页/DMA 行为，以及 IRQ/NMI 采样和 BRK/IRQ 向量劫持。
- APU/DMA：DMC 采样缓冲、播放、地址回绕、循环/IRQ、启动延迟、显式/隐式 DMA 中止；OAM/DMC 仲裁和连续 `$4014` 写入；frame IRQ 状态、清除与 `$4017` 延迟。
- 总线/手柄：内部与外部数据总线分别保持、DMA 期间 APU 地址译码、手柄 strobe 的 get/put 相位及 Famicom 连续读时钟。
- PPU：open bus 衰减、调色板位宽/灰度、VBlank/NMI 边界、主/次级 OAM 评估和溢出、渲染开关与保留的移位寄存器、奇数帧跳点后的精灵计数器启动、`$2006/$2007` 延迟及 ALE/Read 地址冲突。

完整复测命令（保留历史基线输出）：

```text
mise run accuracycoin:test -- --output generated/accuracycoin-final --require-pass
```

`Sprites On Scanline 0` 还单独核对了芯片变体：画面显示 `COMPOSITE PPU DETECTED`，
CPU RAM `$0500..$0503` 为 `40 00 00 40`，符合目标 2C02 的奇数帧行为。
该项目也接受 RGB PPU 的不同结果，因此只看到 PASS 不能确认所模拟的变体正确。
可用以下命令保留这项测试的独立诊断快照：

```text
mise run accuracycoin:existing -- --test TEST_Scanline0Sprites --output generated/accuracycoin-scanline0 --require-pass
```

测试 ROM 和答案保持原样；所有修复均位于共享 RTL 或总线连接中。
模拟器采用确定的 NTSC 时钟对齐、open bus 衰减时间和稳定总线反馈模型，
没有覆盖真实芯片的全部模拟电气差异。独立指令向量、单元回归、原生测试 ROM 和实板测试是不同验证层次。

配套验证：151 个官方 opcode 的 9681 组独立状态/总线向量、CPU 解码/ALU/OAM DMA、
APU、PPU、CPU 总线、SoC 总线及 NROM 音频路径回归均通过；5 项展开/混音/FIR 检查、
6 项脚本回归和 46 个 mise 任务定义检查通过。
AX4010 的 QSF 已包含 `CpuDma`/`Dmc`，OAM RAM 封装更新为 32×64 位、8 个字节写使能；
Boot ROM 的 61,440 个像素、菜单输入和复位检查也通过。
Quartus Analysis & Elaboration 通过（0 errors，4 个 FIR ROM/连接告警）。
本轮没有执行 fitter/STA，也没有烧录实板。

## 2026-09-27 首轮基线

Windows x64、单模型线程、无 PGO；FamiSoC HEAD 为 `0224675b388025f502e6c239cbadb4d11d8b9204`。
以下记录的是修复前的历史基线，仅新增测试脚本和文档时的结果；工作区已有的 AX4010 视频修改不参与原生模型。
模型 SHA-256 为 `6f7600f8d283f34b903bfa0a2bc7ee9d981b4e6390d49ee795c5de319ee3c012`。
每页预算 600 帧，22 页运行累计约 257.5 秒（不含构建）。

| 页 / 分类 | PASS | FAIL | 其他 |
| --- | ---: | ---: | --- |
| 1 CPU Behavior | 7 | 2 | |
| 2 Addressing mode wraparound | 6 | 0 | |
| 3–11 Unofficial Instructions | 0 | 66 | |
| 12 CPU Interrupts | 0 | 3 | |
| 13 APU Registers and DMA | 0 | 10 | |
| 14 APU Tests | 0 | 9 | |
| 15 CPU Behavior 2 | 2 | 3 | |
| 16 Power On State | — | — | 5 DRAW，未执行 |
| 17 PPU Behavior | 3 | 2 | |
| 18 PPU VBlank Timing | 1 | 2 | 1 TIMEOUT、3 NOT_RUN |
| 19 Sprite Evaluation | 3 | 5 | |
| 20 PPU Misc. | 1 | 6 | |
| 21 Advanced Background Evaluation | 1 | 4 | |
| 22 Advanced Sprite Evaluation | 0 | 4 | |
| 合计 | **24** | **116** | **4 项未获得判定，另有 5 DRAW** |

第 18 页在 NMI Timing 达到预算，最终采样 PC 为 `$FD71`；NMI Suppression、NMI at VBlank end、
NMI disabled at VBlank 没有执行。没有将这些项目归入 FAIL，也没有把整轮称为全部测试完成。

适合后续定位的具体结果：

- Dummy write cycles：FAIL 1。上游定义这是 PPU open bus 前置检查失败，不能据此直接断言 CPU dummy write 错误。
- All NOP instructions：FAIL 1，画面提示 `NOP WAS WRONG SIZE.`；非官方指令 66 项全部失败，与当前解码器的默认 NOP 路径一致。
- Length Counter：FAIL 9；Length Table：FAIL 1（前置 Length Counter 未通过）；Frame Counter IRQ：FAIL 7。
- PPU Register Open Bus：FAIL 4；Palette RAM Quirks：FAIL 6；VBlank beginning：FAIL 1；NMI Control：FAIL 8。
- CHR ROM 写保护、PPU 寄存器镜像、PPU 读缓冲、VBlank end、Sprite 0 Hit、Misaligned OAM DMA 等已通过。

这份基线不能表示总体游戏兼容率；失败项存在依赖，且测试集并不覆盖全部行为。

验证：原生构建成功；6 项脚本回归通过；46 个 mise 任务定义验证通过；
`--require-pass` 在第 1 页返回 1，在全通过的第 2 页返回 0。
已重新解码全部 22 份 VRAM 快照，与报告的 149 个条目逐个核对，并确认截图文件齐全。
