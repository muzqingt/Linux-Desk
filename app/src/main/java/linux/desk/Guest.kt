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
 *    hard-codes for `DISPLAY=:0`.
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

    fun binds(prefix: File): List<String> = listOf(
        "/dev:/dev",
        "/proc:/proc",
        "/sys:/sys",
        "${prefix.absolutePath}/tmp/.X11-unix:/tmp/.X11-unix",
    )

    fun args(binary: File, rootfs: File, binds: List<String>, argv: List<String>): List<String> {
        val cmd = mutableListOf(binary.absolutePath, "-r", rootfs.absolutePath)
        binds.forEach { cmd += listOf("-b", it) }
        cmd += "--"
        cmd += argv
        return cmd
    }

    fun env(): Map<String, String> = mapOf(
        "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
        "HOME" to "/root",
        "TERM" to "xterm-256color",
        "DISPLAY" to ":0",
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
    )

    /** Session bus config: TCP + ANONYMOUS, deliberately (see the class doc).
     *  Bound to loopback inside the app's own network namespace. */
    fun busConf(): String = """<!DOCTYPE busconfig PUBLIC "-//freedesktop//DTD D-Bus Bus Configuration 1.0//EN" "http://www.freedesktop.org/standards/dbus/1.0/busconfig.dtd">
<busconfig>
  <type>session</type>
  <listen>tcp:host=127.0.0.1,port=$BUS_PORT</listen>
  <auth>ANONYMOUS</auth>
  <allow_anonymous/>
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
        [ -s /etc/machine-id ] || dbus-uuidgen > /etc/machine-id 2>/dev/null || true
        pkill -x xfce4-panel 2>/dev/null || true
        pkill -x xfconfd 2>/dev/null || true
        pkill -x dbus-daemon 2>/dev/null || true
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
        # Edge tiling ("drag to a side = half screen, to the top = maximise") is
        # off by default in XFCE 4.18. The xfwm4 channel file in the rootfs seeds
        # it, but a db left behind by an earlier session would win, so set it here.
        for key in tile_on_move snap_to_border snap_to_windows wrap_windows; do
            xfconf-query -c xfwm4 -p /general/${'$'}key -n -t bool -s true >/dev/null 2>&1 \
                || xfconf-query -c xfwm4 -p /general/${'$'}key -t bool -s true >/dev/null 2>&1
        done
        # The panel places itself wrongly if no window manager is up yet.
        setsid xfsettingsd >/tmp/xfsettingsd.log 2>&1 &
        sleep 1
        setsid xfwm4 >/tmp/xfwm4.log 2>&1 &
        sleep 2
        # xfwm4 4.18.0 only wires edge tiling up when tile_on_move changes while
        # it is running, so flip it here — well after it manages windows — and
        # keep the whole exchange, errors included, in /root/xdesk-tile.log.
        (
            sleep 8
            log=/root/xdesk-tile.log
            {
                echo "bus=${'$'}DBUS_SESSION_BUS_ADDRESS"
                echo "channel before: ${'$'}(xfconf-query -c xfwm4 -p /general/tile_on_move 2>&1)"
                for v in false true; do
                    echo "--- set ${'$'}v (create)"
                    xfconf-query -c xfwm4 -p /general/tile_on_move -n -t bool -s "${'$'}v" 2>&1
                    echo "--- set ${'$'}v (update)"
                    xfconf-query -c xfwm4 -p /general/tile_on_move -t bool -s "${'$'}v" 2>&1
                    sleep 2
                    echo "channel now: ${'$'}(xfconf-query -c xfwm4 -p /general/tile_on_move 2>&1)"
                done
                echo "--- xfconf-query --version: ${'$'}(xfconf-query --version 2>&1 | head -1)"
                echo "--- xfwm4: ${'$'}(pgrep -ax xfwm4 | tr '\n' ';')"
                echo "--- xfconfd: ${'$'}(pgrep -ax xfconfd | tr '\n' ';')"
                echo "--- wm: ${'$'}(xprop -root _NET_SUPPORTING_WM_CHECK 2>&1 | head -1)"
                echo "--- config file: ${'$'}(grep -c tile_on_move /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml 2>&1)"
                echo "--- config value: ${'$'}(grep -o 'tile_on_move[^/]*' /root/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml 2>&1 | head -1)"
            } > "${'$'}log" 2>&1
            cat "${'$'}log"
        ) &
        setsid xfdesktop >/tmp/xfdesktop.log 2>&1 &
        sleep 1
        setsid xfce4-panel >/tmp/xfce4-panel.log 2>&1 &
        sleep 2
        echo "桌面已启动"
        sleep infinity
    """.trimIndent()
}
