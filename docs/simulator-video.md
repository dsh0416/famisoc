# 原生 Simulator

`mise run native:run` 默认启动实时后端，使用 Zig + SDL3 前端，由 Verilator 运行 CPU/APU/DMA 和 Mapper 的 RTL，由 C++ PPU 逐 dot 生成画面。`mise run simulator` 和 `mise run native:realtime:run` 启动同一后端。整机 RTL 可用 `mise run native:rtl:run` 启动。
三个后端均支持 NTSC iNES 和 NES 2.0 的 [Mapper 0、1、2、3、4、7](bus.md#卡带接口)。
Windows 从 RTL 生成、C++ 模型编译到窗口与音频播放全部原生运行，不依赖 WSL 或后台 JVM。
Scala/ChiselSim 硬件回归及离线 `RomAudio` 工具保留；它们的依赖与原生桌面运行时分开。

## 安装与启动

`mise install --locked` 安装锁定的 Zig 0.16、CMake、Python、JDK、Scala、sbt 和 cc65。
Windows 另需 Visual Studio C++ Build Tools（或 Visual Studio 的 C++ 桌面开发工作负载）及 Windows SDK。
Ubuntu 原生构建另需 C++ 编译器、make、flex、bison、libfl-dev、pkg-config、libgtk-3-dev，以及 SDL 的 X11/Wayland 和音频开发包，完整包列表见 CI。宿主脚本统一使用 mise 提供的 Python。

```text
mise run native:prepare
mise run simulator
```

准备任务从 `scripts/native-deps.json` 下载并验证固定 SHA-256 的 Verilator 5.052、SDL3 3.4.16 和 Windows flex/bison。
缓存位于 `build/native/windows-x64` 或 `build/native/linux-x64`，下载归档可跨平台共享。
Linux 的 Zig 编译缓存位于 `$XDG_CACHE_HOME/famisoc`（默认 `~/.cache/famisoc`），避免挂载 Windows 文件系统的重命名限制；仍按项目与平台隔离。
首次编译 Verilator 较慢；后续复用工具和模型构建缓存。`mise run tools:update` 同时更新 Zig/CMake/Python 工具锁；原生库升级需显式修改依赖清单与校验值并重新验证。

Windows 加载带空格、Unicode 或网络盘路径的 ROM：

```powershell
mise run native:run -- --rom 'Z:\nes\Donkey Kong (Japan).nes'
mise run native:run -- --rom 'build/roms/test.nes' --seconds 1 --exit-when-done
```

实时启动任务运行 `build/native/<platform>/realtime-pgo-app/bin/famisoc[.exe]`。直接运行该程序时，将环境变量 `FAMISOC_SPLIT_WORKERS` 设为 `2` 可复现 mise 默认的双线程配置。整机 RTL 程序位于 `build/native/<platform>/app/bin/famisoc[.exe]`。
它不启动 sbt、Java、Verilator 或 WSL；这些工具只在构建时使用。保留同目录模型动态库和 SDL3 运行库。
Linux 构建产物使用本地依赖安装前缀的 rpath；移动整个构建目录后需重建，不是独立发行包。

## 菜单与操作

主窗口标题每半秒显示当前 PPU 输出帧率和实时运行比例，例如
`FamiSoC | 60.1 FPS | 1.00x realtime`。比例为该采样窗口内推进的模拟时间除以
实际经过时间；`1.00x` 表示实时速度，FPS 不包含 UI 对同一帧的重复绘制。
停止、加载或重启 ROM 时清零。

- **File → Open ROM** / **O**：系统文件选择器；也可拖入 `.nes`。
- **Run → Restart** / **R** 销毁旧模型并冷启动同一 ROM，无需编译。
- **F2** 保留当前会话并软复位。默认 `--console famicom` 保持 PPU 运行，`--console nes` 同时复位 PPU。
- **Run → Stop** / **S**：取消工作线程并清空音频。
- **View → Screenshot** / **F12**：保存 256×240 PNG，默认 `famisoc.png`；`--screenshot path.png` 可指定路径。
- **View → Regs / VRAM** / **F1**：打开或关闭独立寄存器与 VRAM 调试窗口。窗口内按 **1** 看两张图案表的 2-bit 灰度像素，按 **2** 看按当前调色板、属性表与镜像方式还原的四张名称表；也可点击视图标题切换。
- **File → Exit** / **Escape** / 关闭窗口：停止会话并释放资源。
- **方向键、Z、X、右 Shift、Enter**：第一手柄的方向、A、B、Select、Start。
  失去主窗口焦点时释放所有按键；按键经工作线程送入 RTL 串行控制器模型。

菜单有独立坐标与绘制层，状态显示在菜单栏。游戏 framebuffer 始终是 256×240，不写入按钮、状态文字或错误提示。
菜单下方视口以实际渲染像素计算，整数倍最近邻放大、等比缩小、居中黑边；截图只包含游戏像素。
初始化或模型错误会明确报错；CPU jam 后窗口仍可停止、重新选择 ROM 或退出。

调试窗口显示 PC、A/X/Y、SP、P、当前 opcode、CPU 周期及 NMI 计数，以及 PPU 的 CTRL/MASK/STATUS、V 地址、scanline/dot 和调色板。
名称表视图展示 VRAM 内容，不应用滚动或叠加 sprite；图案表同时展示 `$0000` 与 `$1000` 两个 pattern bank。
运行中最多每 200 ms 由模型线程读取一份一致快照，读取不推进时钟，也不触发 `$2002/$2007` 等寄存器副作用。
关闭窗口后不再请求周期采集；会话结束时保留最终快照。关闭调试窗口不会停止游戏，切换 ROM 会清除旧快照。

默认持续运行，`--seconds 0` 不设上限；有限时长范围为 `(0,120]`。
`--scale` 为 1..8，默认 3。实时后端的 Verilator 模型使用一个线程，`FAMISOC_SPLIT_WORKERS` 控制 CPU 与 PPU 是否分开执行。整机 RTL 的构建线程数由 `FAMISOC_MODEL_THREADS` 设置（1–8，默认 1），直接运行整机程序时，`--verilator-threads` 须与构建值相同。
模拟器支持第一手柄键盘输入，模型接口也可注入第二手柄。MiSTer 板级封装接入两路手柄。
同一端口连读时，Famicom 模式每次都移位，NES-001 模式保持同一位直到撤销读使能。
机型、CPU/PPU 相位和 DMC 初值见[上电配置](architecture.md#上电配置)。

## 电池存档

带电池标志的 ROM 在加载时读取同目录的原始 PRG-RAM 文件。`game.nes` 和 `game.NES` 都使用 `game.sav`，其他文件名直接追加 `.sav`。
没有存档时从全零开始，存档长度与卡带声明的 RAM 容量不一致时拒绝加载。

正常停止、换卡、重启或退出时，仅当 RAM 内容改变才写回。前端先写临时文件并同步，提交前如发现原存档已被删除或修改，或已有同名新文件，会将本次进度另存为 `game.sav.recovery-<随机后缀>` 并提示路径，保留磁盘上的版本。
桌面端写入失败时可以选择重试或放弃本次未保存的进度。
**F2** 软复位保留卡带状态。强制结束进程可能丢失本次进度。
普通 `--headless` 运行结束也会保存。`--benchmark`（含 `--desktop`）和 [Scala 离线工具](rom-audio.md)均不读写 `.sav`。

## 数据路径

整机 RTL 模型 `NativeConsole` 保留快速 harness 的每 PPU dot 一个时钟、每三个 dot 一个 CPU/APU 周期以及仿真异步 RAM 语义。
Mapper、容量和初始镜像方式由加载器配置，PRG/CHR 通过冷复位期间的初始化端口写入。
严格主时钟和 FPGA FIR 回归仍走原有 harness。

[C ABI](../native/model.h) 的 `fami_load_cart(model, prg, prg_size, chr, chr_size, mapper, flags, prg_ram_size)` 使用字节数。
`chr = NULL` 且 `chr_size = 0` 表示 8 KiB CHR-RAM。`flags` 的 bit 0、1、2 分别选择垂直镜像、四屏和按位与总线冲突。`prg_ram_size` 为 0、2048、4096 或 8192。
`fami_load` 和 `fami_load_nrom` 保留原有 NROM 接口。

`fami_prg_ram(model, bytes, size, write)` 一次传输全部 PRG-RAM，`size` 须与配置一致。`write = 0` 读取原始内容，不推进时钟，不受 Mapper 禁用或写保护影响。
`write = 1` 仅能在加载后、首次 `fami_run` 或 `fami_reset` 前恢复存档。`FamiSnapshot.vertical` 表示当前镜像，`0/1` 为水平/垂直，`2/3` 为单屏页 0/1，`4` 为四屏。

Zig 工作线程通过同一 C ABI 调用所选后端，每次最多推进 4096 dots，并在完整帧结束处返回。
模型输出原始 9-bit 调色板/emphasis 像素与 box-filter sum/count；Zig 完成调色板转换、90 Hz DC blocker 和 16-bit PCM 量化。
C++ 捕获与旧 RTL 写文件模块相同的上升沿前信号。动态库边界不交换 C++ 对象、异常或分配器所有权。

视频通过有锁的最新完整帧缓冲交给 SDL3 主线程。AudioStream 输入为 48 kHz/16-bit/mono，播放增益保持 0.5；SDL3 负责适配实际设备格式。
音频有界积压并施加背压；队列欠载后重新预缓冲，设备停滞会失败，不无限等待。
高于实时速度时按模拟 dot 时间节流；低于实时速度时不跳过 CPU/APU 周期或音频样本。
默认不写帧文件或 trace，只有显式 `--capture prefix` 差分诊断才输出原始数据。

## 测试与性能

```text
mise run native:test
mise run native:mappers
mise run video:device
mise run audio:device
mise run native:reference
mise run native:compare
mise run native:bench
```

`native:test` 先执行最小 Verilator → 动态库 → Zig 冒烟，再检查 ROM/CLI、PCM、调色板、视口及模型会话生命周期。
`native:reference` 通过旧 ChiselSim 快速 harness 生成原创音频/背景图案 ROM 的参考值；仍需该测试后端的 Linux 工具环境。
两个测试 ROM 都先轮询 `$2002`，等两次 VBlank 后再配置 PPU。若目录中有引入 PPU 预热窗口之前的参考文件，请先重新运行 `mise run native:reference`。
`native:compare` 比较两种 PRG 大小、两种 CIRAM 镜像的每张完整帧、原始像素快照、PCM、APU 写入顺序与 CPU 寄存器/周期/NMI/帧状态。
没有游戏 ROM 被提交到仓库。

`video:device` 使用真实 SDL3 renderer 读回验证颜色、原点、棋盘最近邻、黑边、重绘、调整大小、菜单及关闭重开，另写 `native-video-smoke.png`。
单独图案模式可直接执行 `famisoc --video-test --frames 120 --screenshot display.png`。

`native:bench` 测量整机 RTL，默认采用原创背景渲染 ROM、ReleaseFast、单模型线程、关闭 trace，预热 2 秒模拟时间后测量 10 秒，重复三次。要测日常启动的实时后端，使用 `mise run native:run -- --benchmark --rom path/to/game.nes --warmup 2 --seconds 10 --repeat 3`。

原生 simulator 模型默认使用 Verilator `-O3 --x-assign fast --x-initial fast --no-assert`，
Release 动态库开启 CMake IPO/LTO（MSVC `/GL` 与链接时代码生成，GCC `-flto`）。
这里的 `-O3` 优化 Verilator 生成代码；宿主 C++ 仍使用工具链的 Release 配置。
Scala/ChiselSim 回归及最小工具链 smoke 的选项不受影响。
`fast` 不保证未初始化状态为零，因此复位行为继续通过带断言的 RTL 回归和原生差分验证。
手动 CMake 对照构建可设置 `-DSIMULATOR_FAST_MODEL=OFF -DSIMULATOR_LTO=OFF` 恢复此前的模型选项；
两个开关可独立使用。LTO 能力检查失败会中止配置，不会静默降级。

实时后端通过 `native:realtime:pgo` 训练，整机 RTL 通过 `native:pgo` 训练。两者都先生成带采集代码的模型，
运行会话自测、1 秒背景 ROM 和四组各 1 秒的 sprite ROM，再构建使用 profile 的 Release 模型。
Windows 使用 MSVC `/FASTGENPROFILE:COUNTER64` → `/USEPROFILE`，Linux 使用 GCC `-fprofile-generate` → `-fprofile-use`。
训练不需要显示或音频设备。首次训练增加构建时间，之后按工具链、源文件、RTL 和模型线程数缓存；
实时后端的缓存位于 `build/native/<platform>/realtime-pgo/`，整机 RTL 的缓存位于 `build/native/<platform>/pgo/`。
profile 缺失、GCC profile 不匹配或训练失败会中止，不会静默回退。
需要无 PGO 对照时运行 `mise run native:build:base`，随后使用 `native:bench:existing` 运行基准。
手动 CMake PGO 使用 `SIMULATOR_PGO=GENERATE/USE` 和 `SIMULATOR_PROFILE_DIR`，两阶段须使用同一构建目录。

```powershell
mise run native:bench:existing
mise run native:bench:existing -- --desktop
```

报告包括工具/CPU/ROM CRC、模拟时间、墙钟时间、实时倍率、模型/PCM/帧处理时间、帧耗时分位数及音频欠载。
构建与 ROM 初始化时间单独报告，不计入稳定模拟吞吐；桌面基准包含节流和音频背压。
旧文件流工作线程只作为 `LegacySimulatorBenchmark` 性能参考保留，已经不再连接桌面入口。
2026-09-08 的整机 RTL 基线低于 1×。后续 NROM 游戏的结果见[实时后端](#实时后端)。
本机三次实测、旧路径对照及待人工验收项见 [2026-09-08 基准报告](native-benchmark-2026-09-08.md)。
模型内部热点、编译选项 A/B 和 VRAM 快照成本见 [2026-09-09 profiling 报告](native-profile-2026-09-09.md)，其中包含复现命令与原始数值。
CPU 解码、PPU 表示、编译参数与 PGO 的分阶段结果见 [实现和对照验证](native-optimization-2026-09-09.md)。

### CPU/PPU 分区实验

实验后端把 CPU、APU、DMC/OAM DMA、CPU RAM 和 PRG 放在一个 Verilator 模型，
PPU、CHR 和 CIRAM 放在另一个。两边按 PPU dot 对齐，CPU 保留三个 dot 一次的总线周期和逐 dot 的 NMI 边沿捕获。
CPU 按最多 256 dots 一块记录 PPU 总线事件，包括开始相位、完成相位、地址和数据。
双线程模式下，CPU 生成下一块时，PPU 可以在常驻工作线程上消费上一块；两块缓存限制了超前距离。
OAM DMA 的每个写入都按原始 dot 重放。

CPU 需要 PPU 读值时，两侧先追到同一 dot，再取上升沿前的返回值。
vblank 期间，`$2000` 写和 `$2002` 读开始可能改变 NMI，双方共同推进敏感相位及随后的两级延迟。可见区和第 240 条扫描线的 vblank 与延迟位均为零，此处按原始 dot 回放这些事件。
第 241 和 261 条扫描线逐 dot 协同执行，覆盖 vblank 转换和奇数帧跳点。
批次在最后一个可见像素处截止，返回调用方时两边已经对齐，因此输入、部分帧、停机和调试快照继续沿用现有 C ABI。
CPU 一侧把八个 1 KiB CHR 页号和当前名称表镜像传给 PPU，换页事件按原始 dot 重放。
MMC3B 根据 PPU A12 计数并触发 IRQ。配备 CHR-RAM 的 MMC1 也会用 A12 选择 PRG 区域或控制 RAM 使能。两种分区后端遇到这些卡带时逐 dot 回传 A12，停用跨分区并行分块和 CPU 周期折叠。

用 `mise run native:split:run -- --rom path/to/game.nes` 可在原有 SDL 窗口里尝试分区后端。
该启动任务默认使用两个工作线程，设置环境变量 `FAMISOC_SPLIT_WORKERS=1` 可切换为单线程。
分区版程序及动态库安装在 `build/native/<platform>/split/bin`。

在仓库根目录构建无 PGO 的 Release 整机和分区模型，再运行差分。

```sh
mise run native:build:base
mise run native:split:model
mise exec -- python scripts/native-split-compare.py
```

脚本在临时目录中为三组实验装载同一个 Zig 前端。第一组执行 `NativeConsole` 整机模型，另两组分别设置 `FAMISOC_SPLIT_WORKERS=1` 和 `2` 运行同一个分区模型。每个 Verilator 实例使用一个模型线程。默认基线取自 CMake 的 `model-1` 构建目录，`--baseline`、`--split`、`--executable` 可指定已构建产物。计算相对速度时应给两种模型使用相同的编译器、优化级别、LTO 和 PGO 配置。

脚本每次生成五组 ROM，分别测试 8×8 和 8×16 精灵、PPU 寄存器连续读取与 OAM/DMC DMA、VBlank 中反复开关 NMI 和 KIL 停机。用多个 `--rom` 可指定自己的游戏或测试场景。每个正常场景运行 0.1 模拟秒。校验包括批末 CPU 状态、完整及部分帧的像素、原始音频记录、APU 写入顺序及周期、VRAM/CPU RAM 快照和帧中 reset。脚本另起一次会话，按相同的手柄输入在有 NMI 上升沿的批次内逐 dot 核对计数变化。相同 Zig 前端另外捕获最终 PCM、每个完整帧和最后的帧缓冲。

加上 `--benchmark` 可在差分通过后用相同前端执行 headless 基准。计时阶段关闭捕获和逐批校验，并轮换各配置的顺序。可用 `--pgo-baseline <动态库路径>` 另外列出发行版 PGO 整机的吞吐。默认每轮预热 2 模拟秒、测量 10 模拟秒，共 3 轮。下面的短基准每轮测量 1 模拟秒。

```sh
mise exec -- python scripts/native-split-compare.py --benchmark --warmup 0.25 --seconds 1 --repeat 3 --output build/native/split-results.json
```

2026-11-29 在 Ryzen 9 5950X、Windows 11、MSVC 19.51、Verilator 5.052 上，以同一 Release/LTO 配置测量了三个场景。下表为无设备 headless 实时倍率中位数。每轮从重新加载的 ROM 开始，预热 0.5 模拟秒，测量 2 模拟秒，三轮交错进行。

| 场景 | 整机 | 分区单线程 | 分区双线程 | 分区双线程 / 整机 | 发行版 PGO 整机参考 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 背景与 APU 写入 | 0.1887× | 0.2111× | 0.3503× | 1.86× | 0.2837× |
| 8×16 sprite 与 OAM DMA | 0.1905× | 0.2105× | 0.3459× | 1.82× | 0.2599× |
| Donkey Kong (Japan) 启动阶段 | 0.1840× | 0.2041× | 0.3471× | 1.89× | 0.2450× |

同一份分区动态库从一个工作线程切到两个后，吞吐增加 64%–70%。三组双线程结果约为 0.35× 实时，每次测量均输出 120 个完整帧和 96,000 个 PCM 样本。前三列均关闭 PGO，最后一列使用本机已有的 PGO 整机。测试覆盖了开机和指定短场景。Donkey Kong 的双线程结果依次为 0.3477×、0.3471×、0.2480×，因此保留各轮分布。各轮墙钟时间、帧 P50/P95、ROM 和模型哈希以及七组差分结果见 [原始记录](native-split-2026-11-29.json)。

另用分块计时的诊断构建测了背景与 8×16 sprite 场景。每组预热 0.25 模拟秒后测 1 模拟秒。
单线程下，CPU 块占模型推进墙钟时间的 47%–48%，PPU 块占 51%–52%。
切到双线程后，两个场景均有 93.1% 的 dots 交给 PPU 工作线程。模拟主线程约 81%–82% 的时间推进 CPU 块，
11%–12% 等待已发出的 PPU 块，约 5% 自行处理尾块或短块，约 1.3% 用于两侧必须在同一 dot 交换信号的计算。
PPU 工作线程的计算与这些主线程时间重叠。表中的吞吐来自单独的无插桩构建。

## 实时后端

```sh
mise run native:run -- --rom path/to/game.nes
```

这个入口默认使用两个工作线程和本机训练的 PGO。CPU、APU、OAM/DMC DMA 运行分区 RTL，PPU 使用与 `SplitPpuConsole` 相同端口的 C++ 实现。PPU 每个 dot 推进一次，包含背景和精灵取数、OAM 评估、寄存器副作用、vblank 和 NMI。每个像素和每个 48 kHz PCM 样本都通过原有桌面前端输出。修改 Chisel PPU 时应运行下方的端口差分。

两种分区后端共享 CPU 优化。在[允许分块](#cpuppu-分区实验)的区间内，CPU 相位为零、NMI 已稳定、当前周期不访问 PPU，且本批还剩至少三个 dot 时，CPU、APU 和 DMA 在一次 RTL 上升沿完成一个 CPU 周期。遇到 PPU MMIO、NMI 等同步边界时，执行器回到逐 dot 推进。采样保留原有的非线性混音表和 CPU 周期。对于已验证的 Verilator 单上升沿模型，Release 构建直接调用生成的时序更新函数，仅在输入变化时重新计算组合逻辑。完整 RTL 的 PPU 还有一条总线空闲时的专用路径。生成代码签名发生变化会自动使用 Verilator 的 `eval()`。

需要 CPU 和 PPU 分属两个 Verilator 模型时，用 `mise run native:split:run:pgo -- --rom path/to/game.nes`，该分区 RTL 的 PGO 缓存位于 `build/native/<platform>/split-pgo/`。两种分区后端均可将 `FAMISOC_SPLIT_WORKERS` 设为 `1` 做单线程差分，将 `FAMISOC_SPLIT_CPU_FOLD` 设为 `0` 检查 CPU 的逐 dot 时序。手动配置 CMake 时可以设置 `SIMULATOR_DIRECT_CLOCK=OFF` 使用常规时钟求值。

以下命令在 Windows 上复现 PPU 端口差分、整机差分和桌面计时。

```powershell
mise run native:realtime:app
cmake --build build/native/windows-x64/realtime-model --config Release --target famisoc_ppu_check
build/native/windows-x64/realtime-model/Release/famisoc_ppu_check.exe
mise run native:build:base
mise run native:realtime:pgo
mise exec -- python scripts/native-split-compare.py --split build/native/windows-x64/realtime-pgo-app/bin/famisoc_model_split.dll
$env:FAMISOC_SPLIT_WORKERS = "2"
mise exec -- python scripts/accuracycoin.py --model build/native/windows-x64/realtime-pgo-app/bin/famisoc_model_split.dll --output build/native/realtime-accuracy --require-pass
mise run native:run -- --benchmark --desktop --rom path/to/game.nes --warmup 2 --seconds 10 --repeat 3
```

端口检查器可接受一个正整数种子，默认比较上电状态、首次复位前的寄存器读取，以及 240 万个 dot 的高、低时钟电平。传入 `--benchmark` 可比较 PPU 自身的有渲染吞吐和像素校验值。整机差分另行核对 CPU 状态、帧像素、PCM、APU 写入周期、RAM、VRAM 和 NMI 的精确 dot。给整机差分脚本添加 `--benchmark --benchmark-stress` 可测连续读取 PPU 寄存器与反复开关 NMI 的负载。

### 2026-11-29 实测

在 Ryzen 9 5950X、Windows 11、MSVC 19.51、Verilator 5.052 上，复用提交 `75d8f0f` 的双线程动态库作为旧版基线。以下三种配置均使用两个工作线程。每轮预热 0.5 模拟秒，再测 2 模拟秒，轮换配置顺序，表内为三轮无设备吞吐的中位数。

| 场景 | 旧双线程 RTL | 新双线程 RTL + PGO | RTL CPU/APU/DMA + C++ PPU + PGO | 相对旧版 |
| --- | ---: | ---: | ---: | ---: |
| 背景与 APU 写入 | 0.3504× | 0.5352× | 1.3923× | 3.97 倍 |
| 8×16 精灵与 OAM DMA | 0.3474× | 0.5227× | 1.3009× | 3.74 倍 |
| Donkey Kong (Japan) | 0.3497× | 0.5315× | 1.1992× | 3.43 倍 |

另对混合后端各预热 2 模拟秒、计时 10 模拟秒，重复三轮。背景、精灵和 Donkey Kong 的中位数分别为 **1.3889×、1.2855× 和 1.1845×**。每轮均生成 601 帧和 480,000 个 PCM 样本。打开 SDL 窗口与音频设备后，Donkey Kong 三轮为 **0.9999×、1.0000×、0.9999×**，音频欠载均为 0，帧间隔 P95 为 17.58–17.64 ms。

两个专门放大同步开销的 ROM 采用 0.5 秒预热、2 秒计时。反复开关 NMI 的中位数为 1.1798×。连续读取 `$2002/$2007/$2004` 并运行 DMC DMA 时，CPU 需要频繁取得同一 dot 的 PPU 返回值，三轮为 1.0118×、0.9913×、0.9970×。该负载仍处在实时边缘。各轮耗时、帧间隔、样本数和可执行文件、模型与 ROM 的哈希见[原始记录](native-realtime-2026-11-29.json)。

七组 Windows 整机差分和六组 WSL/GCC 整机差分分别验证了两个新后端的单、双线程结果。另以固定的 Start、方向键和 A 键输入回放 Donkey Kong，覆盖标题和第一关画面。600 帧的像素、原始音频、APU 事件、逐批 CPU 状态及最终 CPU RAM 均与整机 RTL 匹配。混合后端运行 AccuracyCoin 全部 22 页，144 项判定通过，另有 5 项 DRAW 信息展示。各页结束的 CPU 周期、帧数和 88 份 RAM、VRAM、截图、菜单文本均与已有整机基线一致。
