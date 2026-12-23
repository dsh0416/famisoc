# FamiSoC

使用 Scala / Chisel 实现 clock-accurate Famicom FPGA SoC 的试验项目。
首个目标是 NTSC Ricoh 2A03（CPU + APU）与 2C02（PPU）的周期行为。

目前已实现独立 NTSC APU：Pulse 1/2、Triangle、Noise、DMC、frame counter 和状态/IRQ。
Chisel 内完成非线性混音、抗混叠重采样和 48 kHz / 16-bit 单声道 PCM 输出。
可用带周期时间戳的寄存器访问驱动，无需 CPU 指令执行。
`FamiSoC` 已集成逐周期 2A03 CPU、ALU、OAM/DMC DMA 仲裁、CPU 地址总线、
2 KiB 同步 RAM/镜像和完整 APU 音频链路；`FamiConsole` 再集成 PPU 寄存器、背景/精灵逐 dot 渲染与原生像素输出。
CPU 实现见 [CPU 文档](docs/cpu.md)，总线接口见 [总线文档](docs/bus.md)。
原生模拟器支持 NTSC iNES / NES 2.0 的 [Mapper 0、1、2、3、4、7](docs/bus.md#卡带接口)（NROM、MMC1、UxROM、CNROM、MMC3B、AxROM）。带电池的卡带在 ROM 同目录读写 [`.sav` 存档](docs/simulator-video.md#电池存档)。AX4010 和 MiSTer 仍使用固定启动卡带。
主时钟 RTL 与原生模拟器共享 CPU/PPU 相位逻辑。默认每个 CPU 周期在第一个 PPU dot
采样总线请求，在第三个 dot 完成访问。CPU 包含非官方指令，原生模拟器支持两个标准手柄。
准确性验证范围见 [AccuracyCoin 测试](docs/accuracycoin.md)，不代表所有游戏或实板均已验证。

## 工具链

项目以快速迭代为目标：配置声明兼容范围，锁文件记录本次构建的具体版本。

- `mise.toml`：Zig 0.16、CMake 4.3、Python 3.14、Java Temurin 21、sbt 1、cc65 2.19；Scala 限定 2.13。
- `mise.lock`：记录工具的精确版本及 Windows/Linux x64 下载信息。
- `build.sbt`：Chisel 与编译器插件使用 `[7,8)`，ScalaTest 使用 `[3,4)`。
- `lock.sbt`：由 sbt-lock 生成，锁定运行、测试和编译器插件的依赖及传递依赖。
- `project/build.properties`：从 mise 的解析结果同步 sbt 和 Scala 完整版本，供 sbt 启动与编译使用。

Scala 完整版本必须与 Chisel 插件的发布坐标匹配，因此不能直接给 `scalaVersion`
填写模糊版本。用于加载锁文件的 sbt-lock 插件本身保留精确版本，升级时单独修改
`project/plugins.sbt`。初始化结构参考 [Chisel 官方模板](https://github.com/chipsalliance/chisel-template)。

先安装 [mise](https://mise.jdx.dev/installing-mise.html)，在仓库根目录运行：

```text
mise trust
mise install
mise run check
```

宿主构建脚本统一使用 Python，mise 的命名空间任务声明依赖顺序；见 [构建系统](docs/build-system.md)。
首次执行会下载 JVM 依赖及 Chisel 所需的 firtool，并从固定源码编译 cc65。
Windows 需预装 Visual Studio C++ 工作负载和 Windows SDK；Linux 需 C 编译器与 make。
mise 将 Coursier 与 firtool 缓存放在忽略的 `build/` 目录中；firtool 按操作系统和架构隔离。

日常安装使用 `mise install --locked`。主动升级时运行以下命令：

```text
mise run update
```

它依次升级工具、刷新两个平台的锁信息、同步 `project/build.properties`、重新解析库依赖，
最后执行 `check`。检查并一同提交 `mise.lock`、`lock.sbt` 和 `project/build.properties`。
也可分别运行 `mise run tools:update` 或 `mise run deps:update`；升级 Scala 后需重新生成库锁。
升级可能暴露兼容问题，修复后再提交这组版本。更换大版本时，修改配置范围后执行相同流程。
Maven 版本范围也可能包含预发布版本：当前库锁解析到 ScalaTest `3.3.0-SNAP4`，
已通过现有测试；具体版本以锁文件为准。

工具锁遵循 [mise lockfile 机制](https://mise.jdx.dev/dev-tools/mise-lock.html)，
库锁使用 [sbt-lock](https://github.com/tkawachi/sbt-lock)。这些文件不锁定操作系统或系统仿真器。

| 命令 | 用途 |
| --- | --- |
| `mise run compile` | 编译 Scala / Chisel |
| `mise run test` | Chisel 展开、混音表和滤波器检查，不需要原生仿真器 |
| `mise run generate` | 生成集成总线/RAM/APU 的 SoC、独立 APU 和 PCM 的 SystemVerilog |
| `mise run check` | 检查依赖锁、编译硬件与仿真代码、快速测试和 RTL 生成 |
| `mise run native:timing` | 比较主时钟 RTL 与三个原生后端的 VBlank、DMC、NMI，并检查两种机型的上电与复位 |
| `mise run sim:timing` | Scala / ChiselSim 验证时钟使能及复位 |
| `mise run sim:apu` | Scala / ChiselSim 验证声道/帧时序、PCM，生成 WAV 和 DAC trace |
| `mise run sim:bus` | 验证 CPU 译码、RAM 镜像、open bus、两种手柄时钟和 SoC/APU 集成 |
| `mise run sim:cpu` | 逐指令验证全部 151 个官方 opcode（9664 组离线向量及边界用例）、ALU、栈和 OAM DMA |
| `mise run sim` | 运行全部 RTL 验证 |
| `mise run audio` | 单独渲染 1 秒 APU WAV 示例 |
| `mise run audio:device` | 用 SDL3 AudioStream 播放设备测试音 |
| `mise run sim:rom-audio` | 验证 NROM 严格音频路径、快速音视频链路及 UxROM 换页 |
| `mise run native:mappers` | 用合成 ROM 检查五种可换页卡带的映射、RAM、镜像和 IRQ |
| `mise run native:run` / `mise run simulator` | 启动实时模拟器，菜单栏加载 ROM、显示帧并播放音频 |
| `mise run bootrom:build` | 构建同仓库维护的 cc65＋汇编 NROM-128 启动固件 |
| `mise run bootrom:run` | 在项目模拟器中运行 Boot ROM 菜单 |
| `mise run bootrom:test` | 验证固件镜像、PPU 像素、菜单输入和复位 |
| `mise run fpga:ax4010:boot-test` | 验证 FPGA Boot ROM 接线、内存镜像、真实 CPU/PPU 启动和复位 |
| `mise run sim:video` | 无窗口验证双缓冲、完整帧发布和缩放 |
| `mise run video:device` | 实际创建窗口并验证颜色、方向、帧更新、缩放和资源释放 |

Ubuntu / WSL 可用 `sudo apt-get install verilator g++ make` 安装仿真依赖；
在 WSL 内运行 mise 任务时，需在 WSL 内另行安装 mise 和工具链。
GitHub Actions 在 Ubuntu 上执行完整检查及 RTL 仿真。

Windows 可直接执行 `mise run check`；运行 RTL 仿真时，在同一仓库的 WSL 终端执行
`mise trust`、`mise install --locked` 和 `mise run sim`。
硬件测试、寄存器回放和离线 WAV 写入保留 Scala / ChiselSim，
无需另外引入测试框架依赖。Verilator 及 C++ 编译器仅作为自动生成的仿真后端，
原生交互运行时在 `native/`，用薄 C ABI 调用 Verilator C++ 模型，Windows 使用 MSVC 原生构建，不依赖 WSL。
输出为 `generated/audio/apu-demo.wav`（1 秒）和
`generated/audio/apu-demo-dac.csv`（DAC 跳变后的逐周期时间戳）。
离线 ROM 音频、OpenAL 播放、Windows/WSL 使用方法及当前 PPU 限制见
[ROM 音频仿真](docs/rom-audio.md)。独立 `RomAudio` 工具仍用于离线音频回归。
[Simulator 窗口](docs/simulator-video.md) 支持选择/拖入 ROM，并持续执行 CPU/APU/PPU、逐帧显示和流式播放，
无需另行加载 WAV；PPU 合成的背景与精灵会显示在窗口中。`--video-test` 仅用于单独验证显示。
详细寄存器接口、Triangle 阶梯行为、PCM 滤波及 trace 回放格式见 [APU 文档](docs/apu.md)。
PCM 使用同步分 bank 系数 ROM 和循环历史 RAM，非线性混音器也采用同步查表。
音频 ROM 的精确常量直接嵌入生成的 RTL，`filelist.f` 包含全部模块，无需额外初始化文件。

原生构建先运行 `mise run native:prepare`；Windows 需要 Visual Studio C++ 工作负载和 Windows SDK。
按 **F1** 可打开独立 CPU/PPU 寄存器与 VRAM 窗口，查看图案表、名称表和调色板。
按 **R** 重新冷启动，按 **F2** 软复位。默认机型为 NTSC Famicom，软复位时 PPU 继续扫描。
使用 `mise run simulator -- --rom path/to/game.nes --console nes` 可切换到 NES-001 的复位接线和
手柄连读行为。CPU/PPU 相位、DMC 计时器及非官方指令掩码见[上电配置](docs/architecture.md#上电配置)。
使用 `mise run native:run -- --rom path/to/game.nes` 加载卡带。默认后端保留 CPU/APU/DMA 和 Mapper 的 RTL，以逐 dot 的 C++ PPU 生成画面。`simulator` 和 `native:realtime:run` 是同一启动任务的别名。见[实时后端与验证](docs/simulator-video.md#实时后端)。
使用 `mise run native:rtl:run` 启动整机 RTL。整机回归与基准入口为 `native:test`、`native:reference`、`native:compare`、`native:bench`。详见[原生模拟器](docs/simulator-video.md)。
可用 `mise run native:split:run -- --rom path/to/game.nes` 试运行双线程 CPU/PPU 分区模型，见[分区原型与差分基准](docs/simulator-video.md#cpuppu-分区实验)。

可用 `mise run accuracycoin:test` 对原生 RTL 模拟器运行固定版本的 AccuracyCoin，
自动保存逐页判定、错误码与截图。使用方法及测试范围见 [AccuracyCoin 准确性测试](docs/accuracycoin.md)。

## 目录

```text
src/main/scala/famisoc/   Chisel 硬件和 RTL 生成入口
src/main/scala/famisoc/apu/ 独立 APU 与 PCM 链路
src/main/scala/famisoc/cpu/ 2A03 CPU、ALU 和 OAM DMA
src/main/scala/famisoc/bus/ CPU 总线契约、地址译码、RAM 和 open bus
src/main/scala/famisoc/cart/ 卡带总线、PRG/CHR 换页、镜像与 IRQ
src/test/scala/famisoc/   Scala elaboration 和滤波表测试
src/sim/scala/famisoc/sim/ ChiselSim 回归、离线音频与原生模型 RTL 生成
native/                 Zig/SDL3 桌面与 C ABI 模型适配
bootrom/                cc65/ca65 启动菜单、NROM 链接布局、字体和固件测试
examples/                按 CPU 周期标记的寄存器访问序列
docs/architecture.md     时序约定、实现范围与后续步骤
generated/               生成产物（不提交）
```

`fpga/boards/alinx-ax4010` 提供 Cyclone IV E 板级封装、PLL、约束和 Quartus 工程。
[MiSTer DE10-Nano](fpga/boards/mister/README.md) 提供固定 Boot ROM 的板级工程、双手柄和原生视频及 PCM 输出。

Boot ROM 与硬件、模拟器在本仓库共同维护，详见 [Boot ROM](bootrom/README.md)。
当前原型可显示和操作菜单；EEPROM 配置外设、SD 启动和板级自动启动尚待接入。
