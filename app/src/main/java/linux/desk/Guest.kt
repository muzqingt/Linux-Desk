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
 *  - The session bus is **TCP with `DBUS_COOKIE_SHA1`** (see [busConf]): the
 *    fake root makes `getuid()`/`getpid()` disagree with the kernel, so GLib's
 *    explicit `SCM_CREDENTIALS` send on a unix socket fails with EPERM and
 *    every GTK app dies in xfconf/GSettings init.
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

    /** Session bus config: TCP + cookie auth (see the class doc). */
    fun busConf(): String = """<!DOCTYPE busconfig PUBLIC "-//freedesktop//DTD D-Bus Bus Configuration 1.0//EN" "http://www.freedesktop.org/standards/dbus/1.0/busconfig.dtd">
<busconfig>
  <type>session</type>
  <listen>tcp:host=127.0.0.1,port=$BUS_PORT</listen>
  <auth>DBUS_COOKIE_SHA1</auth>
  <policy context="default">
    <allow send_destination="*" eavesdrop="true"/>
    <allow eavesdrop="true"/>
    <allow own="*"/>
  </policy>
</busconfig>
"""

    /** First-run package install, inside the guest. */
    val INSTALL_SH: String = """
        set -e
        cd /
        apt-get update
        apt-get install -y --no-install-recommends \
            xfce4 xfce4-terminal xfce4-panel xfwm4 xfdesktop4 xfce4-settings \
            dbus dbus-x11 fcitx5 fcitx5-chinese-addons fonts-noto-cjk locales \
            x11-utils
        locale-gen zh_CN.UTF-8 || true
        echo "guest install done"
    """.trimIndent()

    /** Session: session bus, input method, then XFCE.
     *
     *  The bus config is written by the Kotlin side (`/tmp/tawc-session.conf` in
     *  the rootfs) rather than with a heredoc: a heredoc terminator inside a
     *  Kotlin raw string loses to indentation, sh then swallows the rest of the
     *  script as heredoc body and exits 0 having done nothing. */
    val SESSION_SH: String = """
        set -x
        cd /
        echo "== session start"
        ls -l /tmp/.X11-unix/ 2>&1
        pgrep -f tawc-session.conf >/dev/null 2>&1 || setsid dbus-daemon --config-file=/tmp/tawc-session.conf --nopidfile --nofork >/tmp/dbus.log 2>&1 &
        sleep 1
        export DBUS_SESSION_BUS_ADDRESS=tcp:host=127.0.0.1,port=$BUS_PORT
        export GTK_IM_MODULE=fcitx QT_IM_MODULE=fcitx XMODIFIERS=@im=fcitx
        command -v fcitx5 >/dev/null 2>&1 && setsid fcitx5 -d >/tmp/fcitx5.log 2>&1 &
        echo "== starting xfce4-session"
        exec startxfce4
    """.trimIndent()
}
