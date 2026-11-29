# linux.desk — architecture

A self-contained Android app that turns the phone into a Linux desktop.
**No dependency on the Termux app or the Termux:X11 app**: both are bundled.
It coexists with a real Termux install because its package name differs.

## The one hard constraint: the app id must be 10 characters

Termux binaries hard-code
`--prefix=/data/data/com.termux/files/usr` in `.dynstr`/`.rodata`, in script
shebangs and in symlink targets. Redoing that for 2000+ packages is not an
option, so the app rewrites the prefix in place:

```
/data/data/com.termux   (22 bytes)
/data/data/linux.desk   (22 bytes)   <- 10-character package name
```

Same length ⇒ no section offset shifts ⇒ the ELF stays valid. Verified on
`bin/bash`, `bin/ls`, `bin/apt` from a real bootstrap: size unchanged, section
headers intact, `com.termux` occurrences drop to 0, and the only form present
is the full `/data/data/com.termux` path (no bare `com.termux`), so the rule is
a single exact string replacement.

**Changing the app id later invalidates every rewritten artifact.**

## Two Android facts that shape the app

- **The rewrite target is `/data/data/<pkg>`, not `getDataDir()`.** Modern
  Android returns `/data/user/0/<pkg>` (two bytes longer), which would break
  the length-neutral rewrite. `/data/data/<pkg>` is a symlink to the same
  place, so every path handed to the guest uses that form.
- **`targetSdk` must stay at 28.** From `untrusted_app_29` on, SELinux no
  longer allows `execute` on `app_data_file`, so `exec` of a bundled userland
  fails with `error=13 Permission denied` — a bundled Termux prefix would be
  dead weight. Termux itself pins 28 for exactly this reason. (Play policy
  would reject it; this app is sideloaded.)

## Components

| Layer | What | Source |
| --- | --- | --- |
| Userland | Termux's bionic prefix (`files/usr`), prefix-rewritten | Termux bootstrap zip (bundled or downloaded once) |
| Display | `libXlorie.so` (X server + Android surface), runs in-app | built from termux-x11 sources |
| Guest (optional) | Debian/Ubuntu rootfs via **tawcroot** (fake chroot, systrap) | TAWC's `tawcroot/` (MIT) |
| UI | One Activity: setup + "start desktop" | this repo |

## Why this shape

