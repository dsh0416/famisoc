# PPU 表示与 CPU 解码优化 — 2026-09-09

本轮先调整 RTL 表示，再单独验证 simulator 编译参数。基线是提交 `52202fe` 的原生程序，背景 ROM 与前一份 [profiling 报告](native-profile-2026-09-09.md) 相同。原始测量见 [JSON](native-optimization-2026-09-09.json)。

## 实现

- CPU：将逐 opcode 的优先匹配链移到 Scala 展开阶段，生成组合解码 ROM，共享 opcode 索引读取 kind、operation、mode。Verilator 将其生成为直接数组查表。没有增加寄存器、取指周期或总线事务；未知 opcode 的 NOP 回退和 12 个 KIL 行为保留。
- PPU：palette 改为 32 项异步读取存储，Verilator 生成直接数组索引；32 位有效标记在复位时清零，未写入的项返回零，保留原有可见复位行为。
- PPU：sprite 优先选择一次返回 attribute、原 OAM index 和 pixel 三个字段，替代“编码获胜槽位，再分别索引三个向量”。没有 candidate 时仍选择槽位零的字段。
- sprite 寄存器和时序不变。CPU、像素和 VRAM 检查端口共用 palette 读取语义，不增加访问周期。

## 初始平衡 mux 实验（未保留）

同一个 Linux 可执行文件通过 `LD_LIBRARY_PATH` 加载不同模型，模型统一使用原有 CMake Release/GCC O3、1 个模型线程、无 trace。Callgrind 只统计 `fami_run` 内初始 0.1 秒（536,932 dots），不含 ROM 初始化和快照；指令计数不等同于实际耗时。

| 模型 | 宿主指令数 | 相对基线减少 |
| --- | ---: | ---: |
| 修改前 | 3,564,926,475 | — |
| 仅 CPU 解码 | 3,400,561,671 | 4.61% |
| CPU 解码＋PPU 平衡 mux | 3,264,997,627 | 8.41% |

这个实验虽然减少指令数，Linux 三次平均吞吐却从仅 CPU 优化的 0.3069× 降到 0.2996×（基线 0.2902×）。Windows 从 0.2479× 到 0.2641×，但第三次有明显长尾。因此移除平衡 mux，改用上面的 palette 数组表示；这些指令数不代表最终实现。

## Simulator 编译参数

原生模型默认开启 `-O3 --x-assign fast --x-initial fast --no-assert`，Release 共享库开启 IPO/LTO。CMake 检查工具链是否支持 IPO，不支持时配置失败。Windows 实际编译命令含 `/GL`、链接含 `/LTCG:incremental`；Linux 编译与链接均含 `-flto=auto`。宿主 Release 优化保持 MSVC `/O2`、GCC `-O3`。

