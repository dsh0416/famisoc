# ROM 音频仿真

`FastRomAudio` 接入完整 PPU 和 [Mapper 0、1、2、3、4、7](bus.md#卡带接口)。严格主时钟工具 `RomAudio` 仅执行 NROM。
两者使用 Chisel CPU、DMA、RAM、APU 和 PCM RTL，通过 Verilator 批量采样，再用 LWJGL 3 / OpenAL 播放 48 kHz 单声道 16-bit PCM。
离线工具**先渲染、后播放**，不承诺实时速度。
PCM 不做变速或丢样，播放增益为 0.5。没有图形窗口、键盘或手柄操作。

交互窗口现已迁移至 Zig + SDL3，见 [原生 simulator](simulator-video.md)。本文仅描述保留的离线工具。

## 使用

需要已有的 mise/JDK/Scala 环境；渲染还需要 Verilator、g++ 和 make。
LWJGL 及 Windows x64 / Linux x64 原生库由 sbt 下载，不需要单独安装 OpenAL。
原生音频依赖只在 Test/Sim classpath，生产 RTL 和 Quartus 工程不引入桌面依赖。

先在 Windows PowerShell 7 或支持音频的 WSL 中检查播放设备（不需要 Verilator）：

```text
sbt "Sim/runMain famisoc.sim.RomAudio --self-test"
```

它播放半秒合成测试音，**不是 ROM 或 APU 的声音**。

在 WSL 仓库目录渲染自己的 ROM。需要换页或完整 PPU 时用快速路径，去掉 `--no-play` 可在渲染后播放。

```sh
mise exec -- sbt 'Sim/runMain famisoc.sim.FastRomAudio "build/roms/game.nes" --seconds 10 --out generated/audio/game.wav --no-play'
```

以下命令使用严格主时钟路径渲染并播放 NROM。

```sh
mise exec -- sbt 'Sim/runMain famisoc.sim.RomAudio "build/roms/donkey-kong-japan.nes" --seconds 10 --out generated/audio/donkey-kong-title.wav'
```

Windows 的 `Z:` 网络盘不一定能直接从 WSL 访问。可先用 PowerShell 7 将 ROM
复制到仓库忽略的 `build/roms/`，原始 ROM 不修改，也不要提交 ROM 或生成的 PRG hex。
输出 WAV 旁边会生成 `.apu.csv`，记录 APU 写入的 master-clock 时间戳、地址和数据。
控制台报告 PC、帧数、NMI 数、APU 写入次数、PCM 峰值和非零样本数。

WSL 无音频设备时加 `--no-play`。然后在 Windows 仓库目录播放同一份 WAV：

```powershell
sbt 'Sim/runMain famisoc.sim.RomAudio --play-wav generated/audio/donkey-kong-title.wav'
```

`--play-wav` 不启动 RTL 仿真，只支持本工具写出的标准 48 kHz mono PCM WAV。
设备打开失败会明确报错，已经生成的 WAV 保留。播放端使用四个可复用 OpenAL buffer，
正常完成/异常退出均释放 source、buffer、context 和 device，设备停滞有超时检查。
WSLg 音频需可用的 PulseAudio 服务；无声卡的 CI 使用 `--no-play`，不会伪装播放成功。

## 当前边界

- [CartridgeImage](../src/sim/scala/famisoc/sim/CartridgeImage.scala) 按[原生加载规则](bus.md#卡带接口)解析 NTSC iNES / NES 2.0。即使 ROM 声明了电池，离线工具也从全零 PRG-RAM 开始，不读写 `.sav`。
- `FastRomAudio` 把 `MapperPrg`、`MapperChr` 接入 CPU 总线和 `PpuCore`，支持 CHR 换页、动态镜像、四屏和 MMC3B IRQ。
- 严格主时钟音频回归中的 `AudioPpuStub` **只在仿真中**提供 341×262 的帧计数、VBlank、PPUCTRL.7、
  PPUSTATUS 读清除和简化的 I/O latch。没有 VRAM/OAM、PPUDATA 读缓存、sprite-zero-hit、
  奇数帧跳点、寄存器竞态或真实画面，不能证明完整游戏兼容性。
- 手柄固定为无按键；不会暗中按 Start、跳转游戏音频例程或直接伪造 APU 写入。
  ROM 在标题等待时可以合法静音。遇到静音先看 trace，不应靠测试音冒充游戏音乐。
- CPU 非官方指令及 DMC 播放/DMA 使用共享 RTL 实现；准确性证据见 [AccuracyCoin](accuracycoin.md)。
- 后续为严格主时钟 harness 换入真实 PPU；继续保留无窗口回归。

## 回归

本机已用用户提供的 `Donkey Kong (Japan).nes`（PRG+CHR CRC32 `F863D5BB`）
采集复位后的 10 秒，无任何按键输入：480,000 个样本、600 帧、599 次 NMI、
888 次 APU 写入，PCM 峰值 9,572，非零样本 477,357。Windows OpenAL 默认设备
已完成这份 PCM 的队列播放。该结果证明当前替身下的 ROM 启动音频链路，不代表
已经验证标题画面、完整游戏或与 RetroArch 逐样本一致。
本机采集耗时约 144 秒（不含展开和编译），因此默认先渲染再播放。

```text
mise run sim:rom-audio
```

测试涵盖 ROM 格式和拒绝条件、WAV 有符号样本往返、VBlank/NMI 行为，以及原创测试 ROM
在 NROM-128/256 下从 reset vector 启动、响应 NMI、写真实 APU、产生非静音且不削波 PCM。
快速路径另用 UxROM 测试程序从固定页切换 PRG 页，再检查新页中的 DAC 写入。
采样环形缓冲区每批读取检查溢出和最终样本数；这些测试由 `mise run sim` 自动纳入 CI，
不需要《大金刚》ROM，也不打开声音设备。

参考：[LWJGL OpenAL API](https://javadoc.lwjgl.org/org/lwjgl/openal/AL10.html)、
[NESdev NMI](https://www.nesdev.org/wiki/NMI)、
[PPU 寄存器](https://www.nesdev.org/wiki/PPU_registers)。
