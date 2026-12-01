package linux.desk

import android.app.Activity
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.util.concurrent.Executors

/**
 * Everything is shipped in the APK: the bionic prefix (a Termux bootstrap zip,
 * prefix-rewritten in place for this package name), the Debian rootfs with
 * XFCE, and tawcroot. Nothing is downloaded; opening the app extracts once and
 * starts the desktop.
 */
class MainActivity : Activity() {

    private val io = Executors.newCachedThreadPool()
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var scroller: ScrollView
    private var x11Process: Process? = null
    private var audioThread: Thread? = null
    /** Tail of the X server output, dumped when it fails to come up. */
    private val x11Tail = ArrayDeque<String>()
    /** A boot() is already running; the button must not start a second one. */
    @Volatile private var booting = false
    /**
     * We already bounced the user into the live desktop from this Activity
     * instance. Reset in onPause, i.e. as soon as we are no longer visible.
     */
    @Volatile private var handedOff = false

    /**
     * `/data/data/linux.desk` — deliberately not `getDataDir()`, which returns
     * `/data/user/0/linux.desk` and is two bytes longer: the prefix rewrite is
     * length-sensitive. `/data/data/<pkg>` is a symlink to the same place.
     */
    private val dataRoot: File get() = File("/data/data", packageName)
    private val prefix: File get() = File(dataRoot, "files/usr")
    private val home: File get() = File(dataRoot, "files/home")
    private val guestRootfs: File get() = Guest.rootfsDir(dataRoot)
    private val prefixStamp: File get() = File(dataRoot, "files/.prefix-ok")
    private val rootfsStamp: File get() = File(dataRoot, "files/.rootfs-ok")
    private val x11PidFile: File get() = File(dataRoot, "files/x11.pid")
    private val sessionPidFile: File get() = File(guestRootfs, "tmp/xdesk-session.pid")
    /** PulseAudio writes this itself; /proc cannot be used to find it. */
    private val pulsePidFile: File get() = File(guestRootfs, "tmp/xd-rt/pulse/pid")

