package io.github.jackwener.dsh.core.platform

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 内置 Termux（Linux）环境：下载 Alpine rootfs + proot，解压到应用私有目录。
 * 顶部横幅显示下载进度/失败原因；完成后消失，未完成则一直显示（用户可重试）。
 */
object TermuxEnv {
    private const val ROOTFS_URL = "https://dl-cdn.alpinelinux.org/alpine/v3.20/releases/aarch64/alpine-minirootfs-3.20.3-aarch64.tar.gz"
    private val PROOT_DEB_URLS = listOf(
    "https://packages.termux.dev/apt/termux-main/pool/main/p/proot/proot_5.1.107.104_aarch64.deb",
    "https://mirrors.tuna.tsinghua.edu.cn/termux/apt/termux-main/pool/main/p/proot/proot_5.1.107.104_aarch64.deb",
    "https://mirrors.bfsu.edu.cn/termux/apt/termux-main/pool/main/p/proot/proot_5.1.107.104_aarch64.deb"
)
    private val TALLOC_DEB_URLS = listOf(
    "https://packages.termux.dev/apt/termux-main/pool/main/l/libtalloc/libtalloc_2.5.0_aarch64.deb",
    "https://mirrors.tuna.tsinghua.edu.cn/termux/apt/termux-main/pool/main/l/libtalloc/libtalloc_2.5.0_aarch64.deb",
    "https://mirrors.bfsu.edu.cn/termux/apt/termux-main/pool/main/l/libtalloc/libtalloc_2.5.0_aarch64.deb"
)