Verilator 的 `-O3` 控制模型生成优化，与宿主 C++ 优化级别不同。`fast` 可改变未初始化值的选择，因此不能代替复位验证；Scala/ChiselSim 回归及最小 smoke 配置不变。参见 [Verilator 参数说明](https://verilator.org/guide/latest/exe_verilator.html) 和 [CMake IPO 检查](https://cmake.org/cmake/help/latest/module/CheckIPOSupported.html)。

对照构建对同一份 RTL 设置 `-DSIMULATOR_FAST_MODEL=OFF -DSIMULATOR_LTO=OFF`；正常 launcher 默认两者开启。两个开关可以独立关闭，便于后续定位收益来源。LTO 范围是 C++ 模型动态库，不跨越 Zig 与动态库的 ABI 边界。

同一数组版 RTL、预热 2 秒再测 10 秒、三次交错测试的结果如下。这组测量尚未启用 PGO。

| 平台 | 原参数平均倍率 | 新参数＋LTO 平均倍率 | 说明 |
| --- | ---: | ---: | --- |
| Windows/MSVC | 0.3223× | 0.3123× | 本组平均下降 3.1% |
| Linux/GCC（WSL） | 0.3288× | 0.2870× | 新参数前两次 0.3527×、0.3526×，第三次 0.1556×，明显长尾 |

Windows 数组版较此前旧模型的 0.2479× 有明显提升，但新编译参数没有带来额外收益。Linux 新参数最后一次的 frame p95 达 179.076 ms，不能用这组三次平均值断言稳定增益。机器上的用户工作负载保留；不同阶段的测试也不应被当作严格隔离的微基准。全部原始帧分位数、模型/PCM/帧处理和加载时间保存在 JSON 中。

## PGO

默认 launcher 在普通 Release 构建后调用 `scripts/native_pgo.py`。先创建独立采集模型，运行会话自测、1 秒背景场景和四组各 1 秒 sprite 场景，检查非空 profile，再在同一构建目录生成使用 profile 的动态库。最终自测通过后才安装优化库。`native:build:base` 可生成无 PGO 对照。

Windows 使用 `/FASTGENPROFILE:COUNTER64` 和 `/USEPROFILE`，配合完整 `/LTCG`；最初尝试的 `/GENPROFILE:EXACT` 路径采集开销很大，改为函数计数采集。Linux 使用 `-fprofile-generate` 和 `-fprofile-use`，采集时使用原子计数，使用时把缺失/不匹配 profile 作为编译错误。参见 [MSVC 采集选项](https://learn.microsoft.com/en-us/cpp/build/reference/genprofile-fastgenprofile-generate-profiling-instrumented-build?view=msvc-170)、[MSVC 使用 profile](https://learn.microsoft.com/en-us/cpp/build/reference/useprofile?view=msvc-170) 和 [GCC 采集参数](https://gcc.gnu.org/onlinedocs/gcc/Instrumentation-Options.html)。

缓存按平台、线程数、编译器配置、CMake 版本、RTL、适配代码、训练脚本和 Zig 可执行文件的内容计算哈希。成功标记同时保存优化库的 SHA256，避免复用被替换的库；失败重试创建新 profile 目录，避免混入残余计数。锁保护同一缓存目录免于并发训练。PGO 数据不提交到仓库。

Windows 最终 PGO 构建已通过会话自测、12 组 ROM 差分及再次调用的缓存命中验证。MSVC 的 6 份计数文件在 DLL 旁生成，脚本收集到 PGD 目录后进行 profile-use 链接。该次采集构建约 15.2 秒、训练约 48.9 秒、优化构建及自测约 12.4 秒；耗时依赖宿主负载，缓存命中不重复训练。

后续验证按项目分工仅在 Windows 本地执行；Linux 交由其他环境验证，不再用 WSL 进行本轮 PGO 性能验收。上述 Linux 数据保留为已经完成的历史实验记录。

Windows 最终交错三次对照（相同 RTL、fast-X、Verilator O3、LTO、单线程，预热 2 秒并测量 10 秒）：

| 配置 | 平均实时倍率 | 相对无 PGO |
| --- | ---: | ---: |
| 无 PGO | 0.3207× | — |
| PGO | 0.3436× | +7.14% |

每次都输出 601 帧、480,000 个 PCM 样本。这是 headless 吞吐增益，仍未达到 1×。完整三次结果、动态库 SHA256、训练 ROM 校验值及训练阶段耗时见 JSON 的 `pgo.windows`。本组没有同时运行本任务的编译、训练或 Linux 基准。

## 差分与新增场景

生成新的参考结果时使用的是事先保留的旧二进制，没有用修改后的 CPU/PPU 重新生成 oracle。原有 8 组 ROM 覆盖 16/32 KiB PRG、水平/垂直镜像和背景/音频场景。新增 4 组 `sprites-8x8-h/v`、`sprites-8x16-h/v` 覆盖：

- 多 sprite 重叠、优先级、水平/垂直翻转、每行超过 8 个 sprite；
- 8×8 与 8×16 模式、两个 CHR bank、两种 nametable 镜像；
- NMI 中移动 sprite、OAM DMA、更新调色板、切换 greyscale/emphasis 和 APU 写入；
- 主循环混合算术、逻辑、移位、堆栈、读改写和分支指令。

每个 ROM 比较 6 个完整帧、最终原始图像、PCM、APU 写入序列和 CPU/NMI 状态。Linux 的 CPU 单项和组合模型、Windows 的组合模型均匹配全部 12 组。新增 ROM 是回归/吞吐补充，仍不能替代真实游戏的性能分布；FPGA 布局布线和面积不在本轮测量范围内。

复现新增场景（先保留旧程序及其模型共享库/SDL3 依赖）：

```powershell
python scripts/native-optimization-fixtures.py build/native/optimization/reference
foreach ($rom in Get-ChildItem build/native/optimization/reference -Filter '*.nes') {
    & $oldSimulator --headless --rom $rom.FullName --seconds 0.1 `
      --capture (Join-Path $rom.DirectoryName $rom.BaseName)
    if ($LASTEXITCODE -ne 0) { throw 'Baseline capture failed' }
}
mise run native:compare:existing -- `
  --reference build/native/optimization/reference --executable $newSimulator
```

`CpuDecodeSpec` 保留了优化前的优先解码器，穷举全部 256 个 opcode 与新查表结果比较。`PpuSpec` 增加了全部 32 个 palette 物理项、CPU 镜像地址及复位归零验证。

验证结果：初始 CPU＋平衡 mux 版本的完整 `Sim/test` 的 16 个 suite、27 项测试全部通过，包括 151 个正式 opcode 的 9,681 条独立状态/总线轨迹、DMA、PPU priority/zero-hit/overflow 和离线音频路径。随后新增 palette 测试也通过。

最终 palette 数组版本重新运行 `Sim/testOnly famisoc.sim.PpuSpec`，5 项全部通过。Linux 原参数、Linux 新参数＋LTO、Windows 新参数＋LTO 均通过 native integration self-test 及全部 12 组 ROM 差分；覆盖重启、jam、取消与无副作用 VRAM 快照。CPU 解码未再修改，没有重复运行耗时较长的 9,681 条向量测试。

本次性能测量是无节流 headless 吞吐，不含 SDL3 桌面呈现和音频设备。记录中的零 underrun 不构成真实设备不断音的证明。没有重新进行桌面设备验收，也没有声称达到 1× 实时速度。
