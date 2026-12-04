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
    private const val PROOT_DEB_URL = "https://packages.termux.dev/apt/termux-main/pool/main/p/proot/proot_5.1.107.104_aarch64.deb"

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
                val ok = runCatching { untarGz(tarGz, tmp) }.getOrDefault(false)
                if (!ok || !File(tmp, "bin/sh").exists()) {
                    _state.value = State.Failed("解压 Linux 环境失败（rootfs 不完整）")
                    return@launch
                }
                if (rootfs(app).exists()) rootfs(app).deleteRecursively()
                tmp.renameTo(rootfs(app))
                tarGz.delete()
                // proot：作为可选组件下载（失败不影响 rootfs 就绪）
                runCatching {
                    val deb = File(base, "proot.deb")
                    download(PROOT_DEB_URL, deb) { done, total -> _state.value = State.Downloading("proot", done, total) }
                }
                _state.value = State.Done(rootfs(app).absolutePath)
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

    private suspend fun download(url: String, target: File, onProgress: (Long, Long) -> Unit) = withContext(Dispatchers.IO) {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 20_000
        conn.readTimeout = 60_000
        conn.instanceFollowRedirects = true
        val total = conn.contentLengthLong
        conn.inputStream.use { input ->
            target.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                var done = 0L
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
    }
}