    sealed interface State {
        data object Idle : State
        data class Downloading(val label: String, val done: Long, val total: Long) : State
        data class Done(val rootfs: String) : State
        data class Failed(val reason: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    fun base(ctx: Context) = File(ctx.filesDir, "termux")
    fun rootfs(ctx: Context) = File(base(ctx), "rootfs")
    fun ready(ctx: Context) = File(rootfs(ctx), "bin/sh").isFile

    /** 首次进入应用时调用：已就绪则空转，否则在后台下载。 */
    fun ensure(ctx: Context) {
        val app = ctx.applicationContext
        if (ready(app) || _state.value is State.Downloading) return
        kotlinx.coroutines.GlobalScope.launch(Dispatchers.IO) {
            try {
                val base = base(app).apply { mkdirs() }
                val tarGz = File(base, "rootfs.tar.gz")
                download(ROOTFS_URL, tarGz) { done, total -> _state.value = State.Downloading("Linux 环境", done, total) }
                val tmp = File(base, "rootfs.tmp").apply { deleteRecursively(); mkdirs() }
                // 用系统 tar（toybox 支持 -z，实测可靠）；Java 自解压太慢/不全
                val ok = runCatching {
                    ProcessBuilder("/system/bin/tar", "-xzf", tarGz.absolutePath, "-C", tmp.absolutePath)
                        .redirectErrorStream(true).start().waitFor() == 0
                }.getOrDefault(false)
                if (!ok || !File(tmp, "bin/sh").exists()) {
                    _state.value = State.Failed("解压 Linux 环境失败（rootfs 不完整）")
                    return@launch
                }
                if (rootfs(app).exists()) rootfs(app).deleteRecursively()
                // renameTo 在部分机型会失败；copyRecursively 又会被符号链接搞崩 → 用系统的 cp -r
                if (!tmp.renameTo(rootfs(app))) {
                    runCatching {
                        ProcessBuilder("/system/bin/cp", "-r", tmp.absolutePath + "/.", rootfs(app).absolutePath)
                            .start().waitFor()
                    }
                    if (!File(rootfs(app), "bin/sh").exists()) tmp.copyRecursively(rootfs(app), overwrite = true)
                    tmp.deleteRecursively()
                }
                tarGz.delete()
                // proot：作为可选组件下载并拆包（失败不影响 rootfs 就绪）
                runCatching {
                    val deb = File(base, "proot.deb")
                    downloadAny(PROOT_DEB_URLS, deb) { done, total -> _state.value = State.Downloading("proot", done, total) }
                    val prootDir = File(base, "proot").apply { mkdirs() }
                    extractDeb(deb, prootDir)
                    // libtalloc：proot 的依赖
                    val talloc = File(base, "libtalloc.deb")
                    runCatching {
                        downloadAny(TALLOC_DEB_URLS, talloc) { done, total -> _state.value = State.Downloading("依赖库", done, total) }
                        extractDeb(talloc, prootDir)
                    }
                }
                _state.value = State.Done(rootfs(app).absolutePath)
                // 环境就绪后自动预装常用工具（一次；模型随即可用 ffmpeg/python/git 等）
                runCatching { preinstall(app) }
            } catch (t: Throwable) {
                _state.value = State.Failed(t.message ?: t.javaClass.simpleName)
            }
        }
    }

    /** 纯 Java 解压 .tar.gz（不依赖系统的 tar/gunzip，任何机型都能解）。 */
    private fun untarGz(tarGz: File, dest: File): Boolean {
        java.util.zip.GZIPInputStream(tarGz.inputStream().buffered()).use { gz ->
            val header = ByteArray(512)
            val buf = ByteArray(32 * 1024)
            fun readFully(n: Int): Int {
                var off = 0
                while (off < n) {
                    val r = gz.read(header, off, n - off)
                    if (r < 0) return off
                    off += r
                }
                return n
            }
            while (true) {
                if (readFully(512) < 512) break
                if (header.all { it == 0.toByte() }) break
                val name = String(header, 0, 100).trimEnd('\u0000')
                if (name.isEmpty()) break
                val sizeStr = String(header, 124, 12).trim().trimEnd('\u0000')
                val size = sizeStr.toLongOrNull(8) ?: 0L
                val type = header[156].toInt().toChar()
                val target = File(dest, name)
                if (type == '5') {
                    target.mkdirs()
                } else if (type == '0' || type == '\u0000') {
                    target.parentFile?.mkdirs()
                    target.outputStream().buffered().use { out ->
                        var left = size
                        while (left > 0) {
                            val n = minOf(left, buf.size.toLong()).toInt()
                            val r = gz.read(buf, 0, n)
                            if (r < 0) break
                            out.write(buf, 0, r)
                            left -= r
                        }
                    }
                } else {
                    // 其他类型（链接等）跳过数据
                    var left = size
                    while (left > 0) {
                        val n = minOf(left, buf.size.toLong()).toInt()
                        val r = gz.read(buf, 0, n)
                        if (r < 0) break
                        left -= r
                    }
                }
                // 跳过填充到 512 边界
                val pad = (512 - (size % 512)) % 512
                var skipped = 0L
                while (skipped < pad) {
                    val r = gz.read(buf, 0, minOf(pad - skipped, buf.size.toLong()).toInt())
                    if (r < 0) break
                    skipped += r
                }
            }
        }
        return File(dest, "bin/sh").exists()
    }

    /** 纯 Java 拆 .deb：ar 归档 → data.tar.xz → XZ 解压 → tar 提取。 */
    private fun extractDeb(deb: File, dest: File) {
        val ar = deb.inputStream().buffered()
        val magic = ByteArray(8)
        if (ar.read(magic) != 8 || String(magic) != "!<arch>\n") return
        var data: ByteArray? = null
        while (true) {
            val hdr = ByteArray(60)
            var off = 0
            while (off < 60) {
                val r = ar.read(hdr, off, 60 - off)
                if (r < 0) break
                off += r
            }
            if (off < 60) break
            val name = String(hdr, 0, 16).trim()
            val sizeStr = String(hdr, 48, 10).trim()
            val size = sizeStr.toLongOrNull() ?: 0L
            val body = ByteArray(size.toInt())
            var read = 0
            while (read < body.size) {
                val r = ar.read(body, read, body.size - read)
                if (r < 0) break
                read += r
            }
            if (size % 2 == 1L) ar.read()
            if (name.startsWith("data.tar")) { data = body; break }
        }
        val raw = data ?: return
        val tarBytes = if (raw.size > 2 && raw[0] == 0xFD.toByte() && raw[1] == 0x37.toByte()) {
            org.tukaani.xz.XZInputStream(raw.inputStream()).use { it.readBytes() }
        } else raw
        extractTar(tarBytes, dest)
    }

    /** 纯 Java 解 tar 字节到目录（只取普通文件与目录）。 */
    private fun extractTar(bytes: ByteArray, dest: File) {
        var pos = 0
        while (pos + 512 <= bytes.size) {
            if (bytes[pos].toInt() == 0) break
            val name = String(bytes, pos, 100).trimEnd('\u0000')
            if (name.isEmpty()) break
            val size = String(bytes, pos + 124, 12).trim().trimEnd('\u0000').toLongOrNull(8) ?: 0L
            val type = bytes[pos + 156].toInt().toChar()
            val target = File(dest, name)
            val dataStart = pos + 512
            if (type == '0' || type == '\u0000') {
                target.parentFile?.mkdirs()
                target.outputStream().use { it.write(bytes, dataStart, size.toInt()) }
            } else if (type == '5') {
                target.mkdirs()
            } else if (type == '2') {
                // 符号链接：data 区就是链接目标（Alpine 的 /bin/sh、apk 全靠它）
                runCatching {
                    target.parentFile?.mkdirs()
                    val linkTo = String(bytes, dataStart, size.toInt()).trimEnd('\u0000')
                    java.nio.file.Files.createSymbolicLink(target.toPath(), java.nio.file.Paths.get(linkTo))
                }
            }
            pos = dataStart + ((size + 511) / 512 * 512).toInt()
        }
    }

    /** 下载（断点续传 + 3 次重试）：网络不稳时不会每次从头再来。 */
    /** 预装常用工具：一条 apk add 装齐（后台执行，失败不影响环境本身）。 */
    private fun preinstall(ctx: Context) {
        val proot = File(base(ctx), "proot/usr/bin/proot")
        val rootfs = rootfs(ctx)
        if (!proot.isFile || !File(rootfs, "bin/sh").exists()) return
        kotlinx.coroutines.GlobalScope.launch(Dispatchers.IO) {
            runCatching {
                val pb = ProcessBuilder(proot.absolutePath, "-r", rootfs.absolutePath,
                    "-b", "/sdcard", "-b", "/storage", "-w", "/root", "/bin/sh", "-c",
                    "apk update >/dev/null 2>&1; apk add --no-cache ffmpeg python3 py3-pip git yt-dlp imagemagick jq ripgrep p7zip curl wget")
                pb.environment()["LD_LIBRARY_PATH"] = File(base(ctx), "proot/usr/lib").absolutePath
                pb.environment()["PROOT_TMP_DIR"] = File(ctx.cacheDir, "proot").apply { mkdirs() }.absolutePath
                pb.start().waitFor()
            }
        }
    }

    /** 多源尝试：一个源失败就换下一个。 */
    private suspend fun downloadAny(urls: List<String>, target: File, onProgress: (Long, Long) -> Unit = { _, _ -> }) {
        var last: Throwable? = null
        for (u in urls) {
            try { download(u, target, onProgress); return } catch (t: Throwable) { last = t }
        }
        throw last ?: IllegalStateException("download failed")
    }

    private suspend fun download(url: String, target: File, onProgress: (Long, Long) -> Unit) = withContext(Dispatchers.IO) {
        var lastErr: String = "unknown"
        for (attempt in 1..3) {
            try {
                val existing = if (target.exists()) target.length() else 0L
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = true
                conn.connectTimeout = 20_000
                conn.readTimeout = 60_000
                if (existing > 0) conn.setRequestProperty("Range", "bytes=" + existing + "-")
                val code = conn.responseCode
                if (code == 416) {
                    // 416 = 现有文件已达到/超过远端长度：当作已下载完成
                    conn.disconnect()
                    if (target.length() > 0) return@withContext
                    lastErr = "HTTP 416"; continue
                }
                if (code != 200 && code != 206) { lastErr = "HTTP " + code; conn.disconnect(); continue }
                val total = if (code == 206) existing + conn.contentLengthLong else conn.contentLengthLong
                conn.inputStream.use { input ->
                    java.io.FileOutputStream(target, code == 206).use { out ->
                        val buf = ByteArray(128 * 1024)
                        var done = if (code == 206) existing else 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            done += n
                            onProgress(done, total)
                        }
                    }
                }
                conn.disconnect()
                if (total > 0 && target.length() == total) return@withContext
                lastErr = "大小不符（" + target.length() + "/" + total + "）"
            } catch (t: Throwable) {
                lastErr = t.message ?: t.javaClass.simpleName
            }
        }
        throw IllegalStateException("下载失败（重试 3 次）：" + lastErr)
    }
}
