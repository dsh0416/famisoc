# Simulator framebuffer 与窗口

默认入口现在是 ROM simulator：**加载 `.nes` → 执行现有 CPU/APU RTL → 自动播放 APU 输出**。
没有 WAV 加载入口，也不需要手动运行音频渲染命令。
PPU 尚未完成，因此窗口显示运行状态，不从 CHR ROM 伪造游戏截图。

## 启动

Windows PowerShell 7，在仓库目录执行：

```text
mise run simulator
```

打开 256×240、默认 3 倍大小的 simulator 窗口。
点击 **OPEN ROM** 或按 **O** 选择 ROM，也可将 `.nes` 文件拖入窗口。
**R / RESTART** 从复位重新运行当前 ROM，**S / STOP** 停止渲染或音频播放，
Escape 或关闭按钮退出。换 ROM 会取消旧任务，不会让两个 APU 音频同时播放。

Windows 直接加载文件（PowerShell 7，支持空格和网络盘）：

```powershell
pwsh -File scripts/simulator.ps1 -RomPath 'Z:\nes\Donkey Kong (Japan).nes'
```

Windows 窗口/OpenAL 留在本机，后台自动用已有 WSL + mise/JDK/Verilator 环境运行 RTL。
选中的 ROM 会复制到忽略的 `build/simulator/rom-*/game.nes`，解决 WSL 无法直接读取 `Z:` 的问题；
原 ROM 不修改。工作目录必须位于 WSL 可访问的本地磁盘。
Linux 桌面则直接启动本机子 JVM。后台直接复用编译后的类与依赖，不启动第二个 sbt。
停止/换 ROM/关闭窗口通过独立任务取消文件终止该仿真 JVM 及其子进程。

**目前仍是预渲染后自动播放，不是实时仿真**：默认运行 ROM 前 10 秒，然后播放其真实 APU PCM。
可用脚本 `-Seconds 1` 做快速检查，最大 120 秒；窗口会显示编译、渲染进度、播放及错误状态。
音频/日志作为内部诊断产物保存在对应任务目录中，不要求用户加载它们。
现有 PPU VBlank/NMI 替身及 CPU/APU 限制沿用 [ROM 音频说明](rom-audio.md)。

交互入口默认使用 clock-compressed harness：CPU、OAM DMA、APU 声道和非线性混音器仍是生产 RTL，
但每个 CPU 周期只运行一个 Verilator 时钟；FPGA 用同步 RAM/prepare-accept 间隔由保持同一地址映射的
仿真异步 RAM 代替，最终 48 kHz box filter 与 DC blocker 在 host 端完成。严格时序/FPGA PCM FIR
回归仍使用 `RomAudioHarness`，因此快速交互路径不会取代精确验证路径。

Verilator 模型线程数也已接入。当前无 PPU 的小模型实测线程同步开销大于并行收益，所以默认值为 1；
可在模型变大后重新基准：

```powershell
pwsh -File scripts/simulator.ps1 -RomPath 'Z:\nes\Donkey Kong (Japan).nes' -VerilatorThreads 4
```

Scala 入口对应参数为 `--verilator-threads 1..8`。Verilator C++ 构建本身仍使用全部可用并行度；
该参数控制的是生成模型的 `--threads`，两者不是同一个开关。

窗口可拖动调整大小：大于原生尺寸时采用整数倍最近邻缩放并居中留黑边；
小于原生尺寸时等比缩小。显示按方形像素处理，暂不模拟 CRT 像素比例或 overscan。
高 DPI 环境使用 GLFW 的实际 framebuffer 像素尺寸，不把窗口逻辑尺寸当成像素。

仅测试显示时，可显式使用 `--video-test`；这不是默认 ROM simulator：

```powershell
sbt 'Sim/runMain famisoc.sim.Simulator --video-test --scale 2 --frames 120 --screenshot generated/video/display.png'
```

截图读取本窗口的 OpenGL backbuffer，不截取桌面或其他应用。
`--frames` 是测试图案提交次数，不是 RTL 周期/帧计数；测试动画也不是 NES 时序源。

