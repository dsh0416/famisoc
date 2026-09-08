# Native simulator profiling — 2026-09-09

## 当前速度与实验结论

当前瓶颈在生成模型内部，距离 1× 仍需要约 3.7–4.2 倍整体提速。三轮均为预热 2 秒、测量 10 秒模拟时间；原始数值见 [JSON](native-profile-2026-09-09.json)。

| 路径 | 三轮实时倍率 | 平均 | 帧 P50 范围 | 帧 P95 范围 |
| --- | --- | ---: | --- | --- |
| Windows/MSVC 默认 headless | 0.2176 / 0.2509 / 0.2480 | 0.2388× | 65.1–75.3 ms | 69.6–79.8 ms |
| Linux/GCC O3 headless | 0.2842 / 0.2669 / 0.2571 | 0.2694× | 56.9–61.8 ms | 63.5–76.8 ms |
| Linux/GCC Os 实验 | 0.2470 / 0.2255 / 0.2340 | 0.2355× | 65.8–71.8 ms | 72.2–82.5 ms |

默认版本大约每墙钟秒产生 14–16 个完整游戏帧；这不是 SDL 绘制刷新率。每轮仍完整输出 601 帧和 480,000 PCM 样本，没有跳过模拟周期。无设备测量中的 underruns=0 不代表真实音频没有欠载。

Windows 的模型推进占工作线程计时平均 99.75%，Linux O3 为 99.66%。`model_s` 是模型调用周围的墙钟计时，包含调度等待，内部指令 profile 为归因提供补充。每 10 秒模拟时间，帧转换/复制约 0.10–0.12 秒，PCM 约 0.002–0.004 秒。就这些工作线程测量而言，消除所有模型外开销也只有约 0.3% 的改善空间，单靠帧转换和 PCM 处理优化不足以接近 1×。该估算不包含并行的 SDL 主线程。

Os 将热点函数从 60,700 缩小为 36,888 bytes（减少 39.2%），但三个配对吞吐分别降低 13.1%、15.5%、9.0%；均值降低 12.6%。两种构建的热点 C++ 源文件 SHA-256 完全相同：`bad33fc1e62e18981091d1550b11ef5d4586e1df0b3af2d8bc0086077184fcd6`。本实验不支持将默认 O3 改为 Os；也说明仅凭代码尺寸或模拟 cache miss rate，不能预测实际收益。没有进一步把变慢归咎于某个未经测量的微架构原因。

VRAM 快照在原生 driver 中连续读取 100 次，平均 **0.631 ms/次**，并核对 CPU 状态、PC、周期及帧计数不变。当前 5 Hz 请求频率对应约 **3.15 ms/墙钟秒（0.32%）** 的模型读取预算；此数字不包含调试窗口绘制、锁竞争或打开窗口后的端到端测量。无需为逐 dot 性能问题优先牺牲调试可视化。

独立 Os 模型通过原生 integration self-test 和 8 组合成 ROM 差分：每组 6 个完整帧、最终图像、PCM、APU 写入及 CPU/NMI 状态一致。仅诊断工具和报告被加入仓库，生产模型/RTL 未修改，因此本轮没有重跑完整 Scala RTL 回归。生成源码、原始 Callgrind 数据及日志保存在本地 `build/native/profile-artifacts/`。

## 模型热点

预热后的采集共执行 3,566,085,650 条指令，覆盖 536,932 dots，约 6,642 条宿主指令/dot。每 dot 有两次 `eval()`；达到 1× 需要每秒推进约 537 万 dots、约 1,074 万次 eval。

| 归因 | exclusive Ir 占比 |
| --- | ---: |
| PPU 相关语句 | 40.37% |
| CPU 相关语句 | 15.77% |
| CPU/总线混合语句 | 6.44% |
| APU 相关语句（含已内联混音表达式） | 8.77% |
| 纯总线语句 | 1.70% |
| 其他混合组件、DMA | 1.91% |
| 顶层/未分类生成语句 | 14.84% |
| runtime、适配层及头文件 | 10.21% |

这些分类互斥，但只是生成源码符号归因；不应重命名为“PPU 耗时 40.37%”。初始 0.1 秒的 PPU 分类为 40.39%，与预热结果接近；这仍只代表该合成 ROM，不能替代复杂游戏 ROM 的 profile。

