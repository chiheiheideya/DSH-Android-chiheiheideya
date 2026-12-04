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
                val ok = runCatching {
                    // toybox 的 tar 对 -z 支持不一致：用 gunzip 管道喂给 tar 更稳
                    val p = ProcessBuilder("/system/bin/sh", "-c",
                        "gunzip -c " + tarGz.absolutePath + " | tar -xf - -C " + tmp.absolutePath).redirectErrorStream(true).start()
                    p.waitFor() == 0
                }.getOrDefault(false)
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
