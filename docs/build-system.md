# 构建入口

所有宿主脚本使用 Python 标准库；`mise.toml` 是任务关系的唯一入口。
Python 不调用其他构建任务，也不执行 `mise run`。CMake、sbt、Zig build
继续负责各自编译器的增量构建。安装工具需要的 `mise exec` 只负责提供工具环境。

```text
mise install --locked
mise run native:test
mise run bootrom:test
mise tasks deps bootrom:test
mise tasks deps update
```

## 命名空间和依赖

| 入口 | 自动完成的前置步骤 |
| --- | --- |
| `rtl:compile` / `rtl:test` / `rtl:generate` | 对应 sbt 操作 |
| `rtl:check` | 在一次 sbt 会话中检查锁、编译、测试并生成 RTL |
| `sim:*` | Scala/ChiselSim 回归及音频生成 |
| `native:build:base` | `native:prepare` 与 `native:rtl` → `native:model` → `native:app` |
| `native:build` | 整机 RTL → `native:pgo`（训练或命中缓存） |
| `native:test` | 原生构建和独立 `native:smoke` → Zig/模型回归 |
| `native:mappers` | `native:app`、`native:split:model` 和 `native:realtime:model` → 三个后端使用合成 ROM 检查 [Mapper 1、2、3、4、7](bus.md#卡带接口) |
| `native:run`（别名 `simulator`、`native:realtime:run`） | `native:realtime:pgo` → 启动实时模拟器，透传 CLI 参数 |
| `native:rtl:run` | `native:build` → 启动整机 RTL 模拟器 |
| `native:compare` | 原生构建和 `native:reference` → 差分比较 |
| `native:bench` | `native:build` → 整机 RTL 基准测试 |
| `bootrom:build` | `bootrom:runtime` → 编译并验证 NROM 镜像 |
| `bootrom:test` / `bootrom:run` | 固件和整机 RTL 模型构建 → 验证或运行 |
| `fpga:ax4010:test` | 三组时钟比例下的 VGA/SDRAM 回归 |
| `fpga:mister:test` / `fpga:mister:build` | 生成固定 Boot ROM 和整机 RTL，再运行 Verilator 板级回归或用 Quartus 17.0.2 编译 DE10-Nano RBF |
| `cpu:vectors:import` | 重新提取固定提交的 CPU 向量子集 |
| `tools:update` | 升级兼容范围内工具 → 两平台锁 → 同步 sbt 版本 → 安装 |
| `update` | 工具更新 → 库锁更新 → `rtl:check` |

`depends` 调度并去重前置任务。`wait_for` 仅在相关任务也被调度时排序，
用于更新链与共享 sbt 工作目录；单独执行 `check` 不会触发升级。
`compile`、`test`、`generate`、`check`、`simulator`、`audio` 及设备测试旧名字保留为别名。
多入口同跑使用 `mise run native:test ::: bootrom:test`，公共构建只执行一次。

```text
mise run native:run -- --rom "path with spaces/game.nes" --scale 3
mise run native:run -- --benchmark --rom "game.nes" --warmup 2 --seconds 10 --repeat 3
mise run native:bench -- --rom "game.nes" --desktop
mise run native:build:base
mise run native:bench:existing
```

`native:bench:existing` 和 `native:compare:existing` 复用已安装的整机 RTL 产物。
实时启动任务默认设置 `FAMISOC_SPLIT_WORKERS=2`，每个 Verilator 模型使用一个线程。整机 RTL 的模型线程数由 `FAMISOC_MODEL_THREADS` 设置（1–8，默认 1）。
Windows 需要 Visual Studio C++ 工作负载和 SDK；
Linux 需要 C/C++、make、flex/bison 以及 SDL 的系统开发库。AX4010 测试在 Windows
通过 WSL 执行同一份 Python 文件，WSL 需安装 Python 3 和 Verilator/g++/make。

## cc65 和缓存

`mise.toml` 中的 `http:cc65` 固定源码 V2.19、SHA-256、归档格式和 `bin` 路径。
`depends = ["python", "cmake"]` 声明安装顺序，Python postinstall 配合
`bootrom/toolchain/CMakeLists.txt` 编译四个宿主工具。当前 mise 的安装钩子不保证
已安装工具在 PATH 中，因此钩子用 `mise exec python cmake` 显式激活配置内版本。
下载、校验与安装位置归 mise 管理；不再维护独立 cc65 JSON 锁或下载器。
这使用 mise 的 [HTTP 后端](https://mise.jdx.dev/dev-tools/backends/http.html)
及 [工具安装钩子](https://mise.jdx.dev/dev-tools/#tool-postinstall-commands)。

Windows 编译 Win32 cc65，避免上游把指针存入 `long` 的 LLP64 问题；Linux 编译 x64。
V2.19 工具自报 2.18，以 mise 中的标签和摘要为准。cc65 不参与自动升级，
升级时显式更改版本、URL 和 SHA-256。修改安装适配代码后执行
`mise install --force http:cc65` 重建已安装工具。

`build/native/<platform>` 保存原生依赖、RTL、模型和 PGO；
`build/bootrom/<platform>` 只保存固件对象和最小运行库。
Linux Zig 缓存在 Linux 用户缓存目录，防止 WSL 的 DrvFS 可执行文件重命名问题。
固件发布产物仍在 `generated/bootrom`。PGO 缓存包含编译器、RTL、实现、训练脚本和
可执行文件摘要；脚本迁移后的第一次原生构建会重新训练。
