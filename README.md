# FamiSoC

使用 Scala / Chisel 实现 clock-accurate Famicom FPGA SoC 的试验项目。
首个目标是 NTSC Ricoh 2A03（CPU + APU）与 2C02（PPU）的周期行为。

当前处于仓库初始化阶段：已有可构建的 Chisel 工程、RTL 生成入口、NTSC 时钟使能
骨架及验证流程。**CPU 指令、PPU 渲染、APU 声音、总线及卡带尚未实现，不能运行游戏。**

## 工具链

项目以快速迭代为目标：配置声明兼容范围，锁文件记录本次构建的具体版本。

- `mise.toml`：Java Temurin 21、sbt 1；Scala 限定在 Chisel 支持的 2.13 兼容线。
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

首次执行会下载 JVM 依赖及 Chisel 所需的 firtool。Windows 使用 PowerShell 7。
mise 将 Coursier 与 firtool 缓存放在忽略的 `build/` 目录中；firtool 按操作系统和架构隔离。

日常安装沿用锁文件。主动升级时运行以下命令（更新入口需要 PowerShell 7）：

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
| `mise run test` | Chisel elaboration 冒烟测试，不需要原生仿真器 |
| `mise run generate` | 生成 `generated/FamiSoC.sv` |
| `mise run check` | 检查依赖锁、编译、冒烟测试和 RTL 生成 |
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
