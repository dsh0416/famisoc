# FamiSoC Boot ROM

Boot ROM 与 Chisel 核心、Zig 模拟器、板级工程在同一个仓库维护。
这是实际由 6502 执行并通过 PPU 绘制的固件，不是宿主 UI。

## 构建和运行

在仓库根目录执行：

```text
mise run bootrom:build
mise run bootrom:run
mise run bootrom:test
```

- `bootrom:build` 自动准备锁定的 cc65 工具链，生成并校验 NROM 镜像。
- `bootrom:run` 构建原生模拟器并加载该镜像。
- `bootrom:test` 先构建原生模型，再检查实际固件的启动、全部输出像素、
  菜单选择/确认/返回、按键保持、控制器隔离和复位。
- `bootrom:runtime` 可单独准备最小运行库（旧名 `bootrom:prepare` 保留为别名）。

模拟器键位：方向键对应方向，**Z=A、X=B、右 Shift=Select、Enter=Start**。
失去主窗口焦点时释放按键。输入通过主线程的原子状态传给模型工作线程，
再由 RTL 按 `$4016/$4017` 的串行手柄协议读取。

Windows 需要 Visual Studio C++ 工作负载；Linux 需要 C 编译器和 make。
Python、CMake、cc65 都由根目录 mise 配置提供。固件自身没有单独的 git 仓库、
包管理器或未锁定的系统 cc65 依赖。

## 固定镜像契约

| 项目 | 约束 |
| --- | --- |
| 格式 | iNES 1，mapper 0，NROM-128 |
| PRG | 16 KiB，链接在 `$C000–$FFFF`，镜像到 `$8000–$BFFF` |
| CHR | 8 KiB CHR ROM，图块索引采用 ASCII |
| 名称表 | 水平镜像 |
| 扩展 | 无 trainer、无卡带 RAM、无电池标志 |
| CPU 指令 | NMOS 6502，不使用 65C02 指令 |
| 文件大小 | 24,592 字节：16 字节头＋16 KiB PRG＋8 KiB CHR |

当前原型占用约 1.4 KiB PRG，其余由链接器补齐。超出 PRG 或 RAM 分区会使
链接失败；构建还检查镜像头、大小和三组中断向量。

CPU 内存分配：零页 `$0000–$00FF`、硬件栈 `$0100–$01FF`、
DATA/BSS `$0200–$05FF`、C 软件栈 `$0600–$07FF`。软件栈从 `$0800` 向下增长，
无需默认 NES 运行时假设的 `$6000–$7FFF` 卡带 RAM；没有 heap 或递归。
链接器限制 DATA/BSS，软件栈的运行时最大深度仍需随固件增长检查。

## 源码职责

```text
bootrom/
  src/main.c             菜单状态机
  src/platform.c/.h      PPU 更新队列、手柄、固件平台边界
  src/startup.s          复位、C 初始化、NMI、向量和 iNES 头
  assets/font.json       原创 5×7 字体源数据
  nrom128.cfg            ROM/RAM 链接约束
  toolchain/             宿主工具的跨平台 CMake 构建适配
  tests/smoke.py         项目原生 RTL 模型上的固件回归
scripts/bootrom.py        根构建入口使用的脚本
```

C 主循环先填充一行更新缓冲，再发布 `update_ready`。
NMI 最多传输一行 28 个字符，恢复滚动并递增帧计数；不调用 C 函数，也不使用
cc65 的零页临时变量。菜单字符串和字体位于 ROM，避免占用 CPU RAM。

## 产物与工具链

`generated/bootrom/` 包含 `boot.nes`、拆分的 `boot.prg.bin` / `boot.chr.bin`、
逐字节 hex、链接 map/标签/debug 文件。测试另生成 `boot-preview.png` 和
`test-report.json`。这些都是忽略的生成文件；源码和契约才提交到仓库。

AX4010 和 MiSTer 的固定启动卡带共用构建生成的 `boot_roms.sv` 和 `boot.*.packed.hex`。
按 1 KiB 页面去重，再将物理容量补齐到 2 的幂，完整保留原始地址空间中的
每个字节。当前 PRG、CHR 分别占 4 KiB；完整的 iNES 和拆分镜像保持不变。

cc65 的 `V2.19` 源码地址和 SHA-256 定义在根目录 `mise.toml`，具体解析记录在
`mise.lock`；下载与宿主工具由 mise 安装目录管理。`build/bootrom/` 只保存固件对象
和最小运行库。Windows 使用 Win32 宿主程序以满足该版本将指针存入 `long`
的假设，Linux 使用原生 x64 构建；二者生成同一个 6502 镜像。
V2.19 标签中的工具自报版本号仍是 2.18，因此以锁文件的标签和摘要为准。
只链接上游算术/调用约定辅助例程和 DATA/BSS 初始化，不使用默认 NES 启动、
文本库或文件系统实现。上游许可见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

## 当前边界与下一步

当前菜单能在项目模拟器中交互，AX4010 工程也已接入启动 ROM、CHR 和
水平镜像名称表 RAM，可直接运行同一固件。板级构建、烧录与验证见
[AX4010 README](../fpga/boards/alinx-ax4010/README.md)。
Settings 和 SD 项显示未安装，没有配置文件写入或 EEPROM 保存实现。

后续在同仓库增加：Boot 模式选择、配置 MMIO、EEPROM 控制器和断电安全记录，
并给模拟器提供相同接口及可持久化的 EEPROM 模型。MMIO 在普通游戏模式关闭，
不能因为某个外部 mapper-0 ROM 被加载就自动授予管理接口。
板级物理手柄输入和外部卡带切换仍需接入；当前 FPGA 固定运行内置 Boot ROM，
手柄按钮读取为全部释放。

NROM 镜像格式兼容不意味着普通模拟器支持我们的配置外设；接口接入后仍应保留
能力检测和不可用状态。游戏存档与全局 EEPROM 设置也应使用不同存储对象。
