# Linux Desk

把一台安卓手机变成完整的 **Debian Linux 桌面**：一个完全自包含的 APK，**免 root**、不依赖 Termux app，
首次启动不需要网络（rootfs、X 服务器、音频桥全部内置）。

![screenshot](docs/screenshot.jpg)

## 特性

- **免 root**：普通 app 权限即可运行（不用解锁 bootloader、不用 Magisk、不影响 OTA）；
  基于 seccomp `systrap` 而非 proot 的 `ptrace`，系统调用开销更低——详见[下一节](#为什么不用-proot)
- **Debian bookworm + XFCE 4.18**，中文界面，预装 Firefox ESR（中文语言包）
- **完全离线**：`rootfs.bin` / `prefix.zip` / `tawcroot` 全部打进 APK，运行时不下载任何东西
- **独立包名 `linux.desk`**：与 Termux 共存互不影响，termux 的二进制前缀在安装时原地改写
- **X11 桌面**：vendored termux-x11 的 `libXlorie` 作为根ful X 服务器（`app_process` 启动）
- **2× 整体缩放**（`Gdk/WindowScalingFactor=2`）与 2× 鼠标指针
- **窗口贴边平铺**（拖到左右边缘半屏、拖到顶端最大化）
- **音频**：guest 内 PulseAudio → pipe sink → app 侧 AudioTrack（Firefox/paplay 可直接出声）
- **Android 存储映射**：`/sdcard` 直接挂进 guest，Thunar / Firefox 可读写手机文件
- **蓝牙键盘 / 快捷键条**，粘滞按键有看门狗兜底

## 为什么不用 proot

这两点是这个项目能成立的前提，也是它和 "proot-distro + Termux" 方案最大的区别：

| | proot | **tawcroot（本项目）** |
| --- | --- | --- |
| **需要 root** | 不需要 | **不需要**（普通 app 权限；`PR_SET_NO_NEW_PRIVS` + 非特权 seccomp，不用解锁、不用改 SELinux） |
| 实现方式 | `ptrace`：**每个系统调用**都要 tracer ⇄ tracee 两次上下文切换 | seccomp `RET_TRAP` + **进程内 `SIGSYS`** 处理（gVisor 用的 "systrap" 思路）：只有被过滤器命中的系统调用才陷入，且在同一进程内就地模拟 |
| 系统调用开销 | 随负载线性放大（编译、`apt`、`find` 这类负载尤其明显） | 显著更低——tawcroot 的设计目标就是"同一兼容面下 *meaningfully lower syscall overhead*" |
| 生态兼容 | 假 chroot + 真 Debian rootfs | **完全一致**：同一套 rootfs，`apt`/`dpkg`/XFCE/Firefox 照常用；proot-distro 的 rootfs 可以直接拿来用 |
| root 身份 | `-0` 伪造 | 内置伪造，且按内核语义建模（`getuid`/`setuid`/`setresgid` 都被拦截，`euid==0` 才拥有"能力"） |

换句话说：**免 root + 比 proot 少一层 ptrace 开销 + rootfs/工具链完全复用 proot 生态**。
不需要 root 也意味着不用解锁 bootloader、不用 Magisk、不影响保修和 OTA。

> 本仓库没有附带基准数据：作者在 Termux 里做的对比测试因 proot 环境问题（`can't chmod .../proot-*`）未能跑完，不写不可信的数字。
> 想复现可以对比 `tawcroot -r <rootfs> -- <cmd>` 与 `proot -0 -r <rootfs> <cmd>` 在 `find /usr -type f`、`dpkg -l`、`apt install` 上的耗时。

## 架构

```
┌─ linux.desk (app 进程, bionic) ─────────────────────────┐
│  MainActivity: 解包 assets → 启动 X 服务器 → 启动会话     │
│  AudioTrack 桥 ← /tmp/xd-audio (FIFO) ← PulseAudio       │
└──────────┬──────────────────────────────┬────────────────┘
           │ app_process                  │ tawcroot (fake chroot)
   libXlorie X server (:0)        Debian bookworm guest
                                  xfwm4 / xfdesktop / xfce4-panel / Firefox
```

- `app/` — 启动器、资产解包（`Bootstrap`）、会话环境（`Guest`）
- `lorie/` — vendored termux-x11 Java 层 + 预编译 `libXlorie.so`
- `app/src/main/assets/tawcroot` — 静态 fake-chroot 运行时（来自 TAWC, MIT）
- `notes/` — 架构笔记与踩坑记录，**动手前先读**：
  - [`notes/architecture.md`](notes/architecture.md) — 设计、约束与已知坑（DBus 必须走 TCP+ANONYMOUS、
    xfwm4 的 GLX vblank 崩溃、`wrap_windows` 会挡住贴边平铺、沙箱里 `/proc` 不可见等）
  - [`notes/offline-assets.md`](notes/offline-assets.md) — rootfs / prefix 的重建配方

## 构建

需要 Android SDK（compileSdk 36）与 JDK 17+。两个大资产不入库，构建前需要先准备好：

| 资产 | 大小 | 内容 |
| --- | --- | --- |
| `app/src/main/assets/rootfs.bin` | 443 MB | Debian bookworm arm64 + XFCE + Firefox ESR + zh_CN locale |
| `app/src/main/assets/prefix.zip` | 8 MB | Termux bootstrap 子集（bash/tar/gzip/xkb 数据） |

生成方法见 [`notes/offline-assets.md`](notes/offline-assets.md)。然后：

```sh
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

> `compressDebugAssets` 需要更大堆内存：`-Dorg.gradle.jvmargs=-Xmx3g`。

## 运行

打开 app → 自动解包（首次约几分钟）→ 出桌面。蓝牙键盘直接可用；
底部快捷键条提供 ESC/CTRL/ALT/方向键等。

## 许可证

- 本项目以 [GPL-3.0](LICENSE) 发布：`lorie/` 基于 [termux-x11](https://github.com/termux/termux-x11)（GPL-3.0），
  与 app 同进程链接，故整体须遵循 GPL-3.0。
- `tawcroot` 来自 [TAWC](https://github.com/phie/tawc)（MIT）。
- `rootfs.bin` 内含 Debian 与 Firefox ESR，遵循其各自的发行条款，不在本仓库分发。
