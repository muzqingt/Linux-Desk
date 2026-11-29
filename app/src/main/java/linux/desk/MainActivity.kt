package linux.desk

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.util.concurrent.Executors

/**
 * M1: install a Termux bootstrap zip into this app's own prefix
 * (`files/usr`), prefix-rewritten for our package name, then prove it by
 * running `bash` out of it.
 */
class MainActivity : Activity() {

    // Not a single-thread executor: the X server's output drain blocks for
    // the whole session, which would queue every later action behind it.
    private val io = java.util.concurrent.Executors.newCachedThreadPool()
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var scroller: ScrollView
    private var x11Process: Process? = null
    private lateinit var command: android.widget.EditText

    /**
     * `/data/data/linux.desk` — deliberately **not** `getDataDir()`, which
     * returns `/data/user/0/linux.desk` and is two bytes longer. The prefix
     * rewrite is length-sensitive, and `/data/data/<pkg>` is a symlink to the
     * same place, so every path we hand to the guest uses this form.
     */
    private val dataRoot: File get() = File("/data/data", packageName)

    /** `/data/data/linux.desk/files/usr`, exactly like Termux's layout. */
    private val prefix: File get() = File(dataRoot, "files/usr")
    private val home: File get() = File(dataRoot, "files/home")

    /** Written only after a complete extract + rewrite; without it a partial
     *  install is wiped and redone. */
    private val stamp: File get() = File(dataRoot, "files/.prefix-ok")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 96, 48, 48)
        }
        status = TextView(this).apply {
            text = initialReport()
            textSize = 12f
            setTextIsSelectable(true)
        }
        scroller = ScrollView(this).apply { addView(status) }
        root.addView(scroller,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(Button(this).apply {
            text = "① 选择 Termux bootstrap zip"
            setOnClickListener { pickZip() }
        })
        root.addView(Button(this).apply {
            text = "② 初始化并自检 bash"
            setOnClickListener { io.execute { installAndTest(null) } }
        })
        root.addView(Button(this).apply {
            text = "③ 启动 X 桌面（Xlorie）"
            setOnClickListener { startXDesktop() }
        })
        command = android.widget.EditText(this).apply {
            setText("xeyes")
            setSingleLine(true)
            hint = "命令（在 prefix 里用 bash -lc 执行，带 X 环境）"
        }
        root.addView(command, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(Button(this).apply {
            text = "④ 运行命令（X 客户端）"
            setOnClickListener {
                val cmd = command.text.toString().ifBlank { "xeyes" }
                io.execute { runInPrefix(cmd) }
            }
        })
        root.addView(Button(this).apply {
            text = "⑤ 安装 Debian 桌面（tawcroot + apt，需网络）"
            setOnClickListener { installGuest() }
        })
        root.addView(Button(this).apply {
            text = "⑥ 启动 Debian 桌面（guest 里的 XFCE）"
            setOnClickListener { startGuestSession() }
        })
        root.addView(Button(this).apply {
            text = "查看日志（x11.log 末尾）"
            setOnClickListener { showLogTail() }
        })
        setContentView(root)
    }

    /**
     * Brings up the bundled X server and its display Activity.
     *
     * The X server is `com.termux.x11.CmdEntryPoint` from *our* APK, run under
     * `app_process` so it gets a clean JVM (no Activity/zygote niceties) — the
     * same shape Termux:X11 uses, minus the separate loader APK. It finds the
     * display Activity by broadcasting its binder, so the Activity has to be
     * up first (or its `pendingConnections` picks the binder up later).
     */
    private fun startXDesktop() {
        val prefixDir = prefix
        val x11Dir = File(prefixDir, "tmp/.X11-unix").apply { mkdirs() }
        home.mkdirs()
        // A previous run may still hold the display: replace our own child and
        // drop the socket/lock files so the new server can bind.
        x11Process?.let { proc ->
            runCatching { proc.destroy() }
            log("已停止上一次的 X server")
        }
        x11Process = null
        File(x11Dir, "X0").delete()
        File(prefixDir, "tmp/.X0-lock").delete()
        try {
            startActivity(
                Intent().setClassName(packageName, "com.termux.x11.MainActivity")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (t: Throwable) {
            log("无法打开显示 Activity: $t")
            return
        }
        io.execute {
            try {
                val tmp = File(prefixDir, "tmp")
                val pb = ProcessBuilder(
                    "/system/bin/app_process",
                    "-Xnoimage-dex2oat",
                    "/",
                    "--nice-name=xdesk-x11",
                    "com.termux.x11.CmdEntryPoint",
                    ":0",
                )
                pb.environment().apply {
                    put("CLASSPATH", applicationInfo.sourceDir)
                    put("PREFIX", prefixDir.absolutePath)
                    put("TMPDIR", tmp.absolutePath)
                    put("HOME", home.absolutePath)
                    put("PATH", "${prefixDir.absolutePath}/bin:/system/bin:/system/xbin")
                    put("LANG", "C.UTF-8")
                    // libXlorie probes dirname(TMPDIR)/usr/share/X11/xkb (a chroot
                    // assumption) and then a list of com.termux paths, none of
                    // which exist for us; without this it aborts on missing XKB
                    // data. The tree is part of the bundled prefix.
                    put("XKB_CONFIG_ROOT", "${prefixDir.absolutePath}/share/xkeyboard-config-2")
                    remove("LD_PRELOAD")
                }
                pb.redirectErrorStream(true)
                val proc = pb.start()
                x11Process = proc
                log("app_process 已启动，socket 应出现在 ${tmp}/.X11-unix")
                proc.inputStream.bufferedReader().forEachLine { line ->
                    if (line.isNotBlank()) log("x11: $line")
                }
                log("X server 退出: rc=${proc.waitFor()}")
            } catch (t: Throwable) {
                log("启动 X server 失败: $t")
            }
        }
    }

    /**
     * Runs [cmd] inside the bundled prefix with the X environment: TMPDIR has
     * to be the prefix's own tmp (Termux's libxcb looks for the socket there),
     * and DISPLAY is the display the bundled Xlorie serves.
     */
    private fun runInPrefix(cmd: String) {
        log("$ ${cmd}")
        try {
            val tmp = File(prefix, "tmp")
            tmp.mkdirs()
            val pb = ProcessBuilder("${prefix}/bin/bash", "-lc", cmd)
            pb.environment().apply {
                put("PREFIX", prefix.absolutePath)
                put("TMPDIR", tmp.absolutePath)
                put("HOME", home.absolutePath)
                put("PATH", "${prefix.absolutePath}/bin:/system/bin")
                put("LANG", "C.UTF-8")
                put("DISPLAY", ":0")
                put("XKB_CONFIG_ROOT", "${prefix.absolutePath}/share/xkeyboard-config-2")
                remove("LD_PRELOAD")
            }
            pb.redirectErrorStream(true)
            val proc = pb.start()
            proc.inputStream.bufferedReader().forEachLine { line ->
                if (line.isNotBlank()) log(line)
            }
            log("退出 rc=${proc.waitFor()}")
        } catch (t: Throwable) {
            log("运行失败: $t")
        }
    }

    /** Ubuntu base arm64 rootfs: ~29 MB compressed, ~105 MB extracted. */
    private val rootfsUrl =
        "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz"

    private fun guestRootfs(): File = Guest.rootfsDir(dataRoot)

    /** ⑤: fetch + extract the rootfs and install XFCE into it. */
    private fun installGuest() {
        io.execute {
            try {
                val rootfs = guestRootfs()
                val tarBin = File(prefix, "bin/tar")
                if (!tarBin.exists()) {
                    log("前缀里没有 tar —— 先用 ① 装 min5 或更新的 bootstrap zip"); return@execute
                }
                if (!File(rootfs, "bin/sh").exists()) {
                    val tgz = File(cacheDir, "ubuntu-base.tar.gz")
                    if (!tgz.exists() || tgz.length() < 10_000_000L) {
                        log("下载 Ubuntu base (~29MB)…")
                        java.net.URL(rootfsUrl).openStream().use { input ->
                            tgz.outputStream().use { input.copyTo(it) }
                        }
                        log("下载完成: ${tgz.length() / 1024 / 1024} MB")
                    }
                    rootfs.mkdirs()
                    log("解包到 $rootfs …")
                    val p = ProcessBuilder(
                        tarBin.absolutePath, "-xzf", tgz.absolutePath,
                        "-C", rootfs.absolutePath, "--no-same-owner", "--no-same-permissions",
                    ).redirectErrorStream(true).start()
                    p.inputStream.bufferedReader().forEachLine { if (it.isNotBlank()) log("tar: $it") }
                    log("tar rc=${p.waitFor()}")
                    // DNS: the base image's resolv.conf is a dangling systemd symlink.
                    File(rootfs, "etc/resolv.conf").let { f ->
                        if (f.exists() || f.isDirectory) f.deleteRecursively()
                        f.writeText("nameserver 223.5.5.5\nnameserver 1.1.1.1\n")
                    }
                    File(rootfs, "root/.run").mkdirs()
                    log("rootfs 就绪")
                } else {
                    log("rootfs 已存在: $rootfs")
                }
                log("--- 在 guest 里安装 XFCE（apt，几分钟）")
                runGuest(Guest.INSTALL_SH)
            } catch (t: Throwable) {
                log("安装失败: $t")
            }
        }
    }

    /** ⑥: start the guest session on the already-running Xlorie display. */
    private fun startGuestSession() {
        io.execute {
            try {
                val rootfs = guestRootfs()
                if (!File(rootfs, "bin/sh").exists()) {
                    log("没有 rootfs，先点 ⑤"); return@execute
                }
                if (!File(rootfs, "usr/bin/startxfce4").exists()) {
                    log("guest 里还没装 XFCE，先点 ⑤"); return@execute
                }
                log("--- 启动 Debian 桌面会话")
                writeGuestBusConf(rootfs)
                runGuest(Guest.SESSION_SH)
            } catch (t: Throwable) {
                log("启动失败: $t")
            }
        }
    }

    /** Writes the session bus config into the guest (a heredoc in the script
     *  does not survive the indentation of a Kotlin raw string). */
    private fun writeGuestBusConf(rootfs: File) {
        val tmp = File(rootfs, "tmp").apply { mkdirs() }
        File(tmp, "tawc-session.conf").writeText(Guest.busConf())
        // Let XFCE own its own configuration. A hand-seeded panel layout was
        // never picked up (the channel reported "contains no properties" and
        // the panel fell back to a 280x50 default), so the seeded file is
        // removed: xfce4-panel's own first-run dialog then asks for a default
        // configuration, which is the mature, upstream-supported path.
        val panel = File(rootfs, "root/.config/xfce4/xfconf/xfce-perchannel-xml/xfce4-panel.xml")
        if (panel.exists() && panel.readText().contains("applicationsmenu")) {
            panel.delete()
            log("已删除之前预设的面板配置，改由 xfce4-panel 自己生成")
        }
    }

    /** Runs [script] inside the guest with `sh -c`, streaming its output. */
    private fun runGuest(script: String) {
        // tawcroot refuses to start when a bind source is missing (rc=93), and
        // a freshly installed prefix has no tmp/.X11-unix until the display
        // starts. Creating it keeps apt runs and sessions independent of that.
        File(prefix, "tmp/.X11-unix").mkdirs()
        val binds = Guest.binds(prefix)
        val binary = Guest.binary(this, dataRoot)
        val argv = mutableListOf("/usr/bin/env", "-i")
        Guest.env(prefix).forEach { (k, v) -> argv += "$k=$v" }
        argv += listOf("/bin/sh", "-c", script)
        val cmd = Guest.args(binary, guestRootfs(), binds, argv)
        log("tawcroot ${cmd.drop(2).joinToString(" ").take(200)}…")
        val rootfs = guestRootfs()
        // cwd must be inside the rootfs view or the guest's first getcwd(2)
        // fails (`sh: 0: getcwd() failed`).
        val pb = ProcessBuilder(cmd).directory(rootfs).redirectErrorStream(true)
        pb.environment().apply {
            put("TMPDIR", File(prefix, "tmp").apply { mkdirs() }.absolutePath)
            remove("LD_PRELOAD")
        }
        val proc = pb.start()
        proc.inputStream.bufferedReader().forEachLine { line ->
            if (line.isNotBlank()) log(line)
        }
        log("guest 退出 rc=${proc.waitFor()}")
    }

    private fun pickZip() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ_ZIP)
    }

    @Deprecated("no AndroidX dependency on purpose")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data ?: return
        if (requestCode != REQ_ZIP || resultCode != RESULT_OK) return
        io.execute { installAndTest(uri) }
    }

    private fun installAndTest(uri: Uri?) {
        try {
            val zip = uri?.let { cacheZip(it) } ?: File(cacheDir, "bootstrap.zip")
            // Picking a zip always reinstalls; only the no-uri path reuses
            // an existing prefix.
            if (uri == null && prefixOk() && stamp.exists()) {
                log("已安装前缀: $prefix")
            } else {
                if (!zip.exists()) {
                    log("没有 zip，也没有可用前缀。先点 ① 选 bootstrap zip。"); return
                }
                // A previous run may have extracted without finishing the
                // rewrite; the prefix is then unusable, so start clean.
                if (prefix.exists()) {
                    log("清理上次未完成的前缀…")
                    prefix.deleteRecursively()
                }
                home.mkdirs()
                log("解包 ${zip.name} (${zip.length() / 1024 / 1024} MB) → $prefix")
                var last = 0L
                Bootstrap.install(zip, prefix, dataRoot.absolutePath) { p ->
                    if (System.currentTimeMillis() - last > 400) {
                        last = System.currentTimeMillis()
                        log("  … ${p.step} (${p.done}/${p.total})")
                    }
                }
                stamp.writeText("ok")
                log("前缀就绪（${dataRoot.absolutePath}），stamp 已写")
            }
            log("--- 自检: 内建命令（不依赖 zip 之外的二进制）")
            log(run(listOf("${prefix}/bin/bash", "-lc", "echo HELLO-OK; echo PREFIX=\$PREFIX; echo LANG=\$LANG")))
        } catch (t: Throwable) {
            log("失败: ${t}\n" + t.stackTraceToString().lines().take(6).joinToString("\n"))
        }
    }

    private fun cacheZip(uri: Uri): File {
        val out = File(cacheDir, "bootstrap.zip")
        contentResolver.openInputStream(uri)!!.use { input ->
            out.outputStream().use { input.copyTo(it) }
        }
        log("zip 已缓存: ${out.length() / 1024 / 1024} MB")
        return out
    }

    private fun prefixOk() = File(prefix, "bin/bash").canExecute() ||
        File(prefix, "bin/bash").exists()

    private fun run(argv: List<String>): String = try {
        val pb = ProcessBuilder(argv).redirectErrorStream(true)
        pb.environment().apply {
            put("PREFIX", prefix.absolutePath)
            put("HOME", home.absolutePath)
            put("TMPDIR", cacheDir.absolutePath)
            put("LANG", "C.UTF-8")
            remove("LD_PRELOAD")
        }
        val proc = pb.start()
        val out = proc.inputStream.bufferedReader().readText()
        val rc = proc.waitFor()
        "rc=$rc\n$out"
    } catch (t: Throwable) {
        "exec 失败: ${t}\n" + t.stackTraceToString().lines().take(4).joinToString("\n")
    }

    private fun initialReport(): String = buildString {
        appendLine("package=${packageName}  (必须 10 字符)")
        appendLine("dataRoot=$dataRoot   ← 重写目标（不是 getDataDir 的 /data/user/0）")
        appendLine("prefix=$prefix")
        appendLine("prefix 就绪=${prefixOk() && stamp.exists()}")
        appendLine("targetSdk=28  ← untrusted_app_29+ 不允许从数据目录 exec")
        appendLine()
        appendLine("M1：内置 Termux 用户态 + 等长前缀重写。")
        appendLine("选一个 Termux bootstrap zip（33MB，来自 termux-packages release），")
        appendLine("解包到本 app 的数据目录并就地重写 /data/data/com.termux 前缀。")
    }

    /** Append to the on-disk log, so nothing is lost when the fullscreen X
     *  screen takes over the UI. */
    private val logFile: File get() = File(dataRoot, "files/x11.log")

    private fun log(s: String) {
        val line = "${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())} $s"
        runCatching {
            logFile.parentFile?.mkdirs()
            logFile.appendText(line + "\n")
        }
        ui.post {
            status.append("\n$s")
            scroller.post { scroller.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    private fun showLogTail() {
        val tail = runCatching {
            logFile.readLines().takeLast(120).joinToString("\n")
        }.getOrElse { "读取失败: $it" }
        status.text = tail
    }

    private companion object { const val REQ_ZIP = 1 }
}
