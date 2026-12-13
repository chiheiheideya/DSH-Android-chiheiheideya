package io.github.jackwener.dsh.core.capability.tools

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.jackwener.dsh.core.capability.CallContext
import io.github.jackwener.dsh.core.capability.Tool
import io.github.jackwener.dsh.core.capability.ToolResult
import io.github.jackwener.dsh.core.capability.ToolSet
import io.github.jackwener.dsh.core.capability.int
import io.github.jackwener.dsh.core.capability.str
import io.github.jackwener.dsh.core.model.Risk
import io.github.jackwener.dsh.core.model.ToolGroup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 大文件下载：流式写入 + 自动重试（最多 3 次），比 shell 里的玩具 curl/wget 稳定得多。
 * 模型下载素材/安装包时优先用它。
 */
@Singleton
class DownloadTools @Inject constructor(@ApplicationContext private val context: Context) : ToolSet {
    override val tools = listOf(
        object : Tool("download", ToolGroup.System, Risk.write, false,
            "下载一个 HTTP/HTTPS 链接到本地文件（流式写入、自动重试 3 次、满速）。下载文件优先用它，别用 shell 的 curl/wget。", {
                string("url", "要下载的完整链接")
                string("path", "保存路径（绝对路径或相对 /sdcard），必须带文件名")
                int("timeout_s", "单次尝试的读超时秒数，默认 120")
            }) {
            override suspend fun invoke(args: JsonObject, call: CallContext): ToolResult {
                val url = args.str("url") ?: return ToolResult.error("invalid_args", "缺少 url")
                val path = args.str("path") ?: return ToolResult.error("invalid_args", "缺少 path")
                val timeout = (args.int("timeout_s") ?: 120).coerceIn(10, 1800)
                val target = if (path.startsWith("/")) File(path) else File("/sdcard", path)
                target.parentFile?.mkdirs()
                return withContext(Dispatchers.IO) {
                    var lastErr = "unknown"
                    for (attempt in 1..3) {
                        try {
                            val conn = URL(url).openConnection() as HttpURLConnection
                            conn.instanceFollowRedirects = true
                            conn.connectTimeout = 20_000
                            conn.readTimeout = timeout * 1000
                            conn.setRequestProperty("User-Agent", "DSH/1.0")
                            val code = conn.responseCode
                            if (code !in 200..299) {
                                lastErr = "HTTP " + code
                                conn.disconnect()
                                continue
                            }
                            val total = conn.contentLengthLong
                            val tmp = File(target.absolutePath + ".part")
                            var written = 0L
                            conn.inputStream.use { input ->
                                tmp.outputStream().use { out ->
                                    val buf = ByteArray(256 * 1024)
                                    while (true) {
                                        val n = input.read(buf)
                                        if (n <= 0) break
                                        out.write(buf, 0, n)
                                        written += n
                                    }
                                }
                            }
                            conn.disconnect()
                            if (total > 0 && written != total) {
                                lastErr = "大小不符（" + written + "/" + total + "）"
                                tmp.delete()
                                continue
                            }
                            if (target.exists()) target.delete()
                            if (!tmp.renameTo(target)) {
                                tmp.copyTo(target, overwrite = true)
                                tmp.delete()
                            }
                            return@withContext ToolResult.text("已下载 " + written + " 字节 → " + target.absolutePath +
                                if (total > 0) "（共 " + total + "）" else "")
                        } catch (e: Throwable) {
                            lastErr = e.message ?: e.javaClass.simpleName
                        }
                    }
                    ToolResult.error("download_failed", "下载失败（重试 3 次）：" + lastErr)
                }
            }
        }
    )
}
