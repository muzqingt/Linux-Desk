package linux.desk

import android.content.Context
import java.io.File

/**
 * The **tawcroot** guest: a Debian rootfs run inside this app's data dir, with
 * no root and no ptrace-per-syscall. tawcroot emulates chroot and the
 * path-bearing syscalls with a seccomp filter plus an in-process SIGSYS
 * handler, so the whole process tree runs "inside" the rootfs at near-native
 * speed.
 *
 * Two environment facts are load-bearing (see notes/architecture.md):
 *  - the session bus is **TCP + ANONYMOUS**: tawcroot's fake root makes any
 *    client that sends `SCM_CREDENTIALS` fail with EPERM, so nothing may
 *    authenticate by credentials;
 *  - the compositor's X socket is bound at `/tmp/.X11-unix`, the path libxcb
 *    hard-codes for a local display.
 */
internal object Guest {
    const val BUS_PORT = 55558

    fun rootfsDir(dataRoot: File): File = File(dataRoot, "files/guest/rootfs")

    /** tawcroot is a static binary shipped as an asset; it has to live in app
     *  data, which targetSdk 28 still lets us exec. */
    fun binary(ctx: Context, dataRoot: File): File {
        val out = File(dataRoot, "files/tawcroot")
        if (!out.exists() || out.length() == 0L) {
            out.parentFile?.mkdirs()
            ctx.assets.open("tawcroot").use { input ->
                out.outputStream().use { input.copyTo(it) }
            }
        }
        out.setReadable(true, false)
        out.setExecutable(true, false)
        return out
    }

    /** Where the guest sees Android's shared storage. */
    fun androidStorage(): String {
        // /storage/emulated/0 is FUSE and needs the storage permission; the app's
        // own external directory always works, so fall back to it.
        val shared = File("/storage/emulated/0")
        return if (shared.canRead()) shared.absolutePath
        else "/storage/emulated/0/Android/data/linux.desk"
    }

    /**
     * Android inside the guest: /system + /apex + /linkerconfig are what the bionic
     * `am`, `pm`, `input`, `screencap`, `settings`… need, and /sdcard is the shared
     * storage. Everything is skipped when the source is missing, so this stays
     * safe on other ROMs.
     */
    fun binds(prefix: File, rootfs: File): List<String> {
        val list = mutableListOf(
            "/dev:/dev",
            "/proc:/proc",
            "/sys:/sys",
            "${prefix.absolutePath}/tmp/.X11-unix:/tmp/.X11-unix",
        )
        for (dir in listOf("system", "apex", "linkerconfig", "product", "system_ext", "vendor", "odm")) {
            if (File("/$dir").exists() && File(rootfs, dir).isDirectory)
                list += "/$dir:/$dir"
        }
        val storage = androidStorage()
        if (File(storage).isDirectory)
            list += "$storage:/sdcard"
        return list
    }

    fun args(binary: File, rootfs: File, binds: List<String>, argv: List<String>): List<String> {
        val cmd = mutableListOf(binary.absolutePath, "-r", rootfs.absolutePath)
        binds.forEach { cmd += listOf("-b", it) }
        cmd += "--"
        cmd += argv
        return cmd
    }

    /**
     * PulseAudio plumbing: a pipe sink that writes raw PCM into the FIFO the app
     * turns into an AudioTrack. Written on every start so an older rootfs (or a
     * wiped /etc) still works.
     */
    fun ensureAudioConfig(rootfs: File) {
        val pulse = File(rootfs, "etc/pulse").apply { mkdirs() }
        File(pulse, "xd.pa").writeText(
            """
            # auth-anonymous: under tawcroot the daemon believes it is root while
            # SO_PEERCRED reports the real uid, so the default same-user check
            # drops every client connection.
            load-module module-native-protocol-unix auth-anonymous=1
            # The unix socket cannot be used at all here: PulseAudio passes file
            # descriptors over it (SCM_RIGHTS) and tawcroot mangles that, so every
            # client dies right after authenticating. Over TCP there is no fd
            # passing, so this is the protocol the guest actually uses.
            load-module module-native-protocol-tcp auth-anonymous=1 port=4713 listen=127.0.0.1
            load-module module-pipe-sink file=/tmp/xd-audio format=s16le rate=44100 channels=2 sink_name=xd
            set-default-sink xd
            """.trimIndent() + "\n",
        )
        File(pulse, "daemon.conf").writeText("enable-shm = no\n")
        File(File(rootfs, "root/.config/pulse"), "client.conf").apply { parentFile?.mkdirs() }
            .writeText("default-server = tcp:127.0.0.1:4713\n")
        // ALSA-only programs go through PA as well.
        File(rootfs, "etc/asound.conf").writeText(
            "pcm.!default { type pulse }\nctl.!default { type pulse }\n",
        )
    }

