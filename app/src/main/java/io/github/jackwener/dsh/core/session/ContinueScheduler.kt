package io.github.jackwener.dsh.core.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * 模型安排的「稍后继续」：到点给会话发继续提示。放成纯单例，避免 SessionTools ←→ SessionStore 的注入环。
 */
object ContinueScheduler {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val jobs = ConcurrentHashMap<String, Job>()
    private val _at = MutableStateFlow<Map<String, Long>>(emptyMap())
    /** sessionId → 到期时间（毫秒）。 */
    val at: StateFlow<Map<String, Long>> = _at.asStateFlow()

    /** 由 SessionStore 注册：真正执行"继续"的动作。 */
    @Volatile var handler: (suspend (String) -> Unit)? = null

    fun schedule(sessionId: String, delayMs: Long) {
        cancel(sessionId)
        val d = delayMs.coerceIn(1_000, 7L * 24 * 3600 * 1000)
        _at.value = _at.value + (sessionId to System.currentTimeMillis() + d)
        jobs[sessionId] = scope.launch {
            delay(d)
            _at.value = _at.value - sessionId
            jobs.remove(sessionId)
            runCatching { handler?.invoke(sessionId) }
        }
    }

    fun cancel(sessionId: String) {
        jobs.remove(sessionId)?.cancel()
        if (_at.value.containsKey(sessionId)) _at.value = _at.value - sessionId
    }

    fun atOf(sessionId: String): Long? = _at.value[sessionId]
}