- Bundling beats depending: no "install Termux first", no
  `allow-external-apps`, no cross-app file access (Android's sandbox blocks it
  anyway — an external app cannot reach Termux's `$PREFIX/tmp/.X11-unix`).
- The X display must live in the same uid as the clients: Xlorie runs in our
  process, so the socket is in our data dir and every client we start can
  reach it.

## Verified on the target device (2026-11-28)

- `tawcroot` (aarch64, bionic) runs an Ubuntu 24.04 rootfs inside Termux:
  `id` → fake root, `apt-get update` → 38 MB, and an X client started inside it
  appears on **Termux:X11's** display next to Termux's own XFCE
  (`xlsclients` shows both). So the three pieces do compose.
- Prefix rewriting: see above.

## Vendored display stack (M2)

`lorie/` is termux-x11's `lorie` module, vendored: 23 Java files
(`com.termux.x11.*`), its resources and manifest. Two deviations:

- **No C sources.** `LorieView` and `CmdEntryPoint` both
  `System.loadLibrary("Xlorie")`, i.e. every native piece (X server + lorie
  compositor) is the prebuilt `libXlorie.so` from `jniLibs/arm64-v8a/`
  (3.3 MB, NEEDED only `libGLESv2`/`libEGL`/`libandroid` — it uses the phone's
  own EGL, no libhybris needed).
- **Hand-written AIDL endpoints.** The IDL compiler is unusable here (the
  SDK's `aidl` is an x86_64 binary; Termux's package is broken). Both ends of
  `ICmdEntryInterface`/`IRemoteCmdImterface` live in this APK, so
  `*.java` replacements implement the same transaction codes; the wire format
  only has to be self-consistent.

The X server runs as `app_process ... com.termux.x11.CmdEntryPoint :0` with
`CLASSPATH` pointing at our own APK (Termux:X11 uses a separate loader APK plus
a signature check; one APK makes that unnecessary). It broadcasts its binder to
`com.termux.x11.CmdEntryPoint.ACTION_START`, which `LorieApp$Receiver` (from the
vendored manifest) hands to the display Activity.

## Hard-won environment facts (verify before "simplifying")

| Fact | Why it matters |
| --- | --- |
| `targetSdk` must be **28** | `untrusted_app_29+` may not `exec` from its own data dir (`error=13`), so a bundled userland would be dead weight. Termux pins 28 for the same reason. |
| The rewrite target is `/data/data/<pkg>`, not `getDataDir()` | `getDataDir()` returns `/data/user/0/<pkg>`, two bytes longer — the length-neutral prefix rewrite then cannot work. |
| The guest session bus is **TCP + ANONYMOUS** | tawcroot's fake root makes `SCM_CREDENTIALS` fail with EPERM, so EXTERNAL (unix) breaks GLib clients and libdbus picks EXTERNAL on TCP if offered. ANONYMOUS sends no credentials; binding to loopback inside the app's netns is the trade. |
| `xfconfd` is not on `PATH` and has only `--version/--backends/--daemon` | Passing `--debug` makes it exit instantly; without the daemon the panel reports "channel contains no properties", "Failed to store the number of panels" and falls back to a 280x50 bar. |
| Install XFCE **with** Recommends | `xfconf` (the daemon), themes and icon caches live there; `--no-install-recommends` yields a desktop that cannot read or store its own settings. |
| Never `pgrep/pkill -f <pattern>` with a pattern that appears in the script | It matches the script's own `sh -c` argument: `pgrep` skipped starting dbus, `pkill` killed the session (rc=143). |
| UI scaling is `Gdk/WindowScalingFactor=2` | X11 has no whole-UI scaling: `/Xft/DPI` only changes font metrics (the panel keeps its pixel height and looks mismatched). The GTK scale factor scales icons/padding/text/panel together, at the cost of halving the logical screen (1400x936 → 700x468). No per-DPI knobs are kept. |
| No input method in the guest | fcitx was removed (packages + env + autostart): X11 IME needed guest-side engines and never became reliable here. Typing happens in the terminal/App UI instead. |
| No snap packages in the guest | `snapd`'s postinst needs `CAP_SETFCAP` (real root) and a running systemd; it fails and leaves dpkg half-configured. Ubuntu 24.04's `chromium`/`firefox` are snap transitional packages, so a `no-snap.pref` pin is installed and native browsers (`epiphany-browser`, `falkon`, `qutebrowser`) are the options — or a Debian rootfs, where both are real debs. |
| `xfce4-session` is not used | Its children do not come up in this environment; the components are started directly, and the shell lives on `sleep infinity` because X resets when the last client goes. |

## Guest details that need a line of setup

- `x-terminal-emulator` is a Debian **alternatives** symlink. `xfce4-terminal`
  is installed but nothing registers it, so XFCE's terminal buttons (panel
  launcher, Thunar "Open Terminal", appfinder) fail with "Failed to execute
  child process /usr/bin/x-terminal-emulator". The session registers it via
  `update-alternatives` (plain symlink as fallback) and writes
  `~/.config/xfce4/helpers.rc` (`TerminalEmulator=xfce4-terminal`), which is the
  other place exo looks.
- The pointer is drawn by the X server, which runs as a bionic process outside
  the guest and cannot see the guest's `/usr/share/icons`: libXcursor falls back
  to the unscalable core cursor. `XCURSOR_PATH/XCURSOR_THEME/XCURSOR_SIZE` are
  set in the X server's own environment (path = `<rootfs>/usr/share/icons`,
  size 48 = 2x of 24).

## One launcher icon

The vendored `lorie` module's own manifest declares `MAIN`/`LAUNCHER` (and
`SECONDARY_HOME`) on `com.termux.x11.MainActivity`, so the merged manifest
shipped two launcher entries. That Activity is started explicitly by class name,
so the filters are removed in `lorie/src/main/AndroidManifest.xml`; `aapt2 dump
badging` then reports a single `launchable-activity: linux.desk.MainActivity`.

The app icon is a vector (adaptive icon for API 26+, `layer-list` fallback for
24–25): a desktop window with a `>_` prompt, `#1B1B22` background and `#4FC3F7`
frame.

## Milestones

- **M1**: bootstrap the bundled prefix (zip → extract with unix modes →
  rewrite → run `bash -c 'echo ok'` in-app). Proves the foundation.
- **M2**: Xlorie in-app: Activity + ANativeWindow + EGL + touch/keyboard →
  one fullscreen X screen; run `xterm` from the prefix.
- **M3**: desktop session (XFCE from Termux's apt) + CJK (`fonts-noto-cjk`,
  locale) + IME (Android IME via `InputConnection` → `xterm`/GTK keysyms, or
  fcitx5 in-guest as fallback).
