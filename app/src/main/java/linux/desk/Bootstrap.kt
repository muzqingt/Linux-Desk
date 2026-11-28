package linux.desk

import java.io.File
import java.io.RandomAccessFile
import java.util.zip.ZipFile

/**
 * Installs a Termux bootstrap zip into this app's own prefix.
 *
 * Termux binaries hard-code `/data/data/com.termux/files/usr`, so the whole
 * tree is rewritten to `/data/data/<our package>` **in place**: both strings
 * are the same length, so no ELF offset shifts and the files keep working.
 * See notes/architecture.md.
 *
 * The zip carries unix modes in the central directory's external attributes
 * (`java.util.zip` does not surface them, so this reads them by hand) —
 * without them `bin/bash` is not executable and symlinks become 2-byte files.
 */
/** Progress of an install step, for the UI to show. */
class Progress(val step: String, val done: Int, val total: Int)

object Bootstrap {
    private const val OLD = "/data/data/com.termux"
    private val OLD_BYTES = OLD.toByteArray()

    /** Replaces [OLD] with [newPrefix] in every regular file under [root]. */
    fun rewritePrefix(root: File, newPrefix: String) {
        require(newPrefix.length == OLD.length) {
            "prefix must be ${OLD.length} bytes, got ${newPrefix.length}"
        }
        val replacement = newPrefix.toByteArray()
        root.walkTopDown()
            .filter { it.isFile && !it.name.startsWith(".") }
            .forEach { file ->
                val bytes = file.readBytes()
                val at = indexOf(bytes, OLD_BYTES)
                if (at < 0) return@forEach
                file.writeBytes(replaceAll(bytes, OLD_BYTES, replacement))
            }
    }

    /**
     * Extracts [zip] (a Termux bootstrap: entries relative to the prefix, e.g.
     * `bin/bash`) into [prefix], applying unix modes and symlinks, then
     * rewrites the hard-coded Termux prefix to [newPrefix].
     */
    fun install(zip: File, prefix: File, newPrefix: String, onProgress: (Progress) -> Unit) {
        prefix.mkdirs()
        ZipFile(zip).use { zf ->
            val modes = readUnixModes(zip)
            val entries = zf.entries().toList()
            entries.forEachIndexed { index, entry ->
                val name = entry.name.trimEnd('/')
                if (name.isEmpty()) return@forEachIndexed
                val target = File(prefix, name)
                val mode = modes[name] ?: 0
                val fileType = mode and 0xF000
                when {
                    entry.isDirectory -> target.mkdirs()
                    fileType == 0xA000 -> { // symlink: content is the target
                        target.parentFile?.mkdirs()
                        target.delete()
                        val link = zf.getInputStream(entry).readBytes()
                            .toString(Charsets.UTF_8).trim()
                        val rewritten = if (link.startsWith(OLD)) newPrefix + link.substring(OLD.length) else link
                        try {
                            java.nio.file.Files.createSymbolicLink(target.toPath(), File(rewritten).toPath())
                        } catch (e: Exception) {
                            // Fall back to a copy-less marker; a missing symlink is
                            // reported by the self-test rather than silently ignored.
                            target.writeText(rewritten)
                        }
                    }
                    else -> {
                        target.parentFile?.mkdirs()
                        zf.getInputStream(entry).use { input ->
                            target.outputStream().use { out -> input.copyTo(out) }
                        }
                    }
                }
                if (entry.isDirectory) target.mkdirs()
                if (mode != 0) {
                    target.setReadable(true, false)
                    target.setWritable(mode and 0x80 != 0, false)
                    target.setExecutable(mode and 0x40 != 0 || mode and 0x01 != 0, false)
                }
                if (index % 200 == 0) onProgress(Progress(name, index, entries.size))
            }
        }
        onProgress(Progress("rewriting prefix", 0, 1))
        rewritePrefix(prefix, newPrefix)
        onProgress(Progress("done", 1, 1))
    }

    /** Unix mode per entry, from the central directory's external attributes. */
    private fun readUnixModes(zip: File): Map<String, Int> {
        val modes = HashMap<String, Int>()
        RandomAccessFile(zip, "r").use { raf ->
            val eocd = findEocd(raf) ?: return modes
            raf.seek(eocd + 10)
            val count = readLe16(raf)
            raf.seek(eocd + 16)
            var offset = readLe32(raf).toLong()
            // Central directory headers are contiguous; walk them.
            val buf = ByteArray(46)
            repeat(count) {
                raf.seek(offset)
                raf.readFully(buf)
                if (readLe32(buf, 0) != 0x02014b50) return modes
                val madeBy = readLe16(buf, 4)
                val external = readLe32(buf, 38)
                val nameLen = readLe16(buf, 28)
                val extraLen = readLe16(buf, 30)
                val commentLen = readLe16(buf, 32)
                val nameBytes = ByteArray(nameLen)
                raf.readFully(nameBytes)
                val name = String(nameBytes, Charsets.UTF_8).trimEnd('/')
                if ((madeBy shr 8) == 3) modes[name] = (external ushr 16) and 0xFFFF
                offset += 46L + nameLen + extraLen + commentLen
            }
        }
        return modes
    }

    private fun findEocd(raf: RandomAccessFile): Long? {
        val size = raf.length()
        val window = minOf(size, 66_000L).toInt()
        val tail = ByteArray(window)
        raf.seek(size - window)
        raf.readFully(tail)
        for (i in window - 22 downTo 0) {
            if (readLe32(tail, i) == 0x06054b50) return size - window + i
        }
        return null
    }

    private fun readLe16(raf: RandomAccessFile): Int {
        val b = ByteArray(2); raf.readFully(b); return readLe16(b, 0)
    }

    private fun readLe32(raf: RandomAccessFile): Int {
        val b = ByteArray(4); raf.readFully(b); return readLe32(b, 0)
    }

    private fun readLe16(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

    private fun readLe32(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or
            ((b[at + 1].toInt() and 0xFF) shl 8) or
            ((b[at + 2].toInt() and 0xFF) shl 16) or
            ((b[at + 3].toInt() and 0xFF) shl 24)

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    private fun replaceAll(haystack: ByteArray, needle: ByteArray, with: ByteArray): ByteArray {
        val out = haystack.copyOf()
        var at = indexOf(out, needle)
        while (at >= 0) {
            with.copyInto(out, at)
            at = indexOf(out, needle, at + needle.size)
        }
        return out
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray, from: Int): Int {
        outer@ for (i in from..haystack.size - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }
}
