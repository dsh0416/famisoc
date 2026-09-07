# FamiSoC

使用 Scala / Chisel 实现 clock-accurate Famicom FPGA SoC 的试验项目。
首个目标是 NTSC Ricoh 2A03（CPU + APU）与 2C02（PPU）的周期行为。

当前处于仓库初始化阶段：已有可构建的 Chisel 工程、RTL 生成入口、NTSC 时钟使能
骨架及验证流程。**CPU 指令、PPU 渲染、APU 声音、总线及卡带尚未实现，不能运行游戏。**

## 工具链

`mise.toml` 固定 Java Temurin 21、Scala 2.13.18 和 sbt 1.12.4；
`build.sbt` 固定 Chisel 7.7.0 及匹配的编译器插件。
版本组合参考 [Chisel 官方模板](https://github.com/chipsalliance/chisel-template)。
Scala 使用 2.13，以匹配 Chisel 编译器插件。

先安装 [mise](https://mise.jdx.dev/installing-mise.html)，在仓库根目录运行：

```text
mise trust
mise install
mise run check
```

首次执行会下载 JVM 依赖及 Chisel 所需的 firtool。Windows 使用 PowerShell 7。
mise 将 Coursier 与 firtool 缓存放在忽略的 `build/` 目录中；firtool 按操作系统和架构隔离。

| 命令 | 用途 |
| --- | --- |
| `mise run compile` | 编译 Scala / Chisel |
| `mise run test` | Chisel elaboration 冒烟测试，不需要原生仿真器 |
| `mise run generate` | 生成 `generated/FamiSoC.sv` |
| `mise run check` | 编译、冒烟测试和 RTL 生成 |
| `mise run sim` | 生成 RTL 并验证时钟使能及复位，需要 PATH 中有 `iverilog` 和 `vvp` |

Ubuntu / WSL 可用 `sudo apt-get install iverilog` 安装 RTL 仿真器；
在 WSL 内运行 mise 任务时，需在 WSL 内另行安装 mise 和工具链。
GitHub Actions 在 Ubuntu 上执行完整检查及 RTL 仿真。

## 目录

```text
src/main/scala/famisoc/   Chisel 硬件和 RTL 生成入口
src/test/scala/famisoc/   Scala elaboration 测试
sim/                     生成后 RTL 的时序测试
docs/architecture.md     时序约定、实现范围与后续步骤
generated/               生成产物（不提交）
```

尚未选择 FPGA 板卡；PLL、引脚约束、视频/音频物理接口和综合流程将在确定板卡后加入。