依赖为 LWJGL 的 GLFW / OpenGL 模块（沿用 3.4.0 锁版本），支持已配置的
Windows x64 / Linux x64。窗口需要可用的图形桌面及 OpenGL 2.1 或更高的兼容上下文；
WSL 需要 WSLg。初始化失败会明确报错，不会静默降级为空窗口。
Sim 的 `run` / `runMain` 使用独立 JVM，让 GLFW 在该 JVM 的主线程运行，
同时隔离原生库生命周期；无窗口测试不因此 fork。

## 后续 PPU 接口

`FrameBuffer` 是纯 Scala 的 host-side 双缓冲，默认 256×240。
生产者在左上原点坐标写 `0xRRGGBB`，每帧开始清屏，完成后显式发布：

```scala
val frames = new FrameBuffer()
frames.beginFrame()
frames.writePixel(x, y, rgb)        // 或 writeRow(y, rgbScanline)
// 收齐一帧像素后：
frames.endFrame()
```

同一个生产者负责帧生命周期；可以在仿真工作线程使用以上接口。
窗口线程创建 `new SimulatorWindow(frames, title)` 并循环调用 `draw()`，
最后在该线程 `close()`。OpenGL/GLFW 不得由仿真工作线程调用。

窗口只读取已发布的完整帧，RGBA8 上传使用可复用 direct buffer，
帧序号未变化则不重新上传纹理。新帧覆盖旧的待显示帧，队列不会无限增长；
这个策略只影响显示，**不能跳过 CPU/APU 周期或跳过音频样本**；交互 harness 只压缩其间空闲的
NTSC master-clock 边沿，严格时序回归仍逐 master clock 执行。
即使生产者不再产生帧，窗口仍轮询事件，可以关闭；缩放/重绘也不依赖新帧到达。

ROM 任务目前只产生音频，状态面板明确显示 `PPU NOT CONNECTED`。
PPU 完成后应从真实 RTL 的有效像素、坐标和帧边界接入该接口。
颜色索引到 RGB 的转换届时明确实现；本次不定义不存在的 PPU 信号或假装已连接。
所有新增代码与桌面依赖只在 Test/Sim 范围，未修改生产硬件、FPGA 引脚或 Quartus 工程。

## 验证

```text
mise run sim:video
mise run video:device
```

- `sim:video`：无窗口回归，检查通道顺序、原点、帧发布、清屏、错误输入、
  生产者/显示线程之间不读到半帧，以及缩放/黑边/最小化尺寸。由 `mise run sim` 纳入 CI。
- `video:device`：需要 GPU/桌面，真实创建窗口，从 GL 读回 PNG 并检查 RGB、上下方向、
  棋盘像素、帧更新和黑边，再检查调整大小及关闭/重建。输出在 `generated/video/`。
  不在无显示设备的 CI 自动执行。

本机 Windows / RTX 4090 已通过真实窗口读回检查。
统一 ROM 入口已用 `Z:\nes\Donkey Kong (Japan).nes` 做端到端检查：后台自动运行
CPU/APU RTL 并播放 48,000 个 PCM 样本，86 次 APU 写入；无需手动选择音频文件。
同一 ROM 的 1 秒运行基准为：256 样本批量回读的单线程快路径 2.06 秒；32 样本批量回读时
为 4.28 秒；Verilator 2 线程为 6.65 秒、4 线程为 10.53 秒；原始逐 NTSC master clock +
FPGA FIR 路径约 13.2 秒。256 是实测拐点，512 样本的超宽读口反而回落到 2.54 秒。
多线程能力保留，但当前默认选择实测最快值。
另外已验证真实 WSL 仿真子进程在编译阶段取消、退出，并继续接受下一次 ROM 请求。
CLI/输入拒绝、路径引用、framebuffer 和 ROM 格式共 9 项无设备测试通过。
参考：[GLFW 窗口与 framebuffer 尺寸](https://www.glfw.org/docs/latest/window.html)、
[LWJGL 窗口入门](https://www.lwjgl.org/guide)、
[Verilator multithreading](https://verilator.org/guide/latest/verilating.html#multithreading)。