该 fixture 设置 PPUMASK=`0x0a`（背景开启、sprite 显示关闭），主程序初始化后进入 JMP 循环，并通过 NMI 路径产生 APU 写入。因此不能据此判断复杂 sprite 场景或大量不同 CPU 指令下的模块占比。即使 sprite 显示关闭，生成代码中仍有 sprite 状态与选择计算；只有证明不可见计算不影响后续时序/状态后，才能安全省去对应工作。

函数级热点为 `VNativeConsole___024root___nba_sequent__TOP__0`，占 80.56% 的指令，涵盖状态更新及其后的组合逻辑；`eval_ico` 占 5.03%。其余包括 Verilator 调度、消息队列、TLS 和锁。`fami_run` 适配循环本身约 0.7%（包括内联头文件后的量级），跨 ABI 的调用粒度已经是最多 4096 dots 一批，继续扩大批次不是首要方向。

O3 热点函数机器码大小为 60,700 bytes（59.3 KiB）。Callgrind 的 32 KiB/8-way L1I 模型给出 6.68% 的指令 miss rate；D1 仅 11,878 次 miss / 1,690,055,161 次数据访问。证据更支持代码体积、分支与重复逻辑计算方向，而非大容量 VRAM/PRG 数据访问瓶颈。这不证明真实硬件有同样的 cache miss rate，需 PMU 进一步验证。

生成代码中的可追踪对象包括 PPU 的 sprite 候选/优先选择、sprite 属性动态索引、palette 打包与动态选择，以及 CPU 状态分派/指令解码。对应源码为 `PpuCore.scala` 的 sprite/palette 路径和 `Cpu6502.scala` 的 decode/state 路径。单个优化后的 C++ 行有指令归因漂移，不按“最热一行”机械修改 RTL。

## 下一轮优化优先级

1. **先测试编译器 PGO/LTO 与生成代码布局。** 成本低于修改硬件语义，可针对大热点函数和调度间接调用优化。PGO 的训练 ROM 必须覆盖多种 CPU/PPU/APU 路径；Windows MSVC 与 Linux 分别测试。该建议尚无本轮速度收益证明，不能将缩小代码体积本身当作成功。
2. **PPU sprite/palette 的生成表示。** 对动态 Vec 选择、宽打包/解包、重复候选计算做小规模 A/B，观察宿主指令数与原生吞吐是否同时改善。不要直接把带复位语义的寄存器 Vec 换成无初始化 Mem；需要保持 palette、sprite priority/zero-hit、翻转和逐 dot 时序。
3. **CPU decode/state 与 CPU/APU enable 边界。** CPU/APU 每三 dots 才前进一次，但部分组合逻辑每 dot 被重新计算。研究将仅在取指有效时需要的解码工作集中到对应阶段。不得跳过 PPU 周期，也不能破坏 DMA、总线保持或 IRQ/NMI 可见性；单纯给组合表达式套 `when` 不保证 Verilator 少做计算。
4. **Verilator 通用调度开销。** 每模拟秒约 1,074 万次 eval，会重复经过虚调用、trigger 检测及队列清理。先用编译器去虚化/LTO 验证，再考虑专用调度。不能直接跳过下降沿 eval 或调用内部 `nba` 函数，后者会绕过 settle、trigger 和采样语义，也依赖 Verilator 内部接口。

每项实验应分别检查合成 ROM 的完整帧、PCM、CPU/NMI 状态和 APU 写入序列；修改 RTL 后还要跑既有 CPU/PPU/APU 回归。使用更复杂 ROM 复测，避免优化只对基准的简单循环有利。本轮未改变生产 RTL、线程数或编译默认值。

## 范围和测量方法

分析基于提交 `52202fe`，不修改生产模型或默认编译选项。环境为 Ryzen 9 5950X、128 GiB RAM，Windows/MSVC 与 WSL2 Ubuntu/GCC；工具链版本沿用 [迁移基准](native-benchmark-2026-09-08.md)。模型单线程、Release、关闭 trace 和调试窗口。