    /**
     * Chromium-based programs cannot bring up either sandbox:
     *
     *  - the setuid `chrome-sandbox` helper needs a real uid 0, but /data is
     *    mounted `nosuid,nodev` and tawcroot only fakes getuid() in libc while
     *    the kernel still sees the app uid;
     *  - the fallback, unprivileged user namespaces, is refused outright:
     *    `unshare -U` returns EINVAL on this kernel/SELinux policy.
     *
     * So they all have to run with --no-sandbox. Debian's chromium wrapper
     * sources every file in /etc/chromium.d, which makes this the one place a
     * default flag can live; Electron is handled by ELECTRON_DISABLE_SANDBOX in
     * env() above. Written on every start (like the PulseAudio config) so a
     * re-extracted rootfs picks it up without touching the image.
     */
    fun ensureNoSandbox(rootfs: File) {
        val dir = File(rootfs, "etc/chromium.d").apply { mkdirs() }
        File(dir, "99-no-sandbox").writeText(
            """
            # linux.desk: neither the setuid helper nor user namespaces work in
            # this guest, so chromium has to start without its sandbox.
            # (Same under proot: this is an Android kernel/SELinux limit, not a
            # tawcroot one.) /dev/shm does not exist on Android either -- if a
            # page ever dies with a shared-memory error, add
            # --disable-dev-shm-usage here as well.
            CHROMIUM_FLAGS="${'$'}CHROMIUM_FLAGS --no-sandbox"
            """.trimIndent() + "\n",
        )
    }

    /**
     * Our X display number. **Not 0**: Android's own Xwayland (a system process,
     * uid 7888) binds the abstract socket `@/tmp/.X11-unix/X0` whenever it runs,
     * and libxcb tries that abstract name *before* the filesystem socket. A
     * connect() to someone else's abstract socket fails with EACCES (SELinux),
     * xcb does not fall back, and every guest client dies with "cannot open
     * display :0" even though our server is listening on the path socket.
     * 77 is far from the 0/1/2 that Xwayland and other apps use.
     */
    const val DISPLAY_NUM = 77
    const val DISPLAY = ":$DISPLAY_NUM"

    fun env(): Map<String, String> = mapOf(
        // /system/bin last: `am`, `input`, `screencap`, `settings` live there, and
        // keeping it behind the Linux paths means `ls`/`sh`/`tar` stay Debian's.
        "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/system/bin:/system/xbin",
        "HOME" to "/root",
        "TERM" to "xterm-256color",
        "DISPLAY" to DISPLAY,
        // Debian's zh_CN locale is generated in the image, so the desktop comes
        // up in Chinese; LANGUAGE lets gettext fall back to plain "zh".
        "LANG" to "zh_CN.UTF-8",
        "LANGUAGE" to "zh_CN:zh",
        "TMPDIR" to "/tmp",
        "XKB_CONFIG_ROOT" to "/usr/share/X11/xkb",
        // The pointer is drawn by the X server, so GTK's 2x scale factor does
        // not touch it: it stays at Xcursor's 24 px default, i.e. half size on
        // a 2x desktop.
        "XCURSOR_THEME" to "Adwaita",
        "XCURSOR_SIZE" to "48",
        // PulseAudio's unix socket cannot carry fds under tawcroot, so the guest
        // talks to its own daemon over loopback TCP.
        "PULSE_SERVER" to "tcp:127.0.0.1:4713",
        // No sandbox can ever come up here (see ensureNoSandbox()), and Electron
        // checks this variable before building its command line and appends
        // --no-sandbox itself (shell/app/electron_main_delegate.cc). That covers
        // VS Code, Obsidian, Discord and friends without per-app wrappers.
        "ELECTRON_DISABLE_SANDBOX" to "1",
    )

    /** Session bus config: TCP + ANONYMOUS, deliberately (see the class doc).
     *  Bound to loopback inside the app's own network namespace. */
    fun busConf(): String = """<!DOCTYPE busconfig PUBLIC "-//freedesktop//DTD D-Bus Bus Configuration 1.0//EN" "http://www.freedesktop.org/standards/dbus/1.0/busconfig.dtd">
<busconfig>
  <type>session</type>
  <listen>tcp:host=127.0.0.1,port=$BUS_PORT</listen>
  <auth>ANONYMOUS</auth>
  <allow_anonymous/>
  <!-- Without this, dbus-daemon cannot start any service on demand: the 15
       .service files in /usr/share/dbus-1/services (a11y, gvfs, dconf,
       kdeconnectd, portals) sit unused and every client sees
       "The name org.X was not provided by any .service files". -->
  <standard_session_servicedirs/>
  <policy context="default">
    <allow send_destination="*" eavesdrop="true"/>
    <allow eavesdrop="true"/>
    <allow own="*"/>
    <allow receive_sender="*" eavesdrop="true"/>
  </policy>
</busconfig>
"""

