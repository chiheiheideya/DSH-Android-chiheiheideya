package io.github.jackwener.dsh.core.session

import android.content.Context
import android.net.Uri
import android.os.Environment
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.jackwener.dsh.R
import io.github.jackwener.dsh.core.capability.CapabilityHub
import io.github.jackwener.dsh.core.capability.ShotStore
import io.github.jackwener.dsh.core.data.EventEntity
import io.github.jackwener.dsh.core.data.RuleDao
import io.github.jackwener.dsh.core.data.SessionDao
import io.github.jackwener.dsh.core.data.SessionEntity
import io.github.jackwener.dsh.core.data.SettingsRepository
import io.github.jackwener.dsh.core.data.UsageDao
import io.github.jackwener.dsh.core.data.UsageEntity
import io.github.jackwener.dsh.core.engine.EngineBackgroundStartException
import io.github.jackwener.dsh.core.engine.EngineManager
import io.github.jackwener.dsh.core.engine.EngineState
import io.github.jackwener.dsh.core.engine.JsonRpcPeer
import io.github.jackwener.dsh.core.engine.TurnWakeLock
import io.github.jackwener.dsh.core.engine.EngineStartException
import io.github.jackwener.dsh.core.engine.JsonRpcException
import io.github.jackwener.dsh.core.engine.NoCredentialsException
import io.github.jackwener.dsh.core.platform.RecycleBin
import io.github.jackwener.dsh.core.engine.RpcJson
import io.github.jackwener.dsh.core.model.PermissionPreset
import io.github.jackwener.dsh.core.model.Risk
import io.github.jackwener.dsh.core.model.RuleSpec
import io.github.jackwener.dsh.core.model.ruleIdOfSession
import io.github.jackwener.dsh.core.platform.AppVisibility
import io.github.jackwener.dsh.core.platform.Connectivity
import io.github.jackwener.dsh.core.platform.DeferredRuns
import io.github.jackwener.dsh.core.platform.Notifications
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.putJsonArray
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

enum class ApprovalOutcome { AllowOnce, AllowSession, Reject }

/** The engine refused a conversation's model route (`android/session/model`, #53). */
class SessionModelRefused(val label: String, message: String, cause: Throwable) : Exception(message, cause)

/**
 * Sessions: sends prompts, persists every `session.event` (plus app-local error/stop records) as
 * the single log both the conversation and trajectory views project from, keeps the app-side
 * message queue, and answers dsh's server requests (approvals, user questions) and the
 * capability layer's just-in-time permission requests.
 */