使用仓库合成 `nrom-1-h-graphics.nes`：16 KiB PRG、水平镜像，SHA-256 `511031eea2770a1b3dd4bab7b60fa6202ed024d7ffc7aaf62082439ed20557cc`，PRG+CHR CRC32 `4eb9a90f`。吞吐每轮预热 2 秒模拟时间，再测量 10 秒，重复三次；Linux 编译选项实验按 O3/Os 交替顺序运行。已有用户模拟进程和桌面程序保持运行，未停止或暂停；这不是独占机器实验。

宿主为 16 核/32 线程，WSL 可见 32 个逻辑 CPU。最后一轮测量期间一次 Windows CPU 总负载读数为 58%，属于瞬时环境记录而非整个基准的平均值。因此保留各轮分布，不把本次与昨日的微小差异判定为代码回退，也不把交替实验解释为严格受控的统计显著性检验。

Windows 最初一组三轮与 profiling/编译重叠，记录在 `build/native/profile-windows.log`，不用于结论。最终重新测量时没有本任务的并行编译或 profiler。初始化、生成、编译不计入吞吐；没有重新测量旧 JVM 路径或 SDL3 桌面音频，旧数值仅见上一份报告。

函数/行级分析使用 Valgrind Callgrind 3.26.0，独立模型以 `-O3 -DNDEBUG -g` 构建。辅助 driver 先推进 10,738,636 dots（约 2 秒），随后开启 instrumentation，仅采集 536,932 dots（约 0.1 秒）。ROM 加载、预热、快照均不在采集区间内。初始 0.1 秒的另一次采集只用于交叉检查。

Callgrind 的 `Ir` 是执行指令数，不能等同于 CPU 时间；其缓存和分支数据是模拟结果，不是硬件 PMU 计数。优化 C++ 的行号可能合并/移动，组件归因只按生成语句里的符号分类，混合组件保留独立标签，不能把单行开销直接解释为某一 RTL 赋值的真实开销。分析脚本检查 exclusive 指令总和与 profile 总数一致。方法参考 [Callgrind 手册](https://valgrind.org/docs/manual/cl-manual.html)。

## 复现

先按正常流程完成 Linux native build，并生成 `generated/native-reference`。以下在仓库根目录运行；`cmake` 应为 mise 配置的版本，Valgrind 及其开发头文件需可用。输出目录应保留至分析完成，Callgrind 记录的是生成 C++ 的绝对路径。

```bash
p="$PWD/build/native/linux-x64"
q="$PWD/build/native/profile"
cmake -S native -B "$q/model" -DCMAKE_BUILD_TYPE=Release \
  '-DCMAKE_CXX_FLAGS_RELEASE=-O3 -DNDEBUG -g' \
  -DCMAKE_PREFIX_PATH="$p/installed" -DRTL_DIR="$p/rtl" -DMODEL_THREADS=1
cmake --build "$q/model" -j 8
g++ -O2 -I native scripts/native-profile-driver.cpp \
  -L "$q/model" -lfamisoc_model -Wl,-rpath,"$q/model" -o "$q/driver"
LD_LIBRARY_PATH="$q/model:$p/installed/lib" valgrind --tool=callgrind \
  --instr-atstart=no --cache-sim=yes --branch-sim=yes \
  --callgrind-out-file="$q/steady.out" \
  "$q/driver" generated/native-reference/nrom-1-h-graphics.nes
callgrind_annotate --auto=no "$q/steady.out.1"
python3 scripts/profile-callgrind.py "$q/steady.out.1" > "$q/summary.json"
LD_LIBRARY_PATH="$q/model:$p/installed/lib" "$p/app/bin/famisoc" \
  --benchmark --warmup 2 --seconds 10 --repeat 3
# 此次直接运行的 snapshot_mean_ms 才是原生快照时间：
LD_LIBRARY_PATH="$q/model:$p/installed/lib" \
  "$q/driver" generated/native-reference/nrom-1-h-graphics.nes
```

Os 实验使用另一个 build 目录，将 `-O3` 替换为 `-Os`；运行时通过 `LD_LIBRARY_PATH` 选择共享库，不覆盖正常安装。不要把 `-march=native` 加入通用发行物。代码大小与编译选项的实验依据见 [Verilator 优化说明](https://verilator.org/guide/latest/simulating.html#benchmarking-optimization)。