    private companion object {
        /** Version of assets/rootfs.bin; see ensureRootfs(). */
        const val ROOTFS_VERSION = "3"

        /**
         * Bumped by every boot. A boot thread survives its Activity (and keeps a
         * session running) until something kills that session, so an old thread
         * would happily start a second desktop after a newer one cleaned up.
         */
        @Volatile
        var bootGeneration = 0
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 88, 40, 40)
        }
        status = TextView(this).apply { textSize = 13f; setTextIsSelectable(true) }
        scroller = ScrollView(this).apply { addView(status) }
        root.addView(scroller, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(Button(this).apply {
            text = "启动桌面"
            setOnClickListener { startBoot() }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        // The desktop may never come up when this is needed, so the log has to be
        // exportable from here: SAF needs no storage permission.
        buttons.addView(Button(this).apply {
            text = "导出日志"
            setOnClickListener { exportLog() }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(buttons)
        setContentView(root)
        val wanted = arrayOf(
            android.Manifest.permission.READ_EXTERNAL_STORAGE,
            android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
        )
        if (wanted.any {
                checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED
            }
        ) {
            requestPermissions(wanted, 7)
        }
        if (!resumeLiveSession()) startBoot()
    }

    /**
     * Pressing the launcher icon while the desktop is already running used to
     * start a second boot, which killed and restarted the whole session. The
     * display lives in its own task (singleInstance + its own taskAffinity), so
     * coming back from the launcher only brings this status page forward: send
     * the user to the window that is already running instead.
     */
    override fun onResume() {
        super.onResume()
        resumeLiveSession()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        resumeLiveSession()
    }

    override fun onPause() {
        handedOff = false
        super.onPause()
    }

    private fun startBoot() {
        if (booting) return
        booting = true
        io.execute {
            try {
                boot()
            } finally {
                booting = false
            }
        }
    }

    /**
     * True when a live X window was found and brought to the front. Must run on
     * the main thread: DisplayWindows touches the display Activity class, whose
     * static initialiser creates a Handler.
     */
    private fun resumeLiveSession(): Boolean {
        if (handedOff) return false
        val live = runCatching { com.termux.x11.DisplayWindows.connected() }.getOrDefault(0)
        if (live <= 0) return false
        handedOff = true
        log("桌面已在运行，切回已有窗口")
        return runCatching {
            startActivity(
                Intent().setClassName(packageName, "com.termux.x11.MainActivity")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }.onFailure { handedOff = false }.isSuccess
    }

    /** Extract (first run only), then bring up display and desktop. */
    private fun boot() {
        try {
            killRecordedPid(x11PidFile, "X 服务器")
            killRecordedPid(sessionPidFile, "会话")
            // A surviving PulseAudio keeps TCP 4713 and the pipe sink's FIFO, so the
            // new daemon's TCP module fails to bind and clients talk to the dead one.
            killRecordedPid(pulsePidFile, "PulseAudio")
            File(guestRootfs, "tmp/xd-rt").deleteRecursively()
            File(guestRootfs, "tmp/xd-audio").delete()
            killStaleProcesses()
            ensurePrefix()
            ensureRootfs()
            val generation = ++bootGeneration
            repeat(3) { attempt ->
                if (generation != bootGeneration) return
                if (attempt > 0) {
                    log("— 第 ${attempt + 1} 次尝试 —")
                    killRecordedPid(sessionPidFile, "会话")
                    killRecordedPid(x11PidFile, "X 服务器")
                    killStaleProcesses()
                    Thread.sleep(800)
                }
                if (!startDisplay()) return@repeat
                // A black screen looks exactly like "the desktop did not start", and
                // nothing else notices it: the session keeps running fine while no X
                // window has ever connected. Tear everything down if that happens, so
                // the next attempt starts from scratch.
                Thread {
                    repeat(20) {
                        Thread.sleep(1000)
                        if (generation != bootGeneration) return@Thread
                        var windows = 0
                        val lock = Object()
                        ui.post {
                            windows = runCatching { com.termux.x11.DisplayWindows.connected() }
                                .getOrDefault(-1)
                            synchronized(lock) { lock.notifyAll() }
                        }
                        synchronized(lock) { lock.wait(2000) }
                        if (windows > 0) {
                            log("显示已连接")
                            return@Thread
                        }
                    }
                    log("20 秒内没有窗口连上 X 服务器，重启桌面")
                    killStaleProcesses()
                }.apply { isDaemon = true }.start()
                startSession()
                log("会话已结束")
            }
            log("桌面没能启动：三次尝试都失败，请导出日志")
        } catch (t: Throwable) {
            log("失败: ${t.message}")
            log(t.stackTraceToString().lines().take(4).joinToString("\n"))
        }
    }

    private fun ensurePrefix() {
        if (File(prefix, "bin/bash").exists() && prefixStamp.exists()) {
            log("前缀就绪")
            return
        }
        log("解包内置 Linux 用户态…")
        val zip = File(cacheDir, "prefix.zip")
        assets.open("prefix.zip").use { input -> zip.outputStream().use { input.copyTo(it) } }
        prefix.deleteRecursively()
        home.mkdirs()
        Bootstrap.install(zip, prefix, dataRoot.absolutePath) { }
        zip.delete()
        prefixStamp.writeText("ok")
        log("前缀就绪（${prefix}）")
    }

    private fun ensureRootfs() {
        // Bump whenever assets/rootfs.bin changes: an installed copy is extracted
        // only once, so without this the old image would stay forever.
        val stamp = rootfsStamp.takeIf { it.exists() }?.readText()?.trim()
        if (File(guestRootfs, "bin/sh").exists() && stamp == ROOTFS_VERSION) {
            log("根文件系统就绪")
            return
        }
        if (stamp != null)
            log("根文件系统有新版本（${stamp} → $ROOTFS_VERSION），重新解包")
        log("解包 Debian 桌面根文件系统（约 1.3 GB，需要几分钟）…")
        guestRootfs.deleteRecursively()
        guestRootfs.mkdirs()
        val tar = File(prefix, "bin/tar")
        val proc = ProcessBuilder(
            tar.absolutePath, "-xz", "--no-same-owner", "--no-same-permissions",
            "-C", guestRootfs.absolutePath,
        ).redirectErrorStream(true).start()
        val reader = Thread {
            proc.inputStream.bufferedReader().forEachLine { line ->
                if (line.isNotBlank()) log("tar: $line")
            }
        }.apply { start() }
        assets.open("rootfs.bin").use { input ->
            proc.outputStream.use { out -> input.copyTo(out, 1 shl 16) }
        }
        val rc = proc.waitFor()
        reader.join()
        if (rc != 0) throw IllegalStateException("tar 解包失败 rc=$rc")
        rootfsStamp.writeText(ROOTFS_VERSION)
        log("根文件系统就绪（${guestRootfs}）")
    }

    /**
     * Killing the app does not kill its children: the X server, tawcroot and the
     * whole guest session are reparented to init and keep running. They still own
     * the display (the abstract socket cannot be unlinked, so a second server
     * cannot bind it) and the previous window manager still holds the substructure
     * redirect, so on the next launch the compositor never comes up. Kill them.
     */
    private fun killStaleProcesses() {
        val rootPath = guestRootfs.absolutePath
        val myUid = android.os.Process.myUid()
        val myPid = android.os.Process.myPid()
        val stale = mutableListOf<Int>()
        File("/proc").listFiles()?.forEach { dir ->
            val pid = dir.name.toIntOrNull() ?: return@forEach
            if (pid == myPid) return@forEach
            val uid = Regex("(?m)^Uid:\\s+(\\d+)")
                .find(runCatching { File(dir, "status").readText() }.getOrNull() ?: return@forEach)
                ?.groupValues?.get(1)?.toIntOrNull()
            if (uid != myUid) return@forEach
            val cmdline = runCatching { File(dir, "cmdline").readText() }.getOrNull() ?: ""
            // A guest process is any of our own processes whose working directory
            // (or executable path) is inside the rootfs; the X server names itself.
            val cwd = runCatching { File(dir, "cwd").canonicalPath }.getOrNull() ?: ""
            val isX11 = cmdline.contains("xdesk-x11") || cmdline.contains("com.termux.x11.CmdEntryPoint")
            val isGuest = cwd.startsWith(rootPath) || cmdline.contains(rootPath)
            if (isX11 || isGuest) stale += pid
        }
        log("自检: /proc 可见 ${File("/proc").list()?.count { it.toIntOrNull() != null } ?: -1} 个进程")
        if (stale.isEmpty()) return
        log("清理上次的残留进程 ${stale.size} 个")
        stale.take(6).forEach { pid ->
            val again = runCatching { File("/proc/$pid/cmdline").readText().replace('\u0000', ' ').trim() }
                .getOrDefault("")
            log("  $pid ${again.take(70)}")
        }
        stale.forEach { runCatching { android.os.Process.sendSignal(it, 9) } }
        repeat(40) {
            if (stale.none { File("/proc/$it").exists() }) return@repeat
            Thread.sleep(50)
        }
        val survived = stale.filter { File("/proc/$it").exists() }
        if (survived.isNotEmpty()) log("警告：${survived.size} 个进程杀不掉：$survived")
    }

    /** A previous run may hold the display: replace our own child and drop the
     *  socket/lock so the new server can bind. */
    /** Kills the pid recorded by a previous run. Enumerating /proc is not
     *  reliable here (SELinux hides other processes from untrusted_app), so the
     *  pids we started are remembered instead. */
    private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private fun killRecordedPid(file: File, what: String) {
        val pid = runCatching { file.readText().trim().toInt() }.getOrNull() ?: return
        file.delete()
        if (pid <= 0) return
        // No /proc probing: this domain only sees its own processes, so stat on
        // another pid simply fails and the kill would be skipped.
        log("清理上次的$what（pid $pid）")
        runCatching { android.os.Process.sendSignal(pid, 9) }
    }


    private fun startDisplay(): Boolean {
        // The app process can outlive its task        // The app process can outlive its task, so an old display window may still
        // be alive with a native context pointing at the X server we just killed:
        // startActivity would only bring that black window forward.
        // Must run on the main thread: the first touch of that class runs its
        // static initialiser, which creates a Handler.
        ui.post { runCatching { com.termux.x11.DisplayWindows.finishAll() } }
        Thread.sleep(400)
        val x11Dir = File(prefix, "tmp/.X11-unix").apply { mkdirs() }
        x11Process?.let { runCatching { it.destroy() } }
        x11Process = null
        File(x11Dir, "X${Guest.DISPLAY_NUM}").delete()
        File(prefix, "tmp/.X${Guest.DISPLAY_NUM}-lock").delete()
        runCatching {
            startActivity(
                Intent().setClassName(packageName, "com.termux.x11.MainActivity")
                    .putExtra("xdesk_restart", true)
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK
                            or Intent.FLAG_ACTIVITY_CLEAR_TOP
                            or Intent.FLAG_ACTIVITY_SINGLE_TOP,
                    ),
            )
        }
        val tmp = File(prefix, "tmp")
        // Wrapped in sh so the pid can be recorded for the next launch: Java's
        // Process.pid() is not available on this SDK level, and enumerating /proc
        // is unreliable from the app's SELinux domain.
        val x11Args = listOf(
            "/system/bin/app_process", "-Xnoimage-dex2oat", "/",
            "--nice-name=xdesk-x11", "com.termux.x11.CmdEntryPoint", Guest.DISPLAY,
        )
        val pb = ProcessBuilder(
            "/system/bin/sh", "-c",
            "echo $$ > ${shellQuote(x11PidFile.absolutePath)}; exec " +
                x11Args.joinToString(" ") { shellQuote(it) },
        )
        pb.environment().apply {
            put("CLASSPATH", applicationInfo.sourceDir)
            put("PREFIX", prefix.absolutePath)
            put("TMPDIR", tmp.absolutePath)
            put("HOME", home.absolutePath)
            put("PATH", "${prefix.absolutePath}/bin:/system/bin:/system/xbin")
            put("LANG", "C.UTF-8")
            // libXlorie probes dirname(TMPDIR)/usr/share/X11/xkb (a chroot
            // assumption) and then com.termux paths; point it at ours.
            put("XKB_CONFIG_ROOT", "${prefix.absolutePath}/share/xkeyboard-config-2")
            // The pointer is drawn by the X server, which is a bionic process
            // outside the guest: it cannot see the guest's /usr/share/icons, so
            // it fell back to the (unscalable, tiny) core cursor. Point
            // libXcursor at the guest's theme tree and ask for a 2x size.
            put("XCURSOR_PATH", "${guestRootfs.absolutePath}/usr/share/icons")
            put("XCURSOR_THEME", "Adwaita")
            put("XCURSOR_SIZE", "48")
            remove("LD_PRELOAD")
        }
        pb.redirectErrorStream(true)
        val proc = pb.start()
        x11Process = proc
        io.execute { proc.inputStream.bufferedReader().forEachLine { if (it.isNotBlank()) log("x11: $it") } }
        // Wait for the listening socket before starting clients.
        val socket = File(x11Dir, "X${Guest.DISPLAY_NUM}")
        repeat(60) {
            if (socket.exists()) return true
            Thread.sleep(100)
        }
        log("显示器启动失败：${socket} 未出现")
        log("X 服务器最后输出：\n" + x11Tail.joinToString("\n"))
        return false
    }

    /** Tells us, from the app's own (untrusted_app) SELinux domain, whether the
     *  guest will see Android's shared storage. */
    private fun logStorageState() {
        for (path in listOf(
            "/storage/emulated/0/Download/.xd-probe",
            "/storage/emulated/0/Android/data/$packageName/.xd-probe",
            "/storage/emulated/0/.xd-probe",
        )) {
            val f = File(path)
            val ok = runCatching {
                f.parentFile?.mkdirs()
                f.writeText("x")
                f.delete()
                "写成功"
            }.getOrElse { "写失败: ${it.javaClass.simpleName} ${it.message}" }
            log("存储 $path: $ok")
        }
        val mgr = android.os.Environment.isExternalStorageManager()
        log("所有文件访问权限: $mgr")
    }


    private fun startSession() {
        Guest.ensureAudioConfig(guestRootfs)
        Guest.ensureNoSandbox(guestRootfs)
        startAudioBridge()
        logStorageState()
        // Bind targets have to exist inside the rootfs.
        for (dir in listOf("system", "apex", "linkerconfig", "product", "system_ext", "vendor", "odm", "sdcard"))
            File(guestRootfs, dir).mkdirs()
        val tmp = File(guestRootfs, "tmp").apply { mkdirs() }
        File(tmp, "tawc-session.conf").writeText(Guest.busConf())
        val argv = mutableListOf("/usr/bin/env", "-i")
        Guest.env().forEach { (k, v) -> argv += "$k=$v" }
        argv += listOf("/bin/sh", "-c", Guest.SESSION_SH)
        File(prefix, "tmp/.X11-unix").mkdirs()
        val cmd = Guest.args(Guest.binary(this, dataRoot), guestRootfs, Guest.binds(prefix, guestRootfs), argv)
        val pb = ProcessBuilder(cmd).directory(guestRootfs).redirectErrorStream(true)
        pb.environment()["TMPDIR"] = File(prefix, "tmp").apply { mkdirs() }.absolutePath
        pb.environment().remove("LD_PRELOAD")
        val proc = pb.start()
        proc.inputStream.bufferedReader().forEachLine { line ->
            if (line.isNotBlank() && !line.startsWith("+")) log(line)
        }
        log("会话已结束 rc=${proc.waitFor()}")
    }

    private val exportLogRequest = 1

    private fun exportLog() {
        runCatching {
            startActivityForResult(
                Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_TITLE, "xdesk.log"),
                exportLogRequest,
            )
        }.onFailure { log("无法打开文件选择器: ${it.message}") }
    }

    @Deprecated("Activity#onActivityResult")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != exportLogRequest || resultCode != RESULT_OK) return
        val target = data?.data ?: return
        val text = runCatching { File(dataRoot, "files/xdesk.log").readText() }.getOrDefault("")
        val ok = runCatching {
            contentResolver.openOutputStream(target)?.use { it.write(text.toByteArray()) }
        }
        log(if (ok.isSuccess) "日志已导出（${text.lines().size} 行）" else "导出失败: ${ok.exceptionOrNull()?.message}")
    }

    override fun onDestroy() {
        x11Process?.let { runCatching { it.destroy() } }
        super.onDestroy()
    }

    /**
     * Plays whatever the guest renders: PulseAudio's pipe sink writes raw
     * 44.1 kHz stereo s16le into <rootfs>/tmp/xd-audio, and this thread pumps it
     * into an AudioTrack. No permission is needed for playback.
     */
    private fun startAudioBridge() {
        if (audioThread != null) return
        audioThread = Thread {
            val fifo = File(guestRootfs, "tmp/xd-audio")
            repeat(120) {
                if (fifo.exists()) return@repeat
                Thread.sleep(500)
            }
            if (!fifo.exists()) {
                log("音频: FIFO 没有出现（PulseAudio 未启动？）")
                return@Thread
            }
            val track = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build(),
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(44100)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build(),
                    )
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(44100 * 4 / 4) // ~250 ms
                    .build()
            }.getOrElse {
                log("音频: AudioTrack 创建失败 ${it.message}")
                return@Thread
            }
            track.play()
            log("音频: 桥已启动")
            val buffer = ByteArray(4096)
            var total = 0L
            var lastLog = 0L
            var openIno: Long? = null
            var fd: java.io.FileDescriptor? = null
            while (!Thread.currentThread().isInterrupted) {
                if (!fifo.exists()) {
                    fd?.let { runCatching { android.system.Os.close(it) } }
                    fd = null
                    openIno = null
                    Thread.sleep(300)
                    continue
                }
                // PulseAudio recreates the FIFO when it restarts; follow the inode.
                val ino = runCatching {
                    android.system.Os.stat(fifo.absolutePath).st_ino
                }.getOrNull()
                if (ino != openIno) {
                    fd?.let { runCatching { android.system.Os.close(it) } }
                    fd = runCatching {
                        android.system.Os.open(
                            fifo.absolutePath,
                            android.system.OsConstants.O_RDONLY or android.system.OsConstants.O_NONBLOCK,
                            0,
                        )
                    }.getOrNull()
                    openIno = ino
                    if (fd == null) { Thread.sleep(300); continue }
                }
                val read = runCatching { android.system.Os.read(fd!!, buffer, 0, buffer.size) }
                    .getOrDefault(-1)
                if (read > 0) {
                    // Non-blocking: a blocking write here stalls the pump, the pipe
                    // fills and PulseAudio blocks with it.
                    var offset = 0
                    while (offset < read && !Thread.currentThread().isInterrupted) {
                        val written = track.write(
                            buffer, offset, read - offset, AudioTrack.WRITE_NON_BLOCKING,
                        )
                        if (written <= 0) { Thread.sleep(10); continue }
                        offset += written
                    }
                    total += read
                    if (total != 0L && lastLog == 0L) {
                        lastLog = total
                        log("音频: 收到第一块数据（$read 字节，轨道状态 ${track.playState}）")
                    } else if (total - lastLog > 1_000_000) {
                        lastLog = total
                        log("音频: 已播放 ${total / 1024} KB")
                    }
                } else {
                    // 0 = no writer right now, -1 = error (EAGAIN included)
                    Thread.sleep(20)
                }
            }
            fd?.let { runCatching { android.system.Os.close(it) } }
            log("音频: 桥结束，共播放 ${total / 1024} KB")
            runCatching { track.stop() }
            runCatching { track.release() }
        }.apply { isDaemon = true; name = "xdesk-audio" }
        audioThread!!.start()
    }

    private fun log(s: String) {
        val line = "${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())} $s"
        runCatching {
            val f = File(dataRoot, "files/xdesk.log")
            f.parentFile?.mkdirs()
            f.appendText(line + "\n")
        }
        // And to shared storage: when the desktop never comes up this is the only
        // copy that is easy to hand over.
        runCatching {
            val f = File("/sdcard/Download/xdesk.log")
            if (f.length() > 2_000_000) f.delete()
            f.appendText(line + "\n")
        }
        // Mirror into the guest so the desktop itself can show it: the guest is
        // chrooted into the rootfs and cannot read the app's private directory.
        runCatching {
            val f = File(guestRootfs, "root/xdesk.log")
            f.parentFile?.mkdirs()
            f.appendText(line + "\n")
        }
        ui.post {
            status.append("\n$s")
            scroller.post { scroller.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }
}
