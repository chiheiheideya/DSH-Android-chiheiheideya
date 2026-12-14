package io.github.jackwener.dsh.core.session

/**
 * 供工具查询当前会话的上下文用量（sessionId → 已用 token 数）。
 * SessionStore 构造时注册；避免工具直接依赖 SessionStore 造成注入循环。
 */
object ContextUsage {
    @Volatile var handler: ((String) -> Long)? = null
    @Volatile var window: ((String) -> Long)? = null

    data class Usage(val tokens: Long, val window: Long)

    fun of(sessionId: String): Usage {
        val t = runCatching { handler?.invoke(sessionId) ?: 0L }.getOrDefault(0L)
        val w = runCatching { window?.invoke(sessionId) ?: 0L }.getOrDefault(0L)
        return Usage(t, w)
    }
}
