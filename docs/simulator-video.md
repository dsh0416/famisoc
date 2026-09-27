# 原生 Simulator

交互 simulator 使用 **Zig + SDL3 + Verilator**：ROM 在运行时加载，CPU/APU/PPU 仍执行 Chisel 生成的 RTL。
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

已构建的程序位于 `build/native/<platform>/app/bin/famisoc[.exe]`，可直接运行。
它不启动 sbt、Java、Verilator 或 WSL；这些工具只在构建时使用。保留同目录模型动态库和 SDL3 运行库。
Linux 构建产物使用本地依赖安装前缀的 rpath；移动整个构建目录后需重建，不是独立发行包。

## 菜单与操作

主窗口标题每半秒显示当前 PPU 输出帧率和实时运行比例，例如
`FamiSoC | 60.1 FPS | 1.00x realtime`。比例为该采样窗口内推进的模拟时间除以
实际经过时间；`1.00x` 表示实时速度，FPS 不包含 UI 对同一帧的重复绘制。
停止、加载或重启 ROM 时清零。

- **File → Open ROM** / **O**：系统文件选择器；也可拖入 `.nes`。
- **Run → Restart** / **R**：销毁旧模型并从复位重载 ROM，无需编译。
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
`--scale` 为 1..8，默认 3；`--verilator-threads` 为 1..8，默认 1。
线程数属于模型构建配置，环境变量 `FAMISOC_MODEL_THREADS`（1–8，默认 1）传给 mise 的全部构建步骤；直接执行二进制时参数必须与已构建模型一致。
模拟器支持第一手柄键盘输入，模型接口也可注入第二手柄。DMC 播放/DMA 已接入共享 RTL；
板级手柄接线和更多 mapper 仍待实现。

## 数据路径

`NativeConsole` 保留快速 harness 的每 PPU dot 一个时钟、每三个 dot 一个 CPU/APU 周期以及仿真异步 RAM 语义。
ROM 大小与镜像方式为运行时配置，PRG/CHR 通过复位期间的初始化端口写入。
严格主时钟和 FPGA FIR 回归仍走原有 harness。

Zig 工作线程通过薄 C ABI 调用 Verilator 模型，每次最多推进 4096 dots，并在完整帧结束处返回。
模型输出原始 9-bit 调色板/emphasis 像素与 box-filter sum/count；Zig 完成调色板转换、90 Hz DC blocker 和 16-bit PCM 量化。
C++ 捕获与旧 RTL 写文件模块相同的上升沿前信号。动态库边界不交换 C++ 对象、异常或分配器所有权。

视频通过有锁的最新完整帧缓冲交给 SDL3 主线程。AudioStream 输入为 48 kHz/16-bit/mono，播放增益保持 0.5；SDL3 负责适配实际设备格式。
音频有界积压并施加背压；队列欠载后重新预缓冲，设备停滞会失败，不无限等待。
高于实时速度时按模拟 dot 时间节流；低于实时速度时不跳过 CPU/APU 周期或音频样本。
默认不写帧文件或 trace，只有显式 `--capture prefix` 差分诊断才输出原始数据。

## 测试与性能

```text
mise run native:test
mise run video:device
mise run audio:device
mise run native:reference
mise run native:compare
mise run native:bench
```

`native:test` 先执行最小 Verilator → 动态库 → Zig 冒烟，再检查 ROM/CLI、PCM、调色板、视口及模型会话生命周期。
`native:reference` 通过旧 ChiselSim 快速 harness 生成原创音频/背景图案 ROM 的参考值；仍需该测试后端的 Linux 工具环境。
`native:compare` 比较两种 PRG 大小、两种 CIRAM 镜像的每张完整帧、原始像素快照、PCM、APU 写入顺序与 CPU 寄存器/周期/NMI/帧状态。
没有游戏 ROM 被提交到仓库。

`video:device` 使用真实 SDL3 renderer 读回验证颜色、原点、棋盘最近邻、黑边、重绘、调整大小、菜单及关闭重开，另写 `native-video-smoke.png`。
单独图案模式可直接执行 `famisoc --video-test --frames 120 --screenshot display.png`。

基准默认采用原创背景渲染 ROM、ReleaseFast、单模型线程、关闭 trace，预热 2 秒模拟时间后测量 10 秒，重复三次。

原生 simulator 模型默认使用 Verilator `-O3 --x-assign fast --x-initial fast --no-assert`，
Release 动态库开启 CMake IPO/LTO（MSVC `/GL` 与链接时代码生成，GCC `-flto`）。
这里的 `-O3` 优化 Verilator 生成代码；宿主 C++ 仍使用工具链的 Release 配置。
Scala/ChiselSim 回归及最小工具链 smoke 的选项不受影响。
`fast` 不保证未初始化状态为零，因此复位行为继续通过带断言的 RTL 回归和原生差分验证。
手动 CMake 对照构建可设置 `-DSIMULATOR_FAST_MODEL=OFF -DSIMULATOR_LTO=OFF` 恢复此前的模型选项；
两个开关可独立使用。LTO 能力检查失败会中止配置，不会静默降级。

`mise run simulator`、`native:build` 和 `native:pgo` 默认执行或复用 PGO：先生成带采集代码的模型，
运行会话自测、1 秒背景 ROM 和四组各 1 秒的 sprite ROM，再构建使用 profile 的 Release 模型。
Windows 使用 MSVC `/FASTGENPROFILE:COUNTER64` → `/USEPROFILE`，Linux 使用 GCC `-fprofile-generate` → `-fprofile-use`。
训练不需要显示或音频设备。首次训练增加构建时间，之后按工具链、源文件、RTL 和模型线程数缓存；
缓存位于 `build/native/<platform>/pgo/`，不会提交或跨平台复用。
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
本轮交付迁移与可复现测量；1× 实时性能仍需要依据实测瓶颈推进后续优化。
本机三次实测、旧路径对照及待人工验收项见 [2026-09-08 基准报告](native-benchmark-2026-09-08.md)。
模型内部热点、编译选项 A/B 和 VRAM 快照成本见 [2026-09-09 profiling 报告](native-profile-2026-09-09.md)，其中包含复现命令与原始数值。
CPU 解码、PPU 表示、编译参数与 PGO 的分阶段结果见 [实现和对照验证](native-optimization-2026-09-09.md)。
