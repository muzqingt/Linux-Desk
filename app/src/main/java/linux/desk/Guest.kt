package linux.desk

import android.content.Context
import java.io.File

/**
 * The **tawcroot** guest: a glibc Ubuntu/Debian rootfs run inside this app's
 * data dir, no root, no ptrace-every-syscall. tawcroot emulates chroot and the
 * path-bearing syscalls with a seccomp filter plus an in-process SIGSYS
 * handler, so a whole process tree runs "inside" the rootfs at near-native
 * speed. That is what makes Debian's apt ecosystem reachable — XFCE, fcitx5,
 * Wine — next to the bundled bionic prefix.
 *
 * Two environment facts are load-bearing:
 *  - The session bus is **TCP with ANONYMOUS auth** (see [busConf]): the fake
 *    root makes any client that sends `SCM_CREDENTIALS` fail with EPERM, so
 *    nothing may authenticate by credentials. See notes/architecture.md.
 *  - The compositor's X socket is bound into the guest at `/tmp/.X11-unix`,
 *    the path libxcb hard-codes for `DISPLAY=:0`.
 */
internal object Guest {
    const val BUS_PORT = 55558

    fun rootfsDir(dataRoot: File): File = File(dataRoot, "files/guest/rootfs")

    /** tawcroot is a plain static binary shipped as an asset; it has to live in
     *  app data, which targetSdk 28 still lets us exec. */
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

    /** Binds every guest needs: devices, /proc for apt and X clients, and the
     *  compositor's X socket. */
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

    /** `env -i` style guest environment. */
    fun env(prefix: File): Map<String, String> = mapOf(
        "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
        "HOME" to "/root",
        "TERM" to "xterm-256color",
        "DISPLAY" to ":0",
        "LANG" to "C.UTF-8",
        "DEBIAN_FRONTEND" to "noninteractive",
        "TMPDIR" to "/tmp",
        // The guest's own xkb data, for the rare client that needs it.
        "XKB_CONFIG_ROOT" to "/usr/share/X11/xkb",
    )

    /** Session bus config: **TCP + ANONYMOUS**, deliberately.
     *
     *  tawcroot's fake root makes any client that sends `SCM_CREDENTIALS` fail
     *  with EPERM, which rules out EXTERNAL (unix sockets) and makes libdbus
     *  pick EXTERNAL on TCP too if it is offered. ANONYMOUS never sends
     *  credentials, and the listener is bound to loopback inside the app's own
     *  network namespace, so the exposure is a single-user local bus.
     */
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

    /** First-run package install, inside the guest. */
    val INSTALL_SH: String = """
        set -e
        cd /
        # snapd cannot work here: its postinst needs CAP_SETFCAP (real root) and
        # a running systemd, so it leaves dpkg half-configured and breaks every
        # later apt call. Ubuntu's chromium/firefox are snap transitional
        # packages, so pin snapd out and let such installs fail fast with a
        # clear message. Native browsers: epiphany-browser, falkon, qutebrowser.
        mkdir -p /etc/apt/preferences.d
        printf 'Package: snapd\nPin: release a=*\nPin-Priority: -10\n' \
            > /etc/apt/preferences.d/no-snap.pref
        # A half-configured snapd (from the earlier failed attempt) makes every
        # apt call exit 100, because apt retries configuring pending packages
        # first. Purge it; the pin below keeps it out afterwards.
        pkill -x snapd 2>/dev/null || true
        dpkg --purge --force-all snapd >/dev/null 2>&1 || true
        apt-get -f install -y >/dev/null 2>&1 || true
        apt-get update
        # Install *with* Recommends: Debian/Ubuntu put parts of the desktop
        # there (the xfconf daemon, themes, icon caches). Skipping them gives a
        # desktop that runs but cannot read or store its own settings — the
        # panel then falls back to a bare 280x50 bar.
        apt-get install -y \
            xfce4 xfce4-terminal xfce4-panel xfwm4 xfdesktop4 xfce4-settings \
            xfce4-session xfconf xfce4-goodies \
            dbus dbus-x11 \
            fonts-noto-cjk \
            locales x11-utils dbus-x11
        locale-gen zh_CN.UTF-8 || true
        echo "guest install done"
    """.trimIndent()

    /** Session: session bus, input method, then the XFCE components.
     *
     *  Deliberate choices:
     *  - The bus config is written by the Kotlin side; a heredoc here loses to
     *    the indentation of a Kotlin raw string and sh then eats the script.
     *  - dbus-daemon is started unconditionally: `pgrep -f tawc-session.conf`
     *    matches the script's own text, so a guard silently skipped it and
     *    xfce4-session died with "no bus".
     *  - The components are started directly instead of through
     *    `xfce4-session`, whose children do not come up in this environment
     *    (observed both here and in a Termux-side spike).
     *  - `sleep infinity` keeps the shell (and with it the clients) alive; the
     *    X server resets as soon as its last client disconnects.
     */
    /**
     * Session script.
     *
     *  Scaling is the one knob: `Gdk/WindowScalingFactor = 2` makes GTK3 scale
     *  the whole UI (icons, padding, text, and the panel, whose height is in
     *  logical pixels) instead of only fonts — X11's `/Xft/DPI` cannot do that.
     *  The cost is halved logical real estate: the X screen is 1400x936, so the
     *  desktop lays out as 700x468.
     */
    val SESSION_SH: String = """
        cd /
        export XDG_CONFIG_DIRS=/etc/xdg
        export XDG_DATA_DIRS=/usr/local/share:/usr/share
        # An empty machine-id stops dbus from starting at all.
        [ -s /etc/machine-id ] || dbus-uuidgen > /etc/machine-id 2>/dev/null || true
        # Fresh session: drop what a previous run left behind.
        pkill -x xfce4-panel 2>/dev/null || true
        pkill -x xfconfd 2>/dev/null || true
        pkill -x dbus-daemon 2>/dev/null || true
        sleep 1
        setsid dbus-daemon --config-file=/tmp/tawc-session.conf --nopidfile --nofork >/tmp/dbus.log 2>&1 &
        sleep 1
        export DBUS_SESSION_BUS_ADDRESS=tcp:host=127.0.0.1,port=$BUS_PORT
        # xfconfd is not on PATH (Ubuntu keeps it under /usr/lib/<triplet>), and
        # without it the panel cannot read or store its own layout. It accepts
        # only --version/--backends/--daemon; no flag keeps it in front.
        for cand in /usr/libexec/xfconfd /usr/lib/*/xfce4/xfconf/xfconfd /usr/bin/xfconfd; do
            [ -x "${'$'}cand" ] && { setsid "${'$'}cand" >/tmp/xfconfd.log 2>&1 & break; }
        done
        sleep 1
        # 2x UI scaling, published to X clients through XSETTINGS by xfsettingsd.
        xfconf-query -c xsettings -p /Gdk/WindowScalingFactor -n -t int -s 2 >/dev/null 2>&1 \
            || xfconf-query -c xsettings -p /Gdk/WindowScalingFactor -t int -s 2 >/dev/null 2>&1
        # Staggered: the panel places itself wrongly if no WM is up yet.
        setsid xfsettingsd >/tmp/xfsettingsd.log 2>&1 &
        sleep 1
        setsid xfwm4 >/tmp/xfwm4.log 2>&1 &
        sleep 2
        setsid xfdesktop >/tmp/xfdesktop.log 2>&1 &
        sleep 1
        setsid xfce4-panel >/tmp/xfce4-panel.log 2>&1 &
        sleep 2
        echo "桌面已启动（2x 缩放）"
        sleep infinity
    """.trimIndent()
}
