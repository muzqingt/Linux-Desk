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

    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var status: TextView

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
        root.addView(ScrollView(this).apply { addView(status) },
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
        File(prefixDir, "tmp/.X11-unix").mkdirs()
        home.mkdirs()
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
        ui.post { status.append("\n$s") }
    }

    private fun showLogTail() {
        val tail = runCatching {
            logFile.readLines().takeLast(120).joinToString("\n")
        }.getOrElse { "读取失败: $it" }
        status.text = tail
    }

    private companion object { const val REQ_ZIP = 1 }
}