    /** Starts dbus, xfconfd and the XFCE components, then keeps the shell (and
     *  with it every client) alive: the X server resets when the last client
     *  disconnects. UI scaling is 2x via XSETTINGS, seeded in the rootfs. */
    val SESSION_SH: String = """
        cd /
        export XDG_CONFIG_DIRS=/etc/xdg
        export XDG_DATA_DIRS=/usr/local/share:/usr/share
        # A display manager normally exports this from DesktopNames= in
        # /usr/share/xsessions/xfce.desktop. We start xfwm4/xfdesktop/panel
        # ourselves instead of going through xfce4-session + a DM, so nothing
        # sets it -- and Firefox reads it to decide on window decorations:
        # without it, nsWindow::GetSystemGtkWindowDecoration() returns
        # GTK_DECORATION_NONE, which makes SetCustomTitlebar() (i.e.
        # browser.tabs.inTitlebar) return immediately, so Firefox keeps the
        # xfwm4 titlebar instead of drawing its own (CSD) one. Any non-empty
        # value other than "i3" gives GTK_DECORATION_CLIENT.
        export XDG_CURRENT_DESKTOP=XFCE
        # Qt, portals and at-spi expect a private runtime dir; without it they
        # fall back to /tmp/runtime-root and print QStandardPaths warnings. Must
        # be mode 700 and owned by us, or they refuse to use it.
        export XDG_RUNTIME_DIR=/tmp/xd-rt
        mkdir -p /tmp/xd-rt && chmod 700 /tmp/xd-rt
        [ -s /etc/machine-id ] || dbus-uuidgen > /etc/machine-id 2>/dev/null || true
        # A previous session may still be running (the app process can die while
        # its children live on), so stop everything this script ever starts.
        for name in xfce4-panel xfdesktop xfwm4 xfsettingsd xfconfd dbus-daemon \
                    wrapper-2.0 xfce4-terminal thunar xfce4-appfinder firefox-esr \
                    xfce4-notifyd xfce4-power-manager xfce4-clipman xfce4-screenshooter; do
            pkill -9 -x "{D}name" 2>/dev/null || true
        done
        # Kill the previous session shell too, if it is still around.
        [ -s /tmp/xdesk-session.pid ] && kill -9 "${'$'}(cat /tmp/xdesk-session.pid)" 2>/dev/null || true
        echo ${'$'}${'$'} > /tmp/xdesk-session.pid
        sleep 1
        setsid dbus-daemon --config-file=/tmp/tawc-session.conf --nopidfile --nofork >/tmp/dbus.log 2>&1 &
        sleep 1
        export DBUS_SESSION_BUS_ADDRESS=tcp:host=127.0.0.1,port=$BUS_PORT
        # xfconfd is not on PATH (Debian keeps it under /usr/lib/<triplet>) and
        # without it the panel cannot read or store its own layout.
        for cand in /usr/libexec/xfconfd /usr/lib/*/xfce4/xfconf/xfconfd /usr/bin/xfconfd; do
            [ -x "${'$'}cand" ] && { setsid "${'$'}cand" >/tmp/xfconfd.log 2>&1 & break; }
        done
        sleep 1
        # PulseAudio feeds the app's AudioTrack through a pipe sink (raw PCM in
        # /tmp/xd-audio). The app writes /etc/pulse/xd.pa on every start.
        # PulseAudio records its own pid; /proc cannot be scanned from inside the
        # sandbox, so pkill cannot see a daemon from an earlier session.
        if [ -s /tmp/xd-rt/pulse/pid ]; then
            kill -9 "${'$'}(cat /tmp/xd-rt/pulse/pid)" 2>/dev/null || true
            sleep 1
        fi
        mkdir -p /tmp/xd-rt && chmod 700 /tmp/xd-rt
        # A leftover runtime dir makes PulseAudio refuse to start ("daemon already
        # running"), and a leftover FIFO is the one the app already has open.
        rm -rf /tmp/xd-rt/pulse /tmp/xd-audio
        XDG_RUNTIME_DIR=/tmp/xd-rt pulseaudio -n --disable-shm=1 -F /etc/pulse/xd.pa \
            --daemonize=yes --exit-idle-time=-1 --log-target=file:/tmp/pa.log >/dev/null 2>&1
        # 2x cursor: the pointer is server-drawn, so it needs its own size knob.
        xfconf-query -c xsettings -p /Gtk/CursorThemeName -n -t string -s Adwaita >/dev/null 2>&1 \
            || xfconf-query -c xsettings -p /Gtk/CursorThemeName -t string -s Adwaita >/dev/null 2>&1
        xfconf-query -c xsettings -p /Gtk/CursorThemeSize -n -t int -s 48 >/dev/null 2>&1 \
            || xfconf-query -c xsettings -p /Gtk/CursorThemeSize -t int -s 48 >/dev/null 2>&1
        printf 'Xcursor.size: 48\nXcursor.theme: Adwaita\n' | xrdb -merge >/dev/null 2>&1 || true
        # XFCE's terminal buttons (panel launcher, Thunar "Open Terminal",
        # xfce4-appfinder) run `x-terminal-emulator`, a Debian alternatives
        # symlink. xfce4-terminal is installed but nothing registered it, so the
        # buttons failed with "Failed to execute child process
        # /usr/bin/x-terminal-emulator (No such file or directory)".
        if [ ! -x /usr/bin/x-terminal-emulator ]; then
            update-alternatives --install /usr/bin/x-terminal-emulator \
                x-terminal-emulator /usr/bin/xfce4-terminal 100 >/dev/null 2>&1 \
                || ln -sf /usr/bin/xfce4-terminal /usr/bin/x-terminal-emulator
        fi
        # exo's helper config is the other place XFCE looks the terminal up.
        mkdir -p /root/.config/xfce4
        grep -qs '^TerminalEmulator=' /root/.config/xfce4/helpers.rc 2>/dev/null \
            || printf 'TerminalEmulator=xfce4-terminal\n' >> /root/.config/xfce4/helpers.rc
        # Edge tiling ("drag to a side = half screen, to the top = maximise").
        # Two settings decide it: xfwm4's clientMoveTile() gives up when
        # /general/wrap_windows is set — and XFCE 4.18 ships wrap_windows as TRUE
        # (dragging a window to the edge switches workspace), which is why tiling
        # looks unavailable out of the box. Turn wrapping off, tiling on.
        setxfwm() {
            xfconf-query -c xfwm4 -p "/general/${'$'}1" -n -t bool -s "${'$'}2" >/dev/null 2>&1 \
                || xfconf-query -c xfwm4 -p "/general/${'$'}1" -t bool -s "${'$'}2" >/dev/null 2>&1
        }
        setxfwm_s() {
            xfconf-query -c xfwm4 -p "/general/${'$'}1" -n -t string -s "${'$'}2" >/dev/null 2>&1 \
                || xfconf-query -c xfwm4 -p "/general/${'$'}1" -s "${'$'}2" >/dev/null 2>&1
        }
        setxfwm tile_on_move true
        setxfwm snap_to_border true
        setxfwm snap_to_windows true
        setxfwm wrap_windows false
        # xfwm4's compositor probes GLX for vblank when vblank_mode is "auto", and
        # libXlorie's glXChooseFBConfig answers with a value xfwm4 rejects: the
        # server kills the window manager with BadValue, and without a WM xfdesktop
        # refuses to start, leaving a black screen with just the panel.
        setxfwm_s vblank_mode off
        # The panel places itself wrongly if no window manager is up yet.
        setsid xfsettingsd >/tmp/xfsettingsd.log 2>&1 &
        sleep 1
        # Keep a window manager alive: a single crash otherwise costs the whole
        # desktop, since xfdesktop exits when no WM has registered.
        (
            while :; do
                xfwm4 >>/tmp/xfwm4.log 2>&1
                echo "xfwm4 exited rc=$?, restarting" >>/tmp/xfwm4.log
                sleep 2
            done
        ) &
        sleep 2
        echo "guest /sdcard: $(ls /sdcard 2>&1 | wc -l) 项$([ -w /sdcard ] && echo '（可写）' || echo '（只读）')"
        echo "平铺: tile_on_move=${'$'}(xfconf-query -c xfwm4 -p /general/tile_on_move 2>&1) wrap_windows=${'$'}(xfconf-query -c xfwm4 -p /general/wrap_windows 2>&1)"
        # --disable-wm-check: show the desktop even if the WM is late or died.
        setsid xfdesktop --disable-wm-check >/tmp/xfdesktop.log 2>&1 &
        sleep 1
        setsid xfce4-panel >/tmp/xfce4-panel.log 2>&1 &
        sleep 2
        echo "桌面已启动"
        sleep infinity
    """.trimIndent()
}
