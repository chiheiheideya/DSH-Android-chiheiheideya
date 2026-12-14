package io.github.jackwener.dsh.core.session

import android.content.Context
import java.io.File

/**
 * DSH 的「记忆」：跨会话的全局记忆 + 单次对话的会话记忆（都是 markdown 文本文件）。
 * 位置：files/dsh-home/memory.md 与 files/dsh-home/sessions/<id>/memory.md
 */
object MemoryStore {
    fun globalFile(ctx: Context): File = File(ctx.filesDir, "dsh-home/memory.md")
    fun sessionFile(ctx: Context, sessionId: String): File =
        File(ctx.filesDir, "dsh-home/sessions/" + sessionId + "/memory.md")

    fun read(file: File): String = runCatching { if (file.isFile) file.readText() else "" }.getOrDefault("")

    fun write(file: File, text: String) {
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(text)
        }
    }

    fun append(file: File, text: String) {
        val old = read(file)
        val t = text.trim()
        if (t.isEmpty()) return
        write(file, if (old.isBlank()) t else old.trimEnd() + "\n\n" + t)
    }
}