- **M3 (B path, in progress)**: Debian guest through **tawcroot** — Ubuntu base
  rootfs downloaded once, extracted with the prefix's own `tar`, XFCE + fcitx5
  installed with apt, session started as the tawcroot child of this app. The
  guest's X clients reach the compositor through the bind
  `<prefix>/tmp/.X11-unix → /tmp/.X11-unix`, and its session bus is TCP +
  `DBUS_COOKIE_SHA1` (fake root breaks unix SCM_CREDENTIALS).

## Disk

A Termux prefix with XFCE is ~2–2.5 GB; a Debian rootfs adds ~1–1.5 GB. The
device currently has ~4.5 GB free, so M4 must stay optional and purgeable.

## 音频

guest 里的 PulseAudio 用 `module-pipe-sink` 把 PCM 写进 `/tmp/xd-audio`
（宿主可见 `<rootfs>/tmp/xd-audio`），app 用 `O_RDONLY|O_NONBLOCK` 读它并写入
`AudioTrack`（44100/双声道/s16，非阻塞写）。Firefox、paplay 等有 PA 后端的程序
直接可用；ALSA-only 的程序通过 `/etc/asound.conf` 的 `type pulse` 也走同一条路。

三个必须知道的约束（都在设备上实测过）：

| 现象 | 原因 | 处理 |
| --- | --- | --- |
| PA 客户端刚认证就被断 | PA 的 unix socket 会传 fd（SCM_RIGHTS），tawcroot 把它弄坏（和 D-Bus 的 SCM_CREDENTIALS 同类） | 客户端走 `module-native-protocol-tcp`（TCP 不传 fd），`PULSE_SERVER=tcp:127.0.0.1:4713` + `~/.config/pulse/client.conf` |
| 新 PA 的 TCP 模块 bind 失败、客户端连到死掉的旧 PA | 上次的 daemon 还占着 4713 | app 读 PA 自己写的 `tmp/xd-rt/pulse/pid` 杀进程；会话里同样按 pid 文件杀。`/proc` 和 `pkill` 在沙箱里看不到别的进程 |
| 读到 0 字节、PA 阻塞 | FIFO 被 PA 重建后 app 还握着旧 inode；且阻塞写会卡住整个泵 | `Os.stat().st_ino` 跟 inode（Android 上 `java.nio` 没有 `unix:ino`）；`AudioTrack.WRITE_NON_BLOCKING` + 部分写循环 |

## Firefox 的标题栏

目标：只要 Firefox 自己那条（标签栏），不要 xfwm4 再画一条。查到的三条路：

| 方案 | 结果 |
| --- | --- |
| `browser.tabs.inTitlebar=1`（Firefox CSD） | ❌ XFCE 不是 CSD 桌面，Firefox 仍用服务端装饰，反而变成两条 |
| `xprop -f _MOTIF_WM_HINTS 32c -set ...` | ❌ xprop 只能设 `CARDINAL` 类型，而 xfwm4 用 `XGetWindowProperty(req_type=_MOTIF_WM_HINTS)` 严格匹配类型（`hints.c:147`），类型不符时返回 0 项 → 提示被忽略 |
| `devilspie2` | ❌ 0.44 只有 `decorate_window()`（无参数、只加装饰），没有 undecorate |
| **最大化 + `borderless_maximize` + `titleless_maximize`** | ✅ 有效 |

xfwm4 有两个独立开关（`settings.c:735`）：`borderless_maximize`（去边框）和
`titleless_maximize`（去标题）。**两个都要开**，否则最大化后标题栏仍在。
会话里用 `wmctrl -i -r <id> -b add,maximized_vert,maximized_horz` 把 Firefox 窗口最大化，
`_NET_FRAME_EXTENTS` 变成 `0,0,0,0`，标题栏彻底消失。

代价：Firefox 总是全屏（手机上其实是想要的状态）；还原/移动要靠面板的窗口按钮菜单或
`Alt`+拖拽，因为已经没有标题栏可拖。
`wmctrl` 目前只装在设备上的 rootfs 里，**重建镜像时要加进包列表**，否则新装环境里
自动最大化会静默失效（手动拖到顶端最大化仍然有效）。

## 陈旧守护进程（踩过三次）

`/proc` 在沙箱里看不到别的进程（`/proc/<pid>/cmdline: Permission denied`），所以
`pkill` / `/proc` 扫描都不可靠。PulseAudio、dbus-daemon、xfconfd 都出现过"上一会话的实例
占着端口/总线名，新实例静默失败"。统一做法：**启动时把自己的 pid 写进 `/tmp/xd-*.pid`，
下次会话先按这个文件 kill**。
