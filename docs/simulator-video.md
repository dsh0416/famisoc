# Simulator framebuffer 与窗口

默认入口现在是 ROM simulator：**加载 `.nes` → 执行 CPU/APU/PPU RTL → 显示完整 PPU 帧并自动播放 APU 输出**。
没有 WAV 加载入口，也不需要手动运行音频渲染命令。
画面来自真实 PPU 背景/精灵取数和 CHR ROM/CIRAM，不是从 ROM 伪造的截图。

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

**默认是持续实时会话**：RTL 每完成一帧就立即发布视频及这帧期间产生的 PCM，不再等待整段预渲染。
`-Seconds 0`（默认）持续运行到停止、换 ROM 或关窗；可用 `-Seconds 1` 设置自动停止的模拟时间上限，最大 120 秒。
若仿真快于真机，worker 会按模拟时间节流到最多 1×；若慢于 1×，不会跳过周期或帧，音频队列耗尽后会等待下一块。
PPU 以每像素 9-bit（6-bit 调色板索引 + 3-bit emphasis）的原始帧跨进程传输，桌面端读取后直接转换；
不再通过逐行仿真控制口读取，也不生成中间 RGB 文件。帧/音频临时块在读取后删除，日志和 APU trace 保存在对应任务目录中。
快速路径按一个 PPU dot 一个仿真时钟、每三个 dot 推进一次 CPU/APU；严格主时钟路径的限制见 [ROM 音频说明](rom-audio.md)。

交互入口默认使用 clock-compressed harness：CPU、OAM DMA、APU 声道、PPU 和非线性混音器仍是生产 RTL，
每个 PPU dot 运行一个 Verilator 时钟、每三个 dot 推进一次 CPU/APU；FPGA 用同步 RAM/prepare-accept 间隔由保持同一地址映射的
仿真异步 RAM 代替，最终 48 kHz box filter 与 DC blocker 在 host 端完成。严格时序/FPGA PCM FIR
回归仍使用 `RomAudioHarness`，因此快速交互路径不会取代精确验证路径。

Verilator 模型线程数也已接入。默认值仍为 1；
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

## PPU framebuffer 接口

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

ROM 任务从真实 RTL 的 `valid/x/y/color/emphasis/frameStart/frameEnd` 逐帧捕获完整画面，
通过固定 NES 调色板转换为 RGB 后才发布到 `FrameBuffer`。窗口不会看到正在写入的半帧。
像素路径会合成背景与每扫描线 OAM 顺序最前的 8 个精灵，支持 8×8/8×16、水平/垂直翻转、背景优先级、左侧裁剪，以及 sprite-zero-hit/overflow 状态。
颜色转换和桌面依赖仍只在 Test/Sim 范围；生产硬件新增的是调色板索引像素接口，尚未修改 FPGA 引脚或 Quartus 工程。

## 验证

```text
mise run sim:video
mise run video:device
```

- `sim:video`：无窗口回归，检查通道顺序、原点、帧发布、清屏、错误输入、
  生产者/显示线程之间不读到半帧、PPU 寄存器/NMI、背景/精灵光栅，以及缩放/黑边/最小化尺寸。由 `mise run sim` 纳入 CI。
- `video:device`：需要 GPU/桌面，真实创建窗口，从 GL 读回 PNG 并检查 RGB、上下方向、
  棋盘像素、帧更新和黑边，再检查调整大小及关闭/重建。输出在 `generated/video/`。
  不在无显示设备的 CI 自动执行。

本机 Windows / RTX 4090 已通过真实窗口读回检查。实时 worker 的有限时长冒烟测试确认在进程结束前
连续发布 `FRAME`/`AUDIO` 块。以 Donkey Kong NROM、WSL Verilator 单线程的 0.1 秒短基准计，
逐帧控制口读取版本约为 0.019×，流式 PPU/PCM 输出和逐 dot OAM 评估后稳定帧约为 0.15×；
绝对速度会随 CPU、文件系统和 Verilator 版本变化。4-thread 模型在该规模下约为 0.088×，因此默认仍为单线程。
设置环境变量 `FAMISOC_PROFILE=1` 会输出每帧的 RTL、PCM、frame 和 trace 分段耗时；
Windows launcher 会把该设置转发给 WSL worker。
另外已验证真实 WSL 仿真子进程在编译阶段取消、退出，并继续接受下一次 ROM 请求。
CLI/输入拒绝、路径引用、framebuffer、PPU 光栅和 ROM 格式无设备测试通过。
参考：[GLFW 窗口与 framebuffer 尺寸](https://www.glfw.org/docs/latest/window.html)、
[LWJGL 窗口入门](https://www.lwjgl.org/guide)、
[Verilator multithreading](https://verilator.org/guide/latest/verilating.html#multithreading)。
