package io.github.jackwener.dsh.core.capability.tools

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.jackwener.dsh.core.capability.CallContext
import io.github.jackwener.dsh.core.capability.Tool
import io.github.jackwener.dsh.core.capability.ToolResult
import io.github.jackwener.dsh.core.capability.ToolSet
import io.github.jackwener.dsh.core.capability.int
import io.github.jackwener.dsh.core.capability.reqStr
import io.github.jackwener.dsh.core.model.Risk
import io.github.jackwener.dsh.core.model.ToolGroup
import io.github.jackwener.dsh.core.platform.TermuxEnv
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 内置 Linux 环境（Alpine rootfs + proot）：模型可直接跑 Linux 命令、用 apk 装软件。
 * 环境由 TermuxEnv 在启动时下载并解压（顶部横幅显示进度）。
 */
@Singleton
class LinuxTools @Inject constructor(@ApplicationContext private val context: Context) : ToolSet {
    private fun base() = TermuxEnv.base(context)
    private fun rootfs() = TermuxEnv.rootfs(context)
    private fun proot() = File(base(), "proot/usr/bin/proot")
    private fun libs() = File(base(), "proot/usr/lib")

    override val tools = listOf(
        object : Tool("linux", ToolGroup.System, Risk.dangerous, false,
            "在应用内置的 Linux（Alpine + proot）里执行命令：可以 apk add 安装 git/python/ffmpeg 等软件、跑脚本、处理文件。" +
                "环境首次使用会自动下载（顶部横幅显示进度）；未就绪时会返回错误。", {
                reqStr("command", "要执行的 shell 命令，例如: apk add --no-cache git && git --version")
                int("timeout_s", "超时秒数，默认 120")
            }) {
            override suspend fun invoke(args: JsonObject, call: CallContext): ToolResult {
                val cmd = args.reqStr("command")
                val timeout = (args.int("timeout_s") ?: 120).coerceIn(5, 900)
                if (!File(rootfs(), "bin/sh").exists() || !proot().exists()) {
                    return ToolResult.error("not_ready",
                        "Linux 环境还没准备好：rootfs 或 proot 缺失。请等待应用顶部横幅下载完成（或重启应用重试），期间仍可用 bash 工具（Android 自带命令）。")
                }
                return withContext(Dispatchers.IO) {
                    runCatching {
                        val pb = ProcessBuilder(proot().absolutePath, "-r", rootfs().absolutePath,
                            "-b", "/sdcard", "-b", "/storage", "-b", "/mnt", "-w", "/root", "/bin/sh", "-c", cmd)
                        val env = pb.environment()
                        env["LD_LIBRARY_PATH"] = libs().absolutePath
                        env["PROOT_TMP_DIR"] = File(context.cacheDir, "proot").apply { mkdirs() }.absolutePath
                        env["HOME"] = "/root"
                        env["PATH"] = "/usr/sbin:/usr/bin:/sbin:/bin"
                        val p = pb.start()
                        val out = StringBuilder()
                        val err = StringBuilder()
                        val t1 = kotlin.concurrent.thread(isDaemon = true) { runCatching { p.inputStream.bufferedReader().forEachLine { if (out.length < 200_000) out.append(it).append('\n') } } }
                        val t2 = kotlin.concurrent.thread(isDaemon = true) { runCatching { p.errorStream.bufferedReader().forEachLine { if (err.length < 20_000) err.append(it).append('\n') } } }
                        val done = p.waitFor(timeout.toLong(), TimeUnit.SECONDS)
                        if (!done) p.destroyForcibly()
                        t1.join(2000); t2.join(500)
                        val text = out.toString().takeLast(100_000) + (if (err.isNotEmpty()) "\n[stderr]\n" + err.toString().takeLast(10_000) else "")
                        if (!done) ToolResult.error("timeout", "命令超过 " + timeout + " 秒被终止。\n" + text)
                        else ToolResult.text("exit=" + p.exitValue() + "\n" + text.ifBlank { "(无输出)" })
                    }.getOrElse { ToolResult.error("failed", it.message ?: it.javaClass.simpleName) }
                }
            }
        }
    )
}