@Singleton
class SessionStore @Inject constructor(
    @ApplicationContext private val context: Context,
    private val engine: EngineManager,
    private val dao: SessionDao,
    private val rules: RuleDao,
    private val usage: UsageDao,
    private val settings: SettingsRepository,
    private val capabilities: CapabilityHub,
    private val wakeLock: TurnWakeLock,
    /** `android.ext.*` notifications (plugin progress / changes / notices) go to 设置 → 扩展. */
    private val extensions: dagger.Lazy<io.github.jackwener.dsh.core.extensions.ExtensionsRepository>,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> android.util.Log.e(TAG, "session task crashed", e) })
    private val states = ConcurrentHashMap<String, MutableStateFlow<SessionLive>>()
    private val loadLock = Mutex()
    private val approvals = ConcurrentHashMap<String, CompletableDeferred<ApprovalOutcome>>()
    private val questions = ConcurrentHashMap<String, CompletableDeferred<JsonElement>>()
    private val permissions = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val takeovers = ConcurrentHashMap<String, CompletableDeferred<TakeoverAnswer>>()
    /**
     * Sessions whose task was already continued automatically once (after an engine loss or an
     * offline failure). Kept across the continuation turn and after it, so a continuation that
     * fails again can never arm another one; cleared only when the user starts a new task (a
     * non-app prompt on an idle or network-waiting session, 重试) or stops the run.
     */
    private val autoContinued = ConcurrentHashMap.newKeySet<String>()
    private val sessionGrants = ConcurrentHashMap<String, MutableSet<String>>()
    /** sessionId -> engine generation it was last resumed/created in. */
    private val resumedIn = ConcurrentHashMap<String, Int>()
    private val logSeqs = LogSeqs()
    private val localSeq = AtomicLong(-System.currentTimeMillis())
    /** Prompt attempts per session; an `app/error` is reported once per attempt (see [appendLocal]). */
    private val attempts = ConcurrentHashMap<String, Int>()
    private val errorReported = ConcurrentHashMap<String, Int>()
    /** viewer (a conversation screen) -> the session it shows. */
    private val viewers = ConcurrentHashMap<Any, String>()
    /**
     * Root sessions the app owns (a row it wrote, see [SessionVisibility]); only these and their
     * subagents (`root/child`) get a [status] entry. Plugins' background sessions run in the same
     * engine but must not drive the sidebar, the floating ball or the "running" notification's tap.
     */
    private val ownedRoots = ConcurrentHashMap.newKeySet<String>()

    /** Conversations deleted in this process: their ids are never prompted again (see [deleted]). */
    private val deletedIds = ConcurrentHashMap.newKeySet<String>()
    private val _deleted = MutableSharedFlow<String>(extraBufferCapacity = 16)
    /**
     * A conversation was deleted. A screen showing it moves to a new one: the engine keeps the deleted
     * session's log, so a message under the same id would continue it, or fail after an engine restart (#57).
     */
    val deleted: SharedFlow<String> = _deleted.asSharedFlow()

    private val _status = MutableStateFlow<Map<String, RowStatus>>(emptyMap())
    /** Live sidebar status per session (approval / question / running). */
    val status: StateFlow<Map<String, RowStatus>> = _status.asStateFlow()

    /** The session list (drawer, quick panel): [SessionVisibility.listed], the rule notifications share. */
    /** 回收站里的会话 id（删除先放这里，可恢复；不删数据）。 */
    val recycled: MutableStateFlow<Set<String>> = MutableStateFlow(RecycleBin.entries(context).keys)


    val conversations: Flow<List<SessionEntity>> = dao.observeTopLevel().map { rows -> rows.filter(SessionVisibility::listed) }

    init {
        // Rows still marked running belong to a previous app process (both processes died): the
        // turn is gone, so show it as interrupted with 继续 rather than silently idle.
        scope.launch {
            // 归档 removed: old archived conversations are deleted for good on start.
            dao.allSessions().filter { it.archived }.forEach { delete(it.id) }
        }
        scope.launch { runCatching { importSessionsFromStaging() }.onFailure { android.util.Log.w(TAG, "session import failed", it) } }
        scope.launch {
            dao.running().forEach { row ->
                dao.setRunning(row.id, false)
                if (row.parentId == null) appendLocal(row.id, "app/error", buildJsonObject {
                    put("kind", "engine_lost"); put("message", context.getString(R.string.err_interrupted_previous))
                })
            }
        }
    }
    /**
     * 设置 → 导入数据（文件夹）选中「按会话分目录」的全量导出后：DataTransfer 把它放进
     * $DSH_HOME/android/import-sessions，这里让引擎侧转换（结构修复 + seq 重编号）并落到会话库。
     * 默认不写引擎日志（writeLog=false）：旧导出的信封字段与部分事件已缺失，写进 sessions/ 会打不开。
     */
    /** 会话导入进度（设置页显示「正在导入 2/3：会话名」）。 */
    data class ImportProgress(val done: Int, val total: Int, val name: String)

    val importProgress = MutableStateFlow<ImportProgress?>(null)

    /** 最近一次导入/导出失败的原因（设置页显示在「引擎」下方，方便截图给人看）。 */
    val transferError = MutableStateFlow<String?>(null)

    suspend fun importSessionsFromStaging() = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, "dsh-home/android/import-sessions")
        if (!dir.isDirectory) return@withContext
        val sessions = dir.listFiles().orEmpty()
            .filter { it.isDirectory && File(it, "session.json").isFile && File(it, "events.jsonl").isFile }
            .sortedBy { it.name }
        if (sessions.isEmpty()) return@withContext
        val errorFile = File(context.filesDir, "dsh-home/android/import-error.txt")
        try {
            // 导入前先停引擎：旧会话日志/锁可能被引擎进程持有，直接写会报「会话已存在」
            runCatching { engine.stop() }
            // control() 是给登录/配置用的通道：**没登录也能把引擎拉起来**（sdk() 会抛 NoCredentialsException，
            // 而导入是本地操作，不该依赖登录 —— 之前"导入失败"就是这个原因）。
            val sdk = engine.control()
            var done = 0
            var failed = 0
            val failures = StringBuilder()
            for (sessionDir in sessions) {
                importProgress.value = ImportProgress(done, sessions.size, sessionDir.name)
                // 单个会话失败不影响其它会话（以前一个抛错整批中止，只导进去前几个）
                runCatching {
                    val result = sdk.request("android/session/import", buildJsonObject {
                        put("dir", dir.absolutePath)
                        put("only", sessionDir.name) // 一次一个会话：请求短、能报进度
                        put("writeLog", true) // 写完整日志：模型能看到全部历史（不只是摘要）
                    })
                    writeImportedSession(result as? JsonObject)
                }.onFailure { e ->
                    failed++
                    failures.append(sessionDir.name).append(": ")
                        .append(e.message ?: e.javaClass.simpleName).append("\n")
                    android.util.Log.w(TAG, "session import failed: " + sessionDir.name, e)
                }
                done++
                importProgress.value = ImportProgress(done, sessions.size, sessionDir.name)
            }
            if (failed > 0) {
                runCatching { errorFile.writeText(failures.toString()) }
                transferError.value = "导入完成：" + (done - failed) + " 个成功，" + failed + " 个失败（原因见 导入/导出日志）"
            }
            // 处理过的目录挪走，避免每次启动重复导入
            dir.renameTo(File(dir.parentFile, "import-sessions-done-" + System.currentTimeMillis()))
            runCatching { errorFile.delete() }
            transferError.value = null
        } catch (e: Throwable) {
            // 把原因落盘：设置页提示"导入失败"，这里留可读的细节
            runCatching { errorFile.writeText((e.message ?: e.javaClass.name) + "\n") }
            transferError.value = "导入失败：" + (e.message ?: e.javaClass.simpleName)
            android.util.Log.w(TAG, "import sessions from staging failed", e)
            throw e
        } finally {
            importProgress.value = null
        }
    }

    /** 引擎返回的元数据 + import-rows/<id>.jsonl 的事件行 → 会话库（逐行读、分批 500 条）。 */
    private suspend fun writeImportedSession(result: JsonObject?) {
        // 引擎返回可能缺失（请求超时/异常）：JS 一定把每行事件写进 import-rows/<id>.jsonl，
        // 所以以 import-rows 目录为**权威来源**兜底，避免"导入成功但会话不出现"。
        val rowsDir = File(context.filesDir, "dsh-home/android/import-rows")
        val fromEngine = result?.get("sessions") as? JsonArray
        val entries: List<Triple<String, String, Long>> = fromEngine?.mapNotNull { element ->
            val o = element as? JsonObject ?: return@mapNotNull null
            val id = o["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            Triple(id, o["title"]?.jsonPrimitive?.contentOrNull ?: id, o["createdAt"]?.jsonPrimitive?.longOrNull ?: System.currentTimeMillis())
        } ?: rowsDir.listFiles().orEmpty().map { Triple(it.nameWithoutExtension, it.nameWithoutExtension, System.currentTimeMillis()) }
        for ((id, title0, createdAt) in entries) {
            val title = title0.ifBlank { id }
            val rowsFile = File(context.filesDir, "dsh-home/android/import-rows/$id.jsonl")
            var lastTime = 0L
            val chat = StringBuilder()
            if (rowsFile.isFile) {
                val reader = rowsFile.bufferedReader()
                try {
                    var batch = ArrayList<EventEntity>(512)
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isBlank()) continue
                        val r = runCatching { RpcJson.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
                        val seq = r["seq"]?.jsonPrimitive?.longOrNull ?: continue
                        val type = r["type"]?.jsonPrimitive?.contentOrNull ?: continue
                        val time = r["time"]?.jsonPrimitive?.longOrNull ?: 0L
                        if (time > lastTime) lastTime = time
                        batch.add(EventEntity(id, seq, type, r["json"]?.jsonPrimitive?.contentOrNull ?: "{}", time))
                        // 摘要只留对话文本（用户/助手），截断到 ~6000 字
                        if (chat.length < 6000 && (type == "user/message" || type == "assistant/message")) {
                            val body = runCatching { RpcJson.parseToJsonElement(r["json"]?.jsonPrimitive?.contentOrNull ?: "{}").jsonObject }.getOrNull()
                            val c = body?.get(if (type == "user/message") "content" else "message")
                            val txt = runCatching {
                                val arr = if (type == "user/message") c as? JsonArray else ((c as? JsonObject)?.get("content") as? JsonArray)
                                arr?.joinToString("") { b -> ((b as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull ?: "") } ?: ""
                            }.getOrDefault("")
                            if (txt.isNotBlank()) chat.append(if (type == "user/message") "用户：" else "助手：").append(txt.take(600)).append("\n")
                        }
                        if (batch.size >= 500) { dao.insertEvents(batch); batch = ArrayList(512) }
                    }
                    if (batch.isNotEmpty()) dao.insertEvents(batch)
                } finally { reader.close() }
            }
            lockImportedTitle(id, title)
            if (chat.isNotBlank()) runCatching {
                val dir = File(context.filesDir, "dsh-home/android/import-summaries").apply { mkdirs() }
                File(dir, "$id.txt").writeText(chat.toString())
            }
            dao.upsert(SessionEntity(
                id = id, title = title, createdAt = createdAt,
                updatedAt = if (lastTime > 0) lastTime else System.currentTimeMillis(),
            ))
        }
    }

    /**
     * 用户在设置里选完导入目录后**立刻**导入（不用重启）：DataTransfer 已经把会话目录放进
     * $DSH_HOME/android/import-sessions，这里转换 + 落库并返回新增会话数（-1 = 没有待导入目录）。
     * 列表走 Room Flow，写完就刷新。
     */
    suspend fun importStagedSessions(): Int = withContext(Dispatchers.IO) {
        try {
            val dir = File(context.filesDir, "dsh-home/android/import-sessions")
            if (!dir.isDirectory || dir.listFiles().isNullOrEmpty()) return@withContext -1
            val before = runCatching { dao.allSessions().size }.getOrDefault(0)
            importSessionsFromStaging()
            val after = runCatching { dao.allSessions().size }.getOrDefault(0)
            (after - before).coerceAtLeast(0)
        } catch (e: Throwable) {
            android.util.Log.w(TAG, "import staged sessions failed", e)
            -2
        }
    }

    /** 等引擎可用（导入发生在启动后，引擎可能还在起）。 */
    private suspend fun waitForSdk(): JsonRpcPeer? {
        repeat(40) {
            engine.sdkIfReady()?.let { return it }
            delay(500)
        }
        return null
    }

    fun observeSession(id: String): Flow<SessionEntity?> = dao.observe(id)

    suspend fun state(sessionId: String): StateFlow<SessionLive> = flowOf(sessionId)

    /**
     * The session footer preset (used by tools that behave differently in 完全权限, e.g. protected
     * pages). Reads the cached state first; an unknown id falls back to the settings default.
     */
    suspend fun presetOf(sessionId: String): io.github.jackwener.dsh.core.model.PermissionPreset =
        runCatching { flowOf(sessionId).value.preset }
            .getOrElse { settings.current().defaultPreset }
    private suspend fun flowOf(sessionId: String): MutableStateFlow<SessionLive> = states[sessionId] ?: loadLock.withLock {
        states[sessionId]?.let { return it }
        val entity = dao.get(sessionId)
        if (entity != null && entity.parentId == null) ownedRoots += sessionId
        // Parsing a long log (tool results included) is real work: never on the caller's (often Main) thread.
        val events = dao.events(sessionId).let { rows -> withContext(Dispatchers.Default) { rows.map { it.toLogged() } } }
        val preset = entity?.preset?.let { PermissionPreset.of(it) } ?: settings.current().defaultPreset
        android.util.Log.i(TAG, "session $sessionId loaded: preset ${preset.id} (${if (entity?.preset != null) "session row" else "settings default"})")
        MutableStateFlow(SessionLive(sessionId, entity?.title ?: "", events, running = false, preset = preset, modeId = entity?.modeId,
            model = SessionModels.of(entity), exists = entity != null))
            .also { states[sessionId] = it }
    }

    private suspend fun mutate(sessionId: String, f: (SessionLive) -> SessionLive) {
        val flow = flowOf(sessionId)
        flow.update(f)
        val s = flow.value
        val st = when {
            s.approvals.isNotEmpty() || s.permissions.isNotEmpty() || s.takeovers.isNotEmpty() -> RowStatus.Approval
            s.questions.isNotEmpty() -> RowStatus.Question
            s.running -> RowStatus.Running
            else -> RowStatus.Idle
        }
        if (sessionId.substringBefore('/') in ownedRoots) _status.update { if (it[sessionId] == st) it else it + (sessionId to st) }
        // CPU stays awake only while some turn is actively running (not while it waits for the user, an unlock or the network).
        if (states.values.any { it.value.running && !it.value.hasPendingRequest && !it.value.waitingForUnlock && !it.value.waitingForNetwork }) wakeLock.hold() else wakeLock.release()
    }

    private fun EventEntity.toLogged() = LoggedEvent(seq, type, time, RpcJson.parseToJsonElement(json) as JsonObject)

    fun hasRunning() = states.values.any { it.value.running }

    /**
     * Runs the engine is executing now. A fresh prompt still waiting for the engine to start is not
     * one, but a running session that is steered (sent to again mid-turn) is: [prompt] leaves its
     * startingEngine unset, so a route change never restarts the engine under it.
     */
    fun hasEngineRuns() = states.values.any { it.value.running && !it.value.startingEngine }

    fun newSessionId(): String = UUID.randomUUID().toString()

    /**
     * Which session [viewer] (a conversation screen: home, quick panel) shows; null when it goes
     * away. A session counts as seen while any viewer shows it (clears its completed-unread dot); also
     * called again when the screen comes back to the front. Seeing it clears its notification (#43).
     */
    fun setViewing(viewer: Any, sessionId: String?) {
        if (sessionId == null) viewers.remove(viewer) else viewers[viewer] = sessionId
        if (sessionId != null) {
            runCatching { Notifications.cancelSession(context, sessionId) }
            scope.launch { dao.setUnread(sessionId, false) }
        }
    }

    /**
     * A session the engine runs for someone else ([SessionVisibility]): it reported events, but the app never
     * wrote a row for it (a plugin's background session). Links to it open nothing. A new conversation that
     * is still being created (quick panel 在应用中打开, a deferred run) has no engine events yet and is not one.
     */
    suspend fun isForeign(sessionId: String): Boolean =
        dao.get(sessionId) == null && states[sessionId]?.value?.events?.any { it.seq >= 0 } == true

    private fun isViewed(sessionId: String) = sessionId in viewers.values

    /** Subagent logs, from the live per-session state (loaded once, then kept current by the event stream). */
    suspend fun childEvents(sessionId: String): List<List<LoggedEvent>> =
        dao.children(sessionId).map { c -> flowOf(c.id).value.events }

    /** The composer took the [SessionLive.restoredDraft]. */
    fun consumeRestoredDraft(sessionId: String) = scope.launch { mutate(sessionId) { it.copy(restoredDraft = null) } }

    // ---- sending ---------------------------------------------------------------------------------

    /**
     * User send from the composer. While a run is active the message waits in the app-side queue
     * (dsh 排队发送) unless [now] is set (插话发送) or it carries images: then it is steered into the
     * running turn ([steer]).
     */
    suspend fun send(sessionId: String, text: String, now: Boolean = false) {
        // The session's preset is the store's (row value, or the settings default for a new id;
        // setPreset changes it): a caller's copy can belong to the previously shown session.
        val live = flowOf(sessionId).value
        if (live.running && !now) {
            mutate(sessionId) { it.copy(queue = it.queue + QueuedMessage(UUID.randomUUID().toString(), text)) }
            return
        }
        if (live.steerable) steer(sessionId, text) else prompt(sessionId, text)
    }

    fun removeQueued(sessionId: String, id: String) = scope.launch { mutate(sessionId) { s -> s.copy(queue = s.queue.filterNot { it.id == id }) } }

    /** 立即发送 on a queued message: steered into the running turn, or a new prompt when none runs. */
    suspend fun sendQueuedNow(sessionId: String, id: String) {
        val q = flowOf(sessionId).value.queue.firstOrNull { it.id == id } ?: return
        mutate(sessionId) { s -> s.copy(queue = s.queue.filterNot { it.id == id }) }
        if (flowOf(sessionId).value.steerable) steer(sessionId, q.text) else prompt(sessionId, q.text)
    }

    /** A turn runs in the engine now (not one waiting for the engine to start or for the network). */
    private val SessionLive.steerable get() = running && !startingEngine && !waitingForNetwork

    /**
     * Sends [text] into the running turn (`session/prompt` `mode: 'steer'`, ENGINE-CONTRACT §2): dsh
     * claims it at the turn's next step boundary, so the model sees it before its next request. It
     * shows at once as a pending bubble ([SessionLive.steers]) that the logged `user/message`
     * replaces ([SessionLive.withLogged]). A refused steer is not lost: while the run lasts it goes to
     * the queue (sent after the turn); with images, or once the run is over, through [prompt].
     */
    private suspend fun steer(sessionId: String, text: String) {
        val id = UUID.randomUUID().toString()
        mutate(sessionId) { it.withSteer(SteerMessage(id, text, 0)) }
        // The user spoke: the capability guards start again, as for a prompt (steering stays the same task).
        capabilities.onUserPrompt(sessionId, text)
        try {
            val result = engine.sdk().request("session/prompt", buildJsonObject {
                put("sessionId", sessionId)
                putJsonArray("contentBlocks") {
                    addJsonObject { put("type", "text"); put("text", text) }
                }
                put("mode", "steer")
            }) as? JsonObject
            mutate(sessionId) { it.steerAccepted(id, result?.s("messageId")) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w(TAG, "steer into $sessionId refused: ${e.message}")
            val live = flowOf(sessionId).value
            // Already handed back (the run stopped or the engine was lost meanwhile).
            if (live.steers.none { it.id == id }) return
            if (live.running) { mutate(sessionId) { it.steersQueued(listOf(id)) }; return }
            mutate(sessionId) { s -> s.copy(steers = s.steers.filterNot { it.id == id }) }
            prompt(sessionId, text)
        }
    }

    /**
     * Sends a prompt to the engine; creates the session row on first use. Never throws for
     * engine problems: a failure becomes an `app/error` record in the log (shown as a failed
     * turn with a retry affordance) and the session goes back to idle.
     */
    /**
     * 导入会话的"旧上下文注入"：导入时写了 `android/import-summaries/<id>.txt`，
     * 这里在**第一条消息**前拼上摘要（然后删掉，避免每轮都占 token）。
     * 这是不依赖引擎日志校验的续聊方案：模型直接读到旧对话，不用自己再翻记录。
     */
    private suspend fun withImportedContext(sessionId: String, text: String): String = withContext(Dispatchers.IO) {
        if (text.startsWith(APP_PROMPT_PREFIX)) return@withContext text
        runCatching {
            val f = File(context.filesDir, "dsh-home/android/import-summaries/$sessionId.txt")
            if (!f.isFile) return@withContext text
            val summary = f.readText()
            f.delete()
            if (summary.isBlank()) text
            else "【以下是这个会话在旧版本里的历史对话，请据此理解上下文后回答，不要说自己看不到历史】\n" + summary + "\n\n【用户现在说】\n" + text
        }.getOrDefault(text)
    }

    suspend fun prompt(sessionId: String, rawText: String, ruleId: Long? = null) {
        val now = System.currentTimeMillis()
        val existing = dao.get(sessionId)
        val live = flowOf(sessionId).value
        // 从旧版本导入的会话：第一次发消息时把历史摘要一并带上
        val text = withImportedContext(sessionId, rawText)
        attempts.merge(sessionId, 1, Int::plus)
        val appPrompt = text.startsWith(APP_PROMPT_PREFIX)
        // Steering a running turn (also a queued message sent now) stays part of the same task.
        if (!appPrompt && (!live.running || live.waitingForNetwork)) autoContinued.remove(sessionId)
        if (!appPrompt) capabilities.onUserPrompt(sessionId, text)
        // A prompt the app sent for the user is not re-sent verbatim by 重试 (that asks to continue).
        val retryText = text.takeUnless { appPrompt }
        if (existing?.parentId == null) ownedRoots += sessionId
        // A conversation the user starts keeps its own model from now on (#53): the one picked in the
        // composer, else a copy of the default. Automation runs keep following the default.
        val ownModel = live.model ?: settings.current().takeIf { existing == null && ruleId == null && ruleIdOfSession(sessionId) == null }?.let(SessionModels::default)
        if (existing == null) dao.upsert(SessionEntity(sessionId, text.lineSequence().first().take(40), now, now, ruleId, running = true, preset = live.preset.id, modeId = live.modeId,
            modelProvider = ownModel?.provider, modelId = ownModel?.model, modelEffort = ownModel?.effort))
        else dao.setRunning(sessionId, true)
        // Steering a running session keeps it an engine run (no startingEngine): see hasEngineRuns.
        mutate(sessionId) { it.copy(running = true, exists = true, runStartedAt = it.runStartedAt.takeIf { _ -> live.running } ?: now,
            startingEngine = it.startingEngine || !live.running, waitingForNetwork = false, model = it.model ?: ownModel) }
        engine.cancelIdleShutdown()
        if (ruleIdOfSession(sessionId) != null && engine.restarts.open && engine.state.value != EngineState.Ready) {
            // Circuit breaker open: automations do not restart a crash-looping engine (Doctor shows why).
            fail(sessionId, "engine", context.getString(R.string.err_engine_crash_loop), null, retryText)
            return
        }
        try {
            val model = runModel(sessionId)
            val sdk = engine.sdk(engine.sessionRoute(model))
            mutate(sessionId) { it.copy(startingEngine = false) }
            engine.markSessionOpened()
            val gen = engine.generation
            if (resumedIn[sessionId] != gen && (live.events.none { it.seq >= 0 } || resume(sdk, sessionId))) resumedIn[sessionId] = gen
            // The guard needs the conversation's permission mode (ENGINE-CONTRACT: android/session/permission),
            // plugin-mode its session mode (android/session/mode); both are re-sent before every prompt,
            // also after a resume (a new engine generation knows neither).
            sendPreset(sdk, sessionId, flowOf(sessionId).value.preset)
            sendMode(sdk, sessionId, flowOf(sessionId).value.modeId)
            // Its level is checked against what this engine reported (refreshed at start).
            sendModel(sdk, sessionId, engine.sessionRoute(model))
            val request = buildJsonObject {
                put("sessionId", sessionId)
                putJsonArray("contentBlocks") {
                    addJsonObject { put("type", "text"); put("text", text) } // 不再往用户消息里拼「请全程用中文」前缀（会显示在聊天记录里）
                }
            }
            try {
                sdk.request("session/prompt", request)
            } catch (e: JsonRpcException) {
                // #57: the engine has this session, but not open in this generation (it was opened in an earlier one
                // before any of its events reached the app, so it was not resumed above): open it, then prompt again.
                if (!SessionOpen.alreadyExists(e.message) || sessionId in deletedIds) throw e
                android.util.Log.w(TAG, "session $sessionId exists in the engine but was not open: resuming it (${e.message})")
                if (!resume(sdk, sessionId)) throw e
                resumedIn[sessionId] = gen
                sendPreset(sdk, sessionId, flowOf(sessionId).value.preset)
                sendMode(sdk, sessionId, flowOf(sessionId).value.modeId)
                sendModel(sdk, sessionId, engine.sessionRoute(model))
                sdk.request("session/prompt", request)
            }
        } catch (e: NoCredentialsException) {
            fail(sessionId, "no_credentials", e.message ?: "", null, retryText)
        } catch (e: SessionModelRefused) {
            fail(sessionId, "engine", context.getString(R.string.err_session_model, e.label, e.message ?: ""), null, retryText)
        } catch (e: EngineBackgroundStartException) {
            // Android 12+ refused the engine's foreground service from the background (e.g. battery
            // optimization re-enabled): degrade to a notification that runs the task when tapped.
            val rule = ruleId ?: ruleIdOfSession(sessionId)
            fail(sessionId, "engine", context.getString(R.string.err_bg_start), null, retryText)
            val label = rule?.let { rules.get(it) }?.let { runCatching { RpcJson.decodeFromString(RuleSpec.serializer(), it.specJson).name }.getOrNull() }
                ?: dao.get(sessionId)?.title ?: text.take(40)
            DeferredRuns.post(context, sessionId, text, rule, label)
        } catch (e: EngineStartException) {
            // 引擎起不来是最常见的一类失败：给中文说明 + 可执行的下一步，而不是把英文堆给用户
            val why = e.message ?: "未知原因"
            val adv = when {
                why.contains("No DeepSeek API key", true) || why.contains("not signed in", true) ->
                    "还没有登录或配置 API Key。"
                why.contains("session", true) && why.contains("exists", true) ->
                    "这个会话的引擎日志读不出来（可能是旧版本导入的）。"
                why.contains("working-directory", true) || why.contains("directory does not exist", true) ->
                    "会话的工作目录不存在（多是从旧设备/旧版本迁移过来的路径）。"
                why.contains("native", true) || why.contains("dlopen", true) ->
                    "引擎的原生组件没加载起来（安装包可能不完整，建议重新安装）。"
                else -> "引擎没能启动。"
            }
            fail(sessionId, "engine",
                adv + "可以按顺序试：① 点下面的「重启引擎并重试」；② 去 设置 → 手机权限 检查权限；③ 仍然失败就把这段错误发给 AI，让它读日志排查。\n〔原始错误〕" + why,
                e.log, retryText)
        } catch (e: JsonRpcException) {
            // 重复导入 / 旧日志不合法时引擎只会说 "already exists"：换成一句人话，别把英文技术错误甩给用户
            if (SessionOpen.alreadyExists(e.message)) {
                fail(sessionId, "engine",
                    "这个会话的引擎日志读不出来（多半是从旧版本导入的）。去 设置 → 关于 →「导入数据（文件夹）」重新导入它，或者删掉这个会话重来。\n〔原始错误〕" + (e.message ?: ""),
                    e.code.toString(), retryText)
            } else {
                fail(sessionId, "engine", e.message ?: "", e.code.toString(), retryText)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            fail(sessionId, "engine", e.message ?: e.javaClass.simpleName, null, retryText)
        }
    }

    /**
     * Re-opens a session logged in an earlier engine generation. dsh's resume can fail transiently
     * (the dead generation's journal lease, a timeout), and a prompt without it would start a
     * context-less session, so it is retried once; an unresumed session tries again on its next
     * prompt in this generation instead of being marked resumed.
     */
    private suspend fun resume(sdk: io.github.jackwener.dsh.core.engine.JsonRpcPeer, sessionId: String): Boolean {
        repeat(2) { attempt ->
            try {
                sdk.request("session/resume", buildJsonObject { put("sessionId", sessionId) })
                return true
            } catch (e: JsonRpcException) {
                if (e.message?.contains("already open") == true) return true
                android.util.Log.w(TAG, "session/resume $sessionId failed (attempt ${attempt + 1}): ${e.message}")
                if (attempt == 0) delay(RESUME_RETRY_MS)
            }
        }
        return false
    }

    /** Fire-and-forget [prompt] in the store's own scope (callers that are about to go away, e.g. a notification trampoline). */
    fun launchPrompt(sessionId: String, text: String, ruleId: Long? = null) { scope.launch { prompt(sessionId, text, ruleId) } }

    /**
     * Re-sends after a failure (重试): retries the prompt, or asks to continue. The session shows
     * as running right away, so the button cannot fire twice while the engine restarts. The engine
     * is restarted only for an `engine` error on a live engine (it may be wedged) and only when no
     * other session is running; a lost engine (`engine_lost`) is already gone, and the prompt
     * starts a fresh one.
     */
    suspend fun retry(sessionId: String, error: TurnError) {
        if (flowOf(sessionId).value.running) return
        // The user asked for a new attempt: it may be continued automatically once again.
        autoContinued.remove(sessionId)
        mutate(sessionId) { it.copy(running = true, startingEngine = true, runStartedAt = System.currentTimeMillis()) }
        val othersRunning = states.values.any { it.value.running && it.value.sessionId != sessionId }
        if (error.kind == "engine" && engine.state.value == EngineState.Ready && !othersRunning) {
            stopping = true
            try { engine.stop() } finally { stopping = false }
            // The user tapped Stop while the engine restarted.
            if (!flowOf(sessionId).value.running) return
        }
        prompt(sessionId, error.retryText ?: context.getString(R.string.retry_continue_prompt))
    }

    /**
     * 继续 on a turn's end card (work remains: the model stopped with open todos, the continuation
     * cap, a budget, the output cap). Logs a [USER_CONTINUE] notice, so the continuation folds into
     * the ended turn (one task), then sends the app's continuation prompt, which tells the model not
     * to repeat what already took effect.
     */
    /** 模型安排的"稍后继续"：sessionId → 到期时间（毫秒）。 */
    private val scheduledContinue = kotlinx.coroutines.flow.MutableStateFlow<Map<String, Long>>(emptyMap())
    private val scheduledJobs = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Job>()

    /** 模型安排稍后继续：delayMs 后自动给该会话发继续提示。 */
    fun scheduleContinue(sessionId: String, delayMs: Long) {
        cancelContinue(sessionId)
        val at = System.currentTimeMillis() + delayMs.coerceIn(1_000, 7L * 24 * 3600 * 1000)
        scheduledContinue.value = scheduledContinue.value + (sessionId to at)
        scheduledJobs[sessionId] = scope.launch {
            kotlinx.coroutines.delay(delayMs.coerceIn(1_000, 7L * 24 * 3600 * 1000))
            scheduledContinue.value = scheduledContinue.value - sessionId
            scheduledJobs.remove(sessionId)
            runCatching { continueTask(sessionId) }
        }
    }

    fun cancelContinue(sessionId: String) {
        scheduledJobs.remove(sessionId)?.cancel()
        if (scheduledContinue.value.containsKey(sessionId)) scheduledContinue.value = scheduledContinue.value - sessionId
    }

    /** 当前会话的"稍后继续"到期时间（给 UI 显示倒计时）。 */
    fun continueAt(sessionId: String): Long? = scheduledContinue.value[sessionId]

    suspend fun continueTask(sessionId: String) {
        if (flowOf(sessionId).value.running) return
        autoContinued.remove(sessionId)
        appendLocal(sessionId, "app/notice", buildJsonObject { put("kind", USER_CONTINUE); put("text", context.getString(R.string.user_continue_notice)) })
        prompt(sessionId, CONTINUE_TASK, ruleIdOfSession(sessionId))
    }

    private suspend fun fail(sessionId: String, kind: String, message: String, code: String?, retryText: String?) {
        dao.setRunning(sessionId, false)
        appendLocal(sessionId, "app/error", buildJsonObject {
            put("kind", kind); put("message", message)
            code?.let { put("code", it) }
            retryText?.let { put("retryText", it) }
        })
        mutate(sessionId) { it.idle() }
        if (!hasRunning()) engine.scheduleIdleShutdown()
    }

    private suspend fun appendLocal(sessionId: String, type: String, data: JsonObject) {
        flowOf(sessionId)
        if (type == "app/error") {
            // One prompt attempt reports one error: the prompt's own failure and the engine-loss
            // callback can both describe the same crash. A retry is a new attempt and shows again.
            val attempt = attempts[sessionId] ?: 0
            if (errorReported.put(sessionId, attempt) == attempt) return
        }
        val e = LoggedEvent(localSeq.decrementAndGet(), type, System.currentTimeMillis(), data)
        if (dao.get(sessionId) != null) dao.insertEvent(EventEntity(sessionId, e.seq, type, data.toString(), e.time))
        mutate(sessionId) { s -> if (s.events.any { it.seq == e.seq }) s else s.copy(events = s.events + e) }
    }

    /** Set while this store stops the engine itself; the resulting channel close is not a crash. */
    @Volatile private var stopping = false

    /** Stops every run (whole engine; used by 重启引擎 / 诊断). */
    suspend fun stop() = stopEngine()

    /**
     * 只停**这一个**会话的回答。以前一律走 engine.stop()，会把别的会话正在跑的回答一起杀掉。
     * 现在优先调引擎的 android/session/stop（agent.cancel）；扩展不可用时才退回全局停止。
     */
    suspend fun stop(sessionId: String) {
        val sdk = engine.sdkIfReady()
        val cancelled = sdk != null && runCatching {
            sdk.request("android/session/stop", buildJsonObject { put("sessionId", sessionId) })
            true
        }.getOrDefault(false)
        if (cancelled) {
            dao.setRunning(sessionId, false)
            autoContinued.remove(sessionId)
            appendLocal(sessionId, "app/stopped", JsonObject(emptyMap()))
            mutate(sessionId) { it.idle() }
        } else {
            stopEngine()
        }
    }

    /**
     * Restarts the engine (Doctor, an API key change). Same as [stop] for the runs it kills: they
     * end as stopped, with their cards and queues cleared; the next prompt starts the new engine.
     * Every caller that kills the engine must come through here (or [stop]), never
     * EngineManager.stop() directly: a deliberate exit sends no `session.status` for the aborted turns.
     */
    suspend fun restartEngine() = stopEngine()

    private suspend fun stopEngine() {
        val running = states.values.map { it.value }.filter { it.running }.map { it.sessionId }.toSet()
        stopping = true
        try { engine.stop() } finally { stopping = false }
        cancelPending()
        running.forEach { id ->
            dao.setRunning(id, false)
            autoContinued.remove(id)
            appendLocal(id, "app/stopped", JsonObject(emptyMap()))
            mutate(id) { it.idle() }
        }
    }

    /**
     * The engine generation ended: answer every pending card (their handler coroutines were
     * cancelled by the teardown already, see EngineCalls) and clear what any session still shows.
     */
    private suspend fun cancelPending() {
        approvals.values.forEach { it.complete(ApprovalOutcome.Reject) }
        questions.values.forEach { it.completeExceptionally(JsonRpcException(-32000, "cancelled")) }
        permissions.values.forEach { it.complete(false) }
        takeovers.values.forEach { it.complete(TakeoverAnswer.Abort) }
        states.values.filter { it.value.hasPendingRequest || it.value.waitingForUnlock }.forEach { f ->
            mutate(f.value.sessionId) { it.withoutAnyPending().copy(waitingForUnlock = false) }
        }
    }

    // ---- session management ----------------------------------------------------------------------

    /** 导入会话的标题锁定：导入时按目录名命名，引擎自动生成的标题不能覆盖（用户手动改名会解除）。 */
    private fun titleLockPrefs() = context.getSharedPreferences("imported_titles", Context.MODE_PRIVATE)

    private fun lockImportedTitle(id: String, title: String) {
        titleLockPrefs().edit().putString(id, title).apply()
    }

    private fun lockedTitle(id: String): String? = titleLockPrefs().getString(id, null)

    /** The DSH 修改 conversation is title-locked: renames are ignored. */
    suspend fun rename(sessionId: String, title: String) {
        if (sessionId == io.github.jackwener.dsh.core.model.SessionModes.DSH_MODIFY_ID) return
        // 用户手动改名 → 解除导入锁，之后再跟引擎标题走
        titleLockPrefs().edit().remove(sessionId).apply()
        dao.setTitle(sessionId, title); mutate(sessionId) { it.copy(title = title) }
    }
    /** Creates the fixed DSH 修改 conversation row on first use (title-locked, full access, its own mode). */
    suspend fun ensureDshModify() {
        val id = io.github.jackwener.dsh.core.model.SessionModes.DSH_MODIFY_ID
        if (dao.get(id) != null) return
        val now = System.currentTimeMillis()
        dao.upsert(SessionEntity(id, title = "DSH构建", createdAt = now, updatedAt = now,
            modeId = id, preset = io.github.jackwener.dsh.core.model.PermissionPreset.Full.id))
    }

    /** Text of a content-blocks array (text blocks only). */
    private fun blocksText(el: kotlinx.serialization.json.JsonElement?): String =
        (el as? JsonArray)?.mapNotNull { (it as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull }?.joinToString("\n") ?: ""

    /**
     * 构建页: exports the conversation as Markdown into Download/DSH-Android/, returns the path.
     * [privacy]: the sensitive strings the user ticked in the export dialog; they are listed at the top
     * of the file so a person or the model can see what was confirmed.
     */
    suspend fun exportSessionMarkdown(sessionId: String, privacy: List<String> = emptyList()): String = withContext(Dispatchers.IO) {
        val title = dao.get(sessionId)?.title?.takeIf { it.isNotBlank() } ?: "对话"
        val sb = StringBuilder("# ").append(title).append("\n\n")
        if (privacy.isNotEmpty()) {
            sb.append("## 🔐 隐私信息（导出时已确认）\n\n")
            for (p in privacy) sb.append("- `").append(p).append("`\n")
            sb.append("\n")
        }
        val raw = StringBuilder()
        for (e in dao.events(sessionId)) {
            raw.append("{\"type\":\"").append(e.type).append("\",\"json\":").append(e.json).append("}\n")
            val o = runCatching { Json.parseToJsonElement(e.json).jsonObject }.getOrNull() ?: continue
            when (e.type) {
                "user/message" -> {
                    val t = blocksText(o["content"])
                    if (t.isNotBlank()) sb.append("\n## 👤 用户\n\n").append(t).append("\n")
                }
                "assistant/message" -> {
                    val t = blocksText((o["message"] as? JsonObject)?.get("content"))
                    if (t.isNotBlank()) sb.append("\n## 🤖 助手\n\n").append(t).append("\n")
                }
                else -> {
                    // 思考、工具调用与工具结果也写进导出；完整内容另有同名 .json
                    val body = e.json
                    sb.append("\n## ⚙️ ").append(e.type).append("\n\n```json\n")
                        .append(if (body.length > 20000) body.take(20000) + "\n…（已截断，完整内容见同名 .json）" else body)
                        .append("\n```\n")
                }
            }
        }
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "DSH-Android").apply { mkdirs() }
        // File name = conversation title + timestamp, e.g. "DSH构建-20261110-1045.md".
        val safe = title.replace(Regex("[\\\\/:*?\"<>|\\r\\n\\t]+"), "_").replace(Regex("\\s+"), " ").trim().take(40).ifBlank { "对话" }
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US).format(java.util.Date())
        val file = File(dir, safe + "-" + stamp + ".md")
        file.writeText(sb.toString())
        File(dir, safe + "-" + stamp + ".json").writeText(raw.toString())
        file.path
    }

    /** Sensitive strings in this conversation (cookies, API keys, tokens…), for the export dialog. */
    suspend fun scanPrivacy(sessionId: String): List<String> = withContext(Dispatchers.IO) {
        val text = StringBuilder()
        for (e in dao.events(sessionId)) text.append(e.json).append('\n')
        PrivacyScan.find(text.toString(), 60)
    }

    /**
     * 构建页: imports a Markdown transcript (## 👤 / ## 🤖 sections) into the CURRENT conversation (its
     * messages are appended to the log). Only the last [IMPORT_MAX_MESSAGES] messages are kept — an old
     * transcript is mostly noise for the model — and the trimmed copy goes to shared storage
     * (Download/DSH-Android/imports), because file_read refuses the app-private folder.
     * Returns the number of messages imported (0 = failure) and the path of that copy.
     */
    suspend fun importMarkdown(uri: Uri, sessionId: String): Pair<Int, String> = withContext(Dispatchers.IO) {
        val text = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: return@withContext 0 to ""
        if (text.isBlank()) return@withContext 0 to ""
        // Parse first, so what the model is asked to read is exactly the trimmed transcript.
        val parsed = ArrayList<Pair<String, String>>()
        var role: String? = null
        val buf = StringBuilder()
        fun flushLine() {
            val t = buf.toString().trim()
            buf.clear()
            val r = role ?: return
            role = null
            if (t.isNotEmpty()) parsed.add(r to t)
        }
        text.lines().forEach { line ->
            val lt = line.trimStart()
            when {
                // 兼容 ## / ### / #### 层级（第三方脚本导出的 transcript.md 常用 ###）
                lt.startsWith("#") && lt.contains("👤") -> { flushLine(); role = "用户" }
                lt.startsWith("#") && lt.contains("🤖") -> { flushLine(); role = "助手" }
                lt.startsWith("####") && lt.contains("🔧") -> { flushLine(); role = null }
                lt.startsWith("##") && lt.contains("⚙️") -> { flushLine(); role = null }
                lt.startsWith("<details") -> { flushLine(); role = null }
                lt.startsWith("# ") -> {}
                else -> if (role != null) buf.append(line).append('\n')
            }
        }
        flushLine()
        if (parsed.isEmpty()) return@withContext 0 to ""
        val kept = if (parsed.size > IMPORT_MAX_MESSAGES) parsed.subList(parsed.size - IMPORT_MAX_MESSAGES, parsed.size) else parsed
        val sb = StringBuilder("# 导入的对话（最近 ").append(kept.size).append(" 条消息）\n")
        for ((r, t) in kept) {
            sb.append(if (r == "用户") "\n## 👤 用户\n\n" else "\n## 🤖 助手\n\n").append(t).append("\n")
        }
        // Shared storage so file_read can open it (the app-private folder is refused by that tool).
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "DSH-Android/imports").apply { mkdirs() }
        val copy = File(dir, "imported-chat-" + System.currentTimeMillis() + ".md")
        copy.writeText(sb.toString())
        val id = sessionId
        val now = System.currentTimeMillis()
        var seq = dao.events(id).maxOfOrNull { it.seq }?.plus(1) ?: 0L
        var count = 0
        var turn = 1
        for ((r, t) in kept) {
            val isUser = r == "用户"
            val type = if (isUser) "user/message" else "assistant/message"
            dao.insertEvent(EventEntity(id, seq++, "turn/start", buildJsonObject { put("turn", turn) }.toString(), now))
            val body = buildJsonObject {
                if (isUser) {
                    put("content", buildJsonArray { addJsonObject { put("type", "text"); put("text", t) } })
                    put("source", buildJsonObject { put("kind", "user") })
                    put("role", "user")
                } else {
                    put("turn", turn); put("step", 1)
                    putJsonObject("message") {
                        put("role", "assistant")
                        put("content", buildJsonArray { addJsonObject { put("type", "text"); put("text", t) } })
                    }
                }
            }
            dao.insertEvent(EventEntity(id, seq++, type, body.toString(), now))
            dao.insertEvent(EventEntity(id, seq++, "turn/end", buildJsonObject { put("turn", turn); putJsonObject("reason") { put("kind", "done") } }.toString(), now))
            turn++
            count++
        }
        count to copy.path
    }


    /** One search hit: a conversation with the message snippets that contain the query. */
    data class SessionSearchHit(val sessionId: String, val title: String, val snippets: List<SearchSnippet>) {
        /** 一条命中：来自用户（左侧）还是模型（右侧）。 */
        class SearchSnippet(val text: String, val fromModel: Boolean)
    }

    /** 搜索结果的一条命中：来自用户还是模型（用于左右分列显示）。 */
    class SearchSnippet(val text: String, val fromModel: Boolean)

    /** Searches message text of every conversation (titles and snippets), newest first. */
    suspend fun searchSessions(q: String, limit: Int = 200): List<SessionSearchHit> = withContext(Dispatchers.IO) {
        if (q.isBlank()) return@withContext emptyList()
        dao.searchEvents(q, limit).filter { it.sessionId != io.github.jackwener.dsh.core.model.SessionModes.DSH_MODIFY_ID }.groupBy { it.sessionId }.map { (sid, evs) ->
            val title = dao.get(sid)?.title?.takeIf { it.isNotBlank() } ?: sid
            SessionSearchHit(sid, title, evs.take(6).map { SessionSearchHit.SearchSnippet(snippetOf(it.json, q), fromModel = it.type == "assistant/message" || it.type.startsWith("tool/")) })
        }
    }

    private fun snippetOf(json: String, q: String): String {
        val at = json.indexOf(q, ignoreCase = true).let { if (it < 0) 0 else it }
        val start = (at - 80).coerceAtLeast(0)
        val end = (at + q.length + 80).coerceAtMost(json.length)
        return "…" + json.substring(start, end).replace("\n", " ").replace("\"", "\"").replace("\"", "").trim() + "…"
    }

    /**
     * 会话导出目录：优先 `Download/DSH-chiheiheideya/sessions-export/`（用户好找），
     * 但 Android 11+ 下写入 Download 可能 EACCES（目录被别的应用/旧构建占用），
     * 所以先试写一次；不行就退回 App 专属目录 `/sdcard/Android/data/com.dsh.chiheiheideya/files/`（必定可写）。
     */
    private fun sessionsExportDir(): File {
        // 每次导出写**新目录**（带时间戳）：老目录里可能残留上次的文件，覆盖删除在部分 ROM 上
        // 会报 EACCES（vivo/sdcardfs），换新目录就能稳定写入。
        val base = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "DSH-导出")
        base.mkdirs()
        val stamp = java.text.SimpleDateFormat("MMdd-HHmm", java.util.Locale.US).format(java.util.Date())
        return File(base, "sessions-export-$stamp").apply { mkdirs() }
    }

    /** 导入/导出暂存目录（App 私有）：引擎侧转换后由 [importSessionsFromStaging] 落库。 */
    private fun sessionImportStaging(): File = File(context.filesDir, "dsh-home/android/import-sessions").apply { mkdirs() }

    private fun safeName(title: String?, id: String): String {
        val base = (title ?: "").trim().ifEmpty { id }
        return base.replace(Regex("""[\\/:*?"<>|]"""), "_").take(60).ifEmpty { id }
    }

    /**
     * 导出全部会话到 Download/DSH-Android/sessions-export/<会话名>/{session.json,events.jsonl}。
     *
     * 逐会话、逐页（500 条）写出：整库一次性序列化会吃掉几十 MB 内存并闪退（旧实现就是这么崩的）。
     * 这个目录同时就是「导入数据（文件夹）」认的「按会话分目录」结构，可以直接拿去别的版本导入。
     */
    suspend fun exportSessions(only: Set<String>? = null): String = withContext(Dispatchers.IO) {
        // 绝不把异常漏出协程：viewModelScope 里的未捕获异常会直接让 App 崩掉（旧版「导出/导入会话」闪退）。
        try {
            exportSessionsInner(only)
        } catch (e: Throwable) {
            android.util.Log.w(TAG, "export sessions failed", e)
            transferError.value = "导出失败：" + (e.message ?: e.javaClass.simpleName)
            "导出失败：" + (e.message ?: e.javaClass.simpleName)
        }
    }

    private suspend fun exportSessionsInner(only: Set<String>? = null): String = withContext(Dispatchers.IO) {
        val root = sessionsExportDir()
        root.listFiles()?.forEach { runCatching { it.deleteRecursively() } }
        root.mkdirs()
        var exported = 0
        for (row in dao.allSessions().filter { only == null || it.id in only }) {
            val dir = File(root, safeName(row.title, row.id)).apply { mkdirs() }
            File(dir, "session.json").writeText(buildJsonObject {
                put("id", row.id); put("title", row.title)
                put("createdAt", row.createdAt); put("updatedAt", row.updatedAt)
                row.ruleId?.let { put("ruleId", it) }; row.parentId?.let { put("parentId", it) }
                put("pinned", if (row.pinned) 1 else 0); put("archived", if (row.archived) 1 else 0)
                put("unread", if (row.unread) 1 else 0); put("muted", if (row.muted) 1 else 0)
                row.preset?.let { put("preset", it) }; row.modeId?.let { put("modeId", it) }
                put("modelProvider", row.modelProvider ?: ""); put("modelId", row.modelId ?: ""); put("modelEffort", row.modelEffort ?: "")
            }.toString())
            java.io.BufferedWriter(java.io.OutputStreamWriter(File(dir, "events.jsonl").outputStream(), Charsets.UTF_8)).use { w ->
                var after = Long.MIN_VALUE
                while (true) {
                    val page = dao.eventsAfter(row.id, after, 500)
                    if (page.isEmpty()) break
                    for (e in page) {
                        w.write(buildJsonObject {
                            put("seq", e.seq); put("time", e.time); put("type", e.type)
                            put("data", RpcJson.parseToJsonElement(e.json.ifBlank { "{}" }))
                        }.toString())
                        w.newLine()
                    }
                    after = page.last().seq
                }
            }
            exported++
        }
        if (exported == 0) error("没有可导出的会话")
        root.absolutePath
    }

    /**
     * 导入 [sessionsExportDir] 里的会话：把目录交给引擎侧转换（结构修复 + seq 重编号）后落库。
     * 返回会话数（-1 = 没有导出目录）。
     */
    suspend fun importSessions(): Int = withContext(Dispatchers.IO) {
        try {
            importSessionsInner()
        } catch (e: Throwable) {
            android.util.Log.w(TAG, "import sessions failed", e)
            -2
        }
    }

    private suspend fun importSessionsInner(): Int = withContext(Dispatchers.IO) {
        val src = sessionsExportDir()
        if (!src.isDirectory) return@withContext -1
        val dirs = src.listFiles()?.filter { it.isDirectory && File(it, "events.jsonl").isFile }.orEmpty()
        if (dirs.isEmpty()) return@withContext -1
        val staging = sessionImportStaging()
        for (d in dirs) {
            val target = File(staging, d.name)
            if (target.exists()) runCatching { target.deleteRecursively() }
            d.copyRecursively(target, overwrite = true)
        }
        importSessionsFromStaging()
        dirs.size
    }

    suspend fun setPinned(sessionId: String, pinned: Boolean) = dao.setPinned(sessionId, pinned)
    suspend fun setArchived(sessionId: String, archived: Boolean) = dao.setArchived(sessionId, archived)
    /** 免打扰: no notification when its turns finish (cards that wait for the user still notify, see SessionNotices). */
    suspend fun setMuted(sessionId: String, muted: Boolean) {
        dao.setMuted(sessionId, muted)
        if (muted) Notifications.cancelSession(context, sessionId)
    }
    suspend fun setPreset(sessionId: String, preset: PermissionPreset) {
        // Preset changes are rare and user-initiated; the stack pins down any other caller.
        android.util.Log.i(TAG, "session $sessionId preset -> ${preset.id}", Throwable("setPreset caller"))
        if (dao.get(sessionId) != null) dao.setPreset(sessionId, preset.id)
        mutate(sessionId) { it.copy(preset = preset) }
        engine.sdkIfReady()?.let { sendPreset(it, sessionId, preset) }
    }

    private suspend fun sendPreset(sdk: JsonRpcPeer, sessionId: String, preset: PermissionPreset) {
        runCatching { sdk.request("android/session/permission", buildJsonObject { put("sessionId", sessionId); put("preset", preset.id) }) }
            .onFailure { android.util.Log.w(TAG, "android/session/permission failed", it) }
    }

    /**
     * Picks the session mode of a conversation that has not started yet (see [SessionLive.modeChangeable]);
     * also applies the mode's permission preset (the settings default when it has none). The user can
     * still change the permission afterwards. Returns false when the conversation is locked.
     */
    suspend fun setMode(sessionId: String, modeId: String): Boolean {
        val live = flowOf(sessionId).value
        if (!live.modeChangeable) return false
        val st = settings.current()
        val mode = st.mode(modeId)
        android.util.Log.i(TAG, "session $sessionId mode -> ${mode.id}")
        mutate(sessionId) { it.copy(modeId = mode.id.takeUnless { mode.isDefault }) }
        setPreset(sessionId, mode.presetOrNull ?: st.defaultPreset)
        return true
    }

    /**
     * Whether the conversation's mode offers device tools of [group] (CapabilityHub's backstop; the
     * engine already hides them). Rule steps without a session and unknown sessions are not limited.
     */
    suspend fun modeAllowsGroup(sessionId: String, group: io.github.jackwener.dsh.core.model.ToolGroup): Boolean {
        if (sessionId.isEmpty()) return true
        val modeId = flowOf(sessionId).value.modeId ?: return true
        return settings.current().mode(modeId).allowsGroup(group)
    }

    private suspend fun sendMode(sdk: JsonRpcPeer, sessionId: String, modeId: String?) {
        val mode = settings.current().mode(modeId)
        runCatching {
            sdk.request("android/session/mode", buildJsonObject {
                put("sessionId", sessionId)
                put("mode", mode.payload(io.github.jackwener.dsh.core.model.modeDisplayName(context, mode)))
            })
        }.onFailure { android.util.Log.w(TAG, "android/session/mode failed", it) }
    }

    /**
     * The model [sessionId] runs its next prompt on (#53): its own, or the default. A model of its own that
     * is no longer available (provider removed or disabled, model dropped) is replaced by the default, which
     * the composer announced (ResolvedModel.fellBack).
     */
    private suspend fun runModel(sessionId: String): SessionModel {
        val r = SessionModels.resolve(flowOf(sessionId).value.model, settings.current())
        if (r.fellBack) {
            android.util.Log.i(TAG, "session $sessionId: its model is gone; using the default ${r.selection}")
            setModel(sessionId, r.selection)
        }
        return r.selection
    }

    /**
     * The composer changed the conversation's model (#53). A new conversation keeps it until its row is
     * written; a running one gets it at once: the engine routes the turn's next model request with it.
     */
    suspend fun setModel(sessionId: String, m: SessionModel) {
        android.util.Log.i(TAG, "session $sessionId model -> $m")
        if (dao.get(sessionId) != null) dao.setModel(sessionId, m.provider, m.model, m.effort)
        mutate(sessionId) { it.copy(model = m) }
        val live = flowOf(sessionId).value
        val sdk = engine.sdkIfReady()
        if (sdk != null && live.running && !live.startingEngine && resumedIn[sessionId] == engine.generation &&
            SessionModels.available(m, settings.current())) {
            runCatching { sendModel(sdk, sessionId, engine.sessionRoute(m)) }.onFailure { android.util.Log.w(TAG, "model switch of running $sessionId refused", it) }
        }
    }

    /**
     * The conversation's model route (`android/session/model`, ENGINE-CONTRACT §2), before each prompt and
     * when it changes during a run. A refused route fails the prompt ([SessionModelRefused]); an engine
     * without the method keeps the default route.
     */
    private suspend fun sendModel(sdk: JsonRpcPeer, sessionId: String, route: io.github.jackwener.dsh.core.engine.EngineRoute) {
        try {
            sdk.request("android/session/model", buildJsonObject {
                put("sessionId", sessionId)
                put("provider", route.provider)
                put("model", route.model)
                if (route.effort.isNotEmpty()) put("reasoningEffort", route.effort)
            })
        } catch (e: JsonRpcException) {
            if (e.message?.contains("unknown DeepSeek Harness SDK runtime method") == true) {
                android.util.Log.w(TAG, "android/session/model unsupported by this engine: ${e.message}")
                return
            }
            val label = settings.current().providers.firstOrNull { it.id == route.provider }?.name?.let { "$it / ${route.model}" } ?: route.model
            throw SessionModelRefused(label, e.message ?: "", e)
        }
    }

    /** 收进回收站：只是隐藏（数据/日志都留着），可恢复或彻底删除。 */
    fun moveToRecycleBin(sessionId: String) {
        if (sessionId == io.github.jackwener.dsh.core.model.SessionModes.DSH_MODIFY_ID) return
        RecycleBin.add(context, sessionId)
        recycled.value = recycled.value + sessionId
        deletedIds += sessionId
        scope.launch { _deleted.emit(sessionId) }
    }

    /** 从回收站恢复。 */
    fun restoreFromRecycleBin(sessionId: String) {
        RecycleBin.remove(context, sessionId)
        recycled.value = recycled.value - sessionId
        deletedIds -= sessionId
    }

    /** 回收站里彻底删除（真删，不可恢复）。 */
    suspend fun purgeFromRecycleBin(sessionId: String) {
        RecycleBin.remove(context, sessionId)
        recycled.value = recycled.value - sessionId
        delete(sessionId)
        // 引擎日志也删掉：否则引擎/导入仍能把已彻底删除的会话恢复出来
        runCatching {
            File(context.filesDir, "dsh-home/sessions").listFiles()?.forEach { project ->
                project.listFiles()?.firstOrNull { it.name == sessionId }?.deleteRecursively()
            }
        }
    }

    /** 回收站列表（会话 + 删除时间，新的在前）。 */
    suspend fun recycleItems(): List<Pair<SessionEntity, Long>> {
        val rec = RecycleBin.entries(context)
        return rec.entries.sortedByDescending { it.value }.mapNotNull { (id, t) ->
            dao.get(id)?.let { it to t }
        }
    }

    suspend fun delete(sessionId: String) {
        // The DSH 修改 conversation cannot be deleted.
        if (sessionId == io.github.jackwener.dsh.core.model.SessionModes.DSH_MODIFY_ID) return
        dao.children(sessionId).forEach { dao.delete(it.id); dao.deleteEvents(it.id) }
        dao.delete(sessionId); dao.deleteEvents(sessionId); states.remove(sessionId)
        ShotStore.deleteSession(context, sessionId)
        _status.update { it - sessionId }
        // The engine keeps the session's log: its id must not come back as a new conversation (#57).
        deletedIds += sessionId
        resumedIn.remove(sessionId); logSeqs.forget(sessionId)
        PanelSession.forget(context, sessionId)
        _deleted.emit(sessionId)
    }

    // ---- SDK callbacks ---------------------------------------------------------------------------

    /** Maps a dsh event seq to its log seq (see [LogSeqs]); the log's newest seq is read only when a generation starts. */
    private suspend fun logSeq(sessionId: String, gen: Int, seq: Long): Long =
        logSeqs.mapped(sessionId, gen, seq) ?: logSeqs.start(sessionId, gen, seq, flowOf(sessionId).value.events.maxOfOrNull { it.seq } ?: -1L).also { mapped ->
            if (mapped != seq) android.util.Log.i(TAG, "session $sessionId gen $gen: engine seq $seq was already logged; logging from $mapped")
        }

    suspend fun onNotification(method: String, params: JsonObject, gen: Int) {
        if (method.startsWith("android.ext.")) { extensions.get().onNotification(method, params); return }
        if (method == "subagent.started") {
            val parent = params.s("parentSessionId") ?: return
            val child = params.s("childSessionId") ?: return
            if (dao.get(child) == null) {
                val now = System.currentTimeMillis()
                dao.upsert(SessionEntity(child, "", now, now, ruleIdOfSession(parent), parentId = parent))
            }
            return
        }
        if (method == "user-question.cancelled") { params.s("requestId")?.let(::cancelQuestion); return }
        val sessionId = params.s("sessionId") ?: return
        when (method) {
            "session.event" -> {
                val event = params.o("event") ?: return
                val type = event.s("type") ?: return
                val seq = logSeq(sessionId, gen, event.l("seq") ?: return)
                val time = event.l("time") ?: System.currentTimeMillis()
                if (type in UNLOGGED) return
                val op = event["surfaceOp"]
                val data = slim(type, event.o("data") ?: JsonObject(emptyMap())).let { d ->
                    // Keep a non-append surfaceOp (the pruner's `replace` of an old tool result): it is not a new result.
                    if (op == null || (op is JsonPrimitive && op.contentOrNull == "append")) d else JsonObject(d + (SURFACE_OP_KEY to op))
                }
                if (dao.get(sessionId) != null) dao.insertEvent(EventEntity(sessionId, seq, type, data.toString(), time))
                else noteBackgroundSession(sessionId)
                val logged = LoggedEvent(seq, type, time, data)
                mutate(sessionId) { s -> if (s.events.any { it.seq == seq }) s else s.copy(events = s.events + logged).withLogged(logged) }
                if (type == "session/title") data.s("title")?.let { t ->
                    // 导入的会话按导入时的名字显示：引擎后续生成的标题不覆盖（rename() 会解锁，用户改名照常生效）
                    val locked = lockedTitle(sessionId)
                    if (locked == null) rename(sessionId, t) else mutate(sessionId) { it.copy(title = locked) }
                }
                if (type == "assistant/message" || type == "assistant/attempt") recordUsage(data)
                // 兜底：turn 已经结束但没收到 session.status(idle)（代次过滤/丢包/网络等待卡住）时，
                // 会话会一直显示"运行中"，只能手动点停止。按 turn/end 复位。
                if (type == "turn/end" && flowOf(sessionId).value.running) {
                    dao.setRunning(sessionId, false)
                    mutate(sessionId) { it.copy(running = false, runStartedAt = null, waitingForNetwork = false, startingEngine = false) }
                    onTurnFinished(sessionId)
                }
            }
            "session.status" -> {
                // A torn-down generation's status (its tail drained after the loss) is not this run's.
                if (gen <= engine.retiredGeneration) return
                val running = params.s("status") == "running"
                // A repeated idle while the session waits for the network must not end (or re-arm) the wait.
                if (!running && flowOf(sessionId).value.waitingForNetwork) return
                dao.setRunning(sessionId, running)
                mutate(sessionId) { it.copy(running = running, startingEngine = false, runStartedAt = if (running) (it.runStartedAt ?: System.currentTimeMillis()) else null) }
                if (!running) onTurnFinished(sessionId)
            }
        }
    }

    @Volatile private var backgroundSeen = false

    /** A plugin's background session ran ([SessionVisibility]): 设置 → 扩展 may suggest 引擎常驻 (#52). Stored once. */
    private suspend fun noteBackgroundSession(sessionId: String) {
        if (backgroundSeen || ruleIdOfSession(sessionId) != null) return
        backgroundSeen = true
        if (!settings.current().pluginBackgroundSeen) runCatching { settings.setPluginBackgroundSeen() }
    }

    /**
     * Drops the bulky model stream from assistant events, keeping its first-token time and (for a
     * failed `assistant/attempt`, whose usage exists only in the stream) its last usage report.
     */
    private fun slim(type: String, data: JsonObject): JsonObject {
        if (type != "assistant/message" && type != "assistant/attempt") return data
        val stream = data["stream"] as? JsonArray ?: return data
        val first = stream.mapNotNull { (it as? JsonObject)?.l("time0") }.minOrNull()
        val usage = if (data["usage"] != null) null else stream.mapNotNull { r ->
            (r as? JsonObject)?.o("chunk")?.takeIf { it.s("type") == "usage" }?.o("usage")
        }.lastOrNull()
        return JsonObject(data.filterKeys { it != "stream" } +
            (if (first != null) mapOf("firstTokenTime" to JsonPrimitive(first)) else emptyMap()) +
            (if (usage != null) mapOf("usage" to usage) else emptyMap()))
    }

    suspend fun onServerRequest(method: String, params: JsonObject): JsonElement = when (method) {
        "approval/request" -> buildJsonObject { put("outcome", approve(params)) }
        "user-question/ask" -> ask(params)
        else -> throw JsonRpcException(-32601, "unsupported $method")
    }

    private suspend fun approve(p: JsonObject): String {
        // Subagent requests carry the child session plus rootSessionId; approvals belong to the root conversation.
        val sessionId = (p["rootSessionId"] ?: p["sessionId"])?.jsonPrimitive?.contentOrNull ?: return "rejected"
        val tool = p.s("toolName") ?: return "rejected"
        val ruleId = ruleIdOfSession(sessionId)
        if (ruleId != null) {
            // Unattended: never prompt; allow only what the rule's owner approved.
            val spec = rules.get(ruleId)?.let { RpcJson.decodeFromString(RuleSpec.serializer(), it.specJson) }
            return if (spec != null && tool in spec.allowedTools) "allowed-once" else "rejected"
        }
        val live = flowOf(sessionId).value
        val risk = capabilities.descriptor(tool)?.risk ?: Risk.write
        android.util.Log.i(TAG, "approval $tool (risk $risk) for $sessionId (from ${p.s("sessionId")}), preset ${live.preset.id}")
        when (live.preset) {
            PermissionPreset.ReadOnly -> return "rejected"
            // Full access asks only before messaging other people (SMS, notification replies).
            // Full access (完全权限): approve everything, including messages to other people.
            PermissionPreset.Full -> return "allowed-once"
            // Reading the phone's own data (location, notifications, …) never asks.
            PermissionPreset.Ask -> if (risk == Risk.sensitive || risk == Risk.read) return "allowed-once"
        }
        if (sessionGrants[sessionId]?.contains(tool) == true && risk != Risk.dangerous) return "allowed-once"
        val key = UUID.randomUUID().toString()
        val callId = p.s("callId")
        val args = callArguments(sessionId, p.s("sessionId"), callId)
        val deferred = CompletableDeferred<ApprovalOutcome>()
        approvals[key] = deferred
        val outcome = awaitCard(sessionId, PendingApproval(key, sessionId, tool, callId, p.s("reason"), args, risk, risk != Risk.dangerous), key, approvals, deferred) {
            if (!AppVisibility.isForeground) announceWaiting(sessionId, context.getString(R.string.notif_approval_title), context.getString(R.string.notif_approval_text, tool))
        }
        android.util.Log.i(TAG, "approval $tool answered $outcome; preset now ${flowOf(sessionId).value.preset.id}")
        return when (outcome) {
            ApprovalOutcome.AllowOnce -> "allowed-once"
            ApprovalOutcome.AllowSession -> { sessionGrants.getOrPut(sessionId) { ConcurrentHashMap.newKeySet() }.add(tool); "allowed-once" }
            ApprovalOutcome.Reject -> "rejected"
        }
    }

    /**
     * Shows [card] in [owner]'s composer slot (queued behind earlier cards of its kind) until
     * [deferred] is answered, or the request is cancelled because its engine generation ended. The
     * card always leaves the slot, even when the waiting coroutine is cancelled.
     */
    private suspend fun <T> awaitCard(owner: String, card: Any, key: String, registry: MutableMap<String, CompletableDeferred<T>>,
                                      deferred: CompletableDeferred<T>, announce: suspend () -> Unit): T {
        try {
            mutate(owner) { it.withPending(card) }
            announce()
            return deferred.await()
        } finally {
            registry.remove(key)
            withContext(NonCancellable) { mutate(owner) { it.withoutPending(key) } }
        }
    }

    private suspend fun callArguments(root: String, own: String?, callId: String?): String? {
        callId ?: return null
        for (id in listOfNotNull(own, root).distinct()) {
            flowOf(id).value.events.lastOrNull { it.type == "tool/call" && it.data.s("callId") == callId }?.let { return it.data.s("arguments") }
        }
        return null
    }

    fun answerApproval(requestKey: String, outcome: ApprovalOutcome) { approvals[requestKey]?.complete(outcome) }

    private suspend fun ask(p: JsonObject): JsonElement {
        val sessionId = p.s("sessionId") ?: throw JsonRpcException(-32602, "no session")
        // A subagent's own id has no rule prefix; the conversation it belongs to (its root) decides.
        val owner = rootOf(sessionId)
        if (ruleIdOfSession(owner) != null) throw JsonRpcException(-32000, "PROVIDER_ERROR: unattended session cannot ask the user")
        val key = p.s("requestId") ?: UUID.randomUUID().toString()
        val qs = p.a("questions")?.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            PendingQuestion.Question(
                id = o.s("id") ?: return@mapNotNull null,
                header = o.s("header"),
                text = o.s("question") ?: o.s("text") ?: "",
                detail = o.s("detail"),
                options = o.a("options")?.mapNotNull { opt ->
                    when (opt) {
                        is JsonObject -> opt.s("label")?.let { PendingQuestion.Option(it, opt.s("description")) }
                        is JsonPrimitive -> PendingQuestion.Option(opt.content, null)
                        else -> null
                    }
                } ?: emptyList(),
                multi = o.b("multiSelect") == true,
            )
        } ?: emptyList()
        val deferred = CompletableDeferred<JsonElement>()
        questions[key] = deferred
        return awaitCard(owner, PendingQuestion(key, owner, qs), key, questions, deferred) {
            if (!AppVisibility.isForeground) announceWaiting(owner, context.getString(R.string.notif_question_title), qs.firstOrNull()?.text)
        }
    }

    private suspend fun rootOf(sessionId: String): String {
        var id = sessionId
        repeat(8) { id = dao.get(id)?.parentId ?: return id }
        return id
    }

    /** Called when the runtime cancels a pending question (`user-question.cancelled`). */
    fun cancelQuestion(requestKey: String) { questions[requestKey]?.completeExceptionally(JsonRpcException(-32000, "cancelled")) }

    /** answers: questionId -> selected labels plus an optional custom text. */
    fun answerQuestion(requestKey: String, answers: Map<String, Pair<List<String>, String?>>) {
        questions[requestKey]?.complete(buildJsonObject {
            putJsonArray("answers") {
                answers.forEach { (id, a) -> addJsonObject {
                    put("id", id)
                    put("selected", buildJsonArray { a.first.forEach { add(it) } })
                    a.second?.takeIf { it.isNotBlank() }?.let { put("custom", it) }
                } }
            }
        })
    }

    /**
     * A device tool needs an Android permission that is not granted. Shows the permission card in
     * the composer slot and suspends until the user grants (true, the call is retried) or declines.
     */
    suspend fun requestPermission(sessionId: String, toolName: String, what: String): Boolean {
        val owner = rootOf(sessionId)
        val key = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<Boolean>()
        permissions[key] = deferred
        return awaitCard(owner, PendingPermission(key, owner, toolName, permissionIdFor(what), what), key, permissions, deferred) {
            if (!AppVisibility.isForeground) announceWaiting(owner, context.getString(R.string.perm_card_strip), what)
        }
    }

    fun answerPermission(requestKey: String, granted: Boolean) { permissions[requestKey]?.complete(granted) }

    /**
     * A step only the user can do (hand_to_user, a protected page): the 我来处理 / 跳过 card. On 我来处理
     * [handOver] puts the app on the user's screen (false: it already is there) and the card turns into
     * 处理好了 / 我自己做完了 / 不做了. Returns the final answer; [TakeoverAnswer.Abort] also when the
     * request is cancelled with its engine generation.
     */
    suspend fun requestTakeover(sessionId: String, toolName: String, reason: String, kind: String, handOver: suspend () -> Boolean): TakeoverAnswer {
        val owner = rootOf(sessionId)
        val key = UUID.randomUUID().toString()
        var card = PendingTakeover(key, owner, toolName, reason, kind)
        try {
            var deferred = CompletableDeferred<TakeoverAnswer>().also { takeovers[key] = it }
            mutate(owner) { it.withPending(card) }
            announceWaiting(owner, context.getString(R.string.takeover_title), reason, Notifications.ID_SESSION_TAKEOVER)
            val first = deferred.await()
            if (first != TakeoverAnswer.Start) return first
            // Taps while the app moves still reach the first, answered card and are dropped.
            val moved = handOver()
            deferred = CompletableDeferred<TakeoverAnswer>().also { takeovers[key] = it }
            card = card.copy(stage = PendingTakeover.Stage.HandedOver, moved = moved)
            mutate(owner) { it.withTakeover(card) }
            return deferred.await()
        } finally {
            takeovers.remove(key)
            withContext(NonCancellable) {
                runCatching { Notifications.cancelSession(context, owner, Notifications.ID_SESSION_TAKEOVER) }
                mutate(owner) { it.withoutPending(key) }
            }
        }
    }

    fun answerTakeover(requestKey: String, answer: TakeoverAnswer) { takeovers[requestKey]?.complete(answer) }

    /**
     * A card of [sessionId]'s conversation waits for the user: its notification in slot [id] (SessionNotices:
     * only for the user's own sessions, muted or not). Also the unlock wait of a device call (CapabilityHub).
     */
    suspend fun announceWaiting(sessionId: String, headline: String, detail: String?, id: Int = Notifications.ID_SESSION) {
        val owner = rootOf(sessionId)
        SessionNotices.waiting(context, owner, dao.get(owner), flowOf(owner).value.title, headline, detail, id)
    }

    /** The wait announced in slot [id] is over. */
    suspend fun clearWaiting(sessionId: String, id: Int) = Notifications.cancelSession(context, rootOf(sessionId), id)

    /** Engine refused a step because a token/cost budget is exhausted. */
    suspend fun onBudgetExceeded(p: JsonObject) {
        val sessionId = p.s("sessionId") ?: return
        appendLocal(rootOf(sessionId), "app/notice", buildJsonObject {
            put("text", context.getString(R.string.budget_exceeded, p.s("kind") ?: "", p.s("used") ?: "", p.s("limit") ?: ""))
        })
    }

    /** A device call of [sessionId] waits for the phone to be unlocked. Ignored for a session that is no longer running. */
    suspend fun setWaitingForUnlock(sessionId: String, waiting: Boolean) = withContext(NonCancellable) {
        mutate(rootOf(sessionId)) { if (waiting && !it.running) it else it.copy(waitingForUnlock = waiting) }
    }

    private suspend fun onTurnFinished(sessionId: String) {
        if (waitForNetwork(sessionId)) return
        val live = flowOf(sessionId).value
        if (live.queue.isNotEmpty()) {
            val next = live.queue.first()
            mutate(sessionId) { it.copy(queue = it.queue.drop(1)) }
            scope.launch { prompt(sessionId, next.text) }
            return
        }
        if (states.values.none { it.value.running }) engine.scheduleIdleShutdown()
        // Only the user's own conversations (#43): a plugin's background session has no row, a subagent has a parent.
        val row = dao.get(sessionId) ?: return
        if (!SessionVisibility.userFacing(sessionId, row)) return
        if (!isViewed(sessionId) || !AppVisibility.isForeground) dao.setUnread(sessionId, true)
        if (!AppVisibility.isForeground) {
            val last = Projector.conversation(live.events, running = false).turns.lastOrNull()
            SessionNotices.turnFinished(context, sessionId, row, live.title, last)
        }
    }

    /**
     * The turn just ended failed with a network-type model error ([NETWORK_CODES], already retried
     * for ~25 s by dsh's llm-retry) while the phone has no validated internet, e.g. the agent itself
     * turned Wi‑Fi off. Instead of a final failure the session stays running, waiting (no wake lock)
     * for the network, and then gets one continuation prompt. One automatic continuation per turn
     * (shared with [onEngineLost], see [autoContinued]): the continuation turn failing offline again
     * is a final failure. Stop or a new prompt ends the wait. Returns whether it waits.
     */
    private suspend fun waitForNetwork(sessionId: String): Boolean {
        val flow = flowOf(sessionId)
        val end = flow.value.events.lastOrNull { it.type == "turn/start" || it.type == "turn/end" }?.takeIf { it.type == "turn/end" } ?: return false
        val reason = end.data.o("reason")
        if (reason?.s("kind") != "error" || reason.o("error")?.s("code") !in NETWORK_CODES) return false
        if (dao.get(sessionId)?.parentId != null || Connectivity.online(context) || !autoContinued.add(sessionId)) return false
        android.util.Log.w(TAG, "session $sessionId: turn failed offline; continuing when the network is back")
        // Marked running like a live turn, so an app restart meanwhile shows it as interrupted (继续).
        dao.setRunning(sessionId, true)
        mutate(sessionId) { it.copy(running = true, waitingForNetwork = true, runStartedAt = System.currentTimeMillis()) }
        appendLocal(sessionId, "app/notice", buildJsonObject { put("kind", NETWORK_WAIT); put("text", context.getString(R.string.network_wait)) })
        scope.launch {
            combine(Connectivity.onlineFlow(context), flow) { online, s -> online || !s.waitingForNetwork }.first { it }
            if (!flow.value.waitingForNetwork) return@launch
            mutate(sessionId) { it.copy(waitingForNetwork = false) }
            prompt(sessionId, CONTINUE_AFTER_NETWORK, ruleIdOfSession(sessionId))
        }
        return true
    }

    /**
     * The engine channel closed unexpectedly (AC8). dsh's `session/resume` only repairs the
     * interrupted final turn (closes dangling tool calls) and cannot continue it, so recovery is:
     * after the [RestartPolicy][io.github.jackwener.dsh.core.engine.RestartPolicy] backoff
     * ([retryInMs]) each interrupted root session is resumed (prompt() does that once per engine
     * generation) and sent one continuation prompt that tells the model what happened. A session
     * gets one automatic continuation per turn; a second loss in the same turn, or an open circuit
     * breaker ([retryInMs] == null), leaves the visible engine_lost error with its 继续 button.
     */
    suspend fun onEngineLost(gen: Int, retryInMs: Long?) {
        if (stopping) return
        android.util.Log.w(TAG, "engine gen $gen lost; retry in $retryInMs ms")
        cancelPending()
        // A session waiting for the network has no turn in the engine; its continuation starts a new one.
        val waiting = states.values.map { it.value }.filter { it.waitingForNetwork }.map { it.sessionId }.toSet()
        val running = states.values.map { it.value }.filter { it.running }.map { it.sessionId }.toSet() + dao.running().map { it.id } - waiting
        val roots = mutableListOf<String>()
        running.forEach { id ->
            dao.setRunning(id, false)
            if (dao.get(id)?.parentId == null) roots += id
            else mutate(id) { it.idle() }
        }
        roots.forEach { id ->
            if (retryInMs != null && autoContinued.add(id)) {
                // Continues the same task: its queue stays and is sent after the continuation, as usual;
                // steers the lost engine never ran join it (the resumed engine drops them).
                mutate(id) { it.steersQueued().copy(running = true, startingEngine = true, runStartedAt = System.currentTimeMillis(), waitingForUnlock = false) }
                appendLocal(id, "app/notice", buildJsonObject { put("kind", ENGINE_RECOVERING); put("text", context.getString(R.string.engine_recovering)) })
            } else {
                mutate(id) { it.idle() }
                appendLocal(id, "app/error", buildJsonObject {
                    put("kind", "engine_lost")
                    put("message", context.getString(if (retryInMs == null) R.string.err_engine_crash_loop else R.string.err_engine_lost))
                })
            }
        }
        if (retryInMs == null) return
        val resume = roots.filter { it in autoContinued }
        if (resume.isEmpty()) return
        scope.launch {
            delay(retryInMs)
            // Skip sessions the user stopped during the backoff.
            resume.filter { flowOf(it).value.running }.forEach { id -> scope.launch { prompt(id, CONTINUE_AFTER_CRASH, ruleIdOfSession(id)) } }
        }
    }

    private suspend fun recordUsage(data: JsonObject) {
        val u = Usage.of(data.o("usage")) ?: return
        val day = LocalDate.now().toString()
        val cur = usage.get(day) ?: UsageEntity(day, 0, 0, 0)
        // inputTokens is the whole prompt (cached part included), cachedTokens the cache hits within it.
        usage.upsert(cur.copy(inputTokens = cur.inputTokens + u.input, outputTokens = cur.outputTokens + u.output, cachedTokens = cur.cachedTokens + u.cacheRead))
    }

    private companion object {
        const val TAG = "SessionStore"
        /** An imported transcript keeps only its newest messages; an old chat is noise for the model. */
        const val IMPORT_MAX_MESSAGES = 40
        const val RESUME_RETRY_MS = 1_000L
        /** Tools that send messages to other people; the only ones full access still asks about. */

        /** Model-facing continuation after an engine crash (the interrupted tool calls were closed by session/resume). */
        const val CONTINUE_AFTER_CRASH = APP_PROMPT_PREFIX + "The agent engine stopped unexpectedly and was restarted, so your previous turn was " +
            "interrupted. Every tool call above that has a successful result already took effect: do NOT call any tool to repeat or " +
            "re-apply it, even if the device state now looks different (the user may have changed it since). A call without a result " +
            "may not have run; check before redoing only that one. Then continue the remaining steps; if nothing is left, just give the final reply."

        /** Model-facing continuation once the phone is back online after a turn failed offline ([waitForNetwork]). */
        const val CONTINUE_AFTER_NETWORK = APP_PROMPT_PREFIX + "The network dropped and your previous reply could not be sent, so your " +
            "previous turn ended early; the network is back now. Every tool call shown above already ran and its effect is done. Do NOT call " +
            "any tool to repeat or re-apply them, even if the device state now looks different: the user may have changed it since " +
            "(e.g. turned the network back on). Only do steps of the task that were never attempted; if all its actions are done, just give the final reply."

        /** Model-facing prompt of 继续 on an end card ([continueTask]). */
        const val CONTINUE_TASK = APP_PROMPT_PREFIX + "The user tapped Continue: carry on with the task from where it stopped. First check the todo " +
            "list and the tool results above: every action with a successful result already took effect, so do NOT repeat it. Then do the " +
            "remaining items, keeping the todo list current, until the task is done; if you have to stop, say why, what is done and what remains."

        /** Model error codes of a request that could not reach the provider (dsh LlmError). */
        val NETWORK_CODES = setOf("TRANSPORT", "TIMEOUT")

        /** Log-only records the phone UI never shows; they carry the whole prompt and tool schema. */
        val UNLOGGED = setOf("request/header", "request/context", "system/message", "developer/message", "session/end-seed",
            // plugin-mode's selection record; the session row already holds the mode.
            "plugin:android-mode/selected")

        /** Maps a PermissionMissingException description to a PermissionCatalog id. */
        fun permissionIdFor(what: String): String? {
            val w = what.lowercase()
            return when {
                "accessibility" in w -> "accessibility"
                "notification access" in w -> "notif_access"
                "all files" in w -> "files"
                "do not disturb" in w -> "dnd"
                "modify system" in w -> "write_settings"
                "shizuku" in w -> null
                listOf("contacts", "sms", "call log", "calendar").any { it in w } -> "comms"
                "location" in w -> "location"
                "bluetooth" in w -> "bluetooth"
                else -> null
            }
        }
    }
}
