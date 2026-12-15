package io.github.jackwener.dsh.feature.settings

import android.content.Intent
import io.github.jackwener.dsh.core.platform.AppLanguage
import io.github.jackwener.dsh.core.platform.DhizukuBridge
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.jackwener.dsh.BuildConfig
import io.github.jackwener.dsh.R
import io.github.jackwener.dsh.core.session.cacheHitRate
import io.github.jackwener.dsh.core.data.BusySend
import io.github.jackwener.dsh.core.data.Effort
import io.github.jackwener.dsh.core.data.ThemeMode
import io.github.jackwener.dsh.core.data.WorkDetails
import io.github.jackwener.dsh.core.designsystem.BtnSize
import io.github.jackwener.dsh.core.designsystem.findActivity
import io.github.jackwener.dsh.core.designsystem.BtnVariant
import io.github.jackwener.dsh.core.designsystem.CodeCard
import io.github.jackwener.dsh.core.designsystem.DButton
import io.github.jackwener.dsh.core.designsystem.DDialog
import io.github.jackwener.dsh.core.designsystem.DInput
import io.github.jackwener.dsh.core.designsystem.DIcon
import io.github.jackwener.dsh.core.designsystem.DInput
import io.github.jackwener.dsh.core.designsystem.DSwitch
import io.github.jackwener.dsh.core.designsystem.DTopBar
import io.github.jackwener.dsh.core.designsystem.DotKind
import io.github.jackwener.dsh.core.designsystem.Dsh
import io.github.jackwener.dsh.core.designsystem.DshType
import io.github.jackwener.dsh.core.designsystem.FilterPill
import io.github.jackwener.dsh.core.designsystem.Fmt
import io.github.jackwener.dsh.core.designsystem.Radius
import io.github.jackwener.dsh.core.designsystem.Segmented
import io.github.jackwener.dsh.core.designsystem.SettingsCard
import io.github.jackwener.dsh.core.designsystem.SettingsGroupTitle
import io.github.jackwener.dsh.core.designsystem.SettingsRow
import io.github.jackwener.dsh.core.designsystem.StateDot
import io.github.jackwener.dsh.core.designsystem.Tag
import io.github.jackwener.dsh.core.designsystem.Tone
import io.github.jackwener.dsh.core.engine.EngineState
import io.github.jackwener.dsh.core.model.PermissionPreset
import io.github.jackwener.dsh.core.model.ToolGroup
import io.github.jackwener.dsh.feature.conversation.PresetUi
import io.github.jackwener.dsh.nav.AppNotesRoute
import io.github.jackwener.dsh.nav.ModeRoute
import io.github.jackwener.dsh.nav.NotifAppsRoute
import io.github.jackwener.dsh.nav.ProviderRoute
import io.github.jackwener.dsh.nav.Route
import io.github.jackwener.dsh.nav.SectionRoute
import kotlinx.coroutines.launch

private fun openKeyPage(context: android.content.Context) {
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://platform.deepseek.com/api_keys")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

@Composable
fun isZh(): Boolean = LocalConfiguration.current.locales[0].language == "zh"

enum class SettingsSection(val label: Int, val icon: Int) {
    Account(R.string.acct_nav, R.drawable.dsw_user_outline), General(R.string.set_general, R.drawable.dsw_settings_outline),
    Model(R.string.set_model, R.drawable.dsw_data_outline), Agent(R.string.set_agent, R.drawable.dsw_apps_add_outline),
    Extensions(R.string.set_extensions, R.drawable.dsw_cordis_plugin_outline),
    /** 记忆：全局记忆 + 对话记忆。 */
    Memory(R.string.set_memory, R.drawable.dsw_context_injection_outline),
    /** 显示方式：全屏/状态栏 + 屏幕刷新率。 */
    Display(R.string.set_display, R.drawable.dsw_fullscreen_outline),
    Usage(R.string.set_usage, R.drawable.dsw_gauge_outline), Phone(R.string.set_phone, R.drawable.dsw_shield_outline),
    About(R.string.set_about, R.drawable.dsw_info_outline);
    companion object {
        /** null (blank / unknown) = the section index. 网页搜索 was folded into 能力. */
        fun of(name: String?): SettingsSection? =
            if (name.equals("WebSearch", true)) Agent else entries.firstOrNull { it.name.equals(name, true) }
    }
}

/**
 * A settings page: top bar (Back = up one level, the same as system Back) over one scrolling
 * column. Every settings page is its own destination (nav.Routes), so there is no in-page back logic.
 */
@Composable
fun SettingsPage(title: String, onBack: () -> Unit, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize().background(Dsh.colors.bgBase).statusBarsPadding()) {
        DTopBar(title, onBack)
        // IME insets first so focused fields and their buttons stay above the keyboard.
        Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
            content()
        }
    }
}

/** dsh settings on a phone: a section index (one card of rows with chevrons); each section is its own page. */
@Composable
fun SettingsIndexScreen(onBack: () -> Unit, open: (Route) -> Unit, vm: SettingsViewModel = hiltViewModel()) =
    SettingsPage(stringResource(R.string.settings), onBack) {
        SettingsIndex(vm.settings.collectAsStateWithLifecycle().value.extUpdateBadge) { open(SectionRoute(it)) }
    }

/** One settings section page; its sub-pages are opened with [open]. [onTop]: the current page (sheets show on one page only). */
@Composable
fun SettingsSectionScreen(section: SettingsSection, onBack: () -> Unit, open: (Route) -> Unit, onTop: Boolean = true, vm: SettingsViewModel = hiltViewModel()) =
    SettingsPage(stringResource(section.label), onBack) {
        when (section) {
            SettingsSection.Account -> {
                val hasKey by vm.hasKeyFlow.collectAsStateWithLifecycle()
                Spacer(Modifier.height(8.dp))
                io.github.jackwener.dsh.feature.account.AccountSettingsSection(vm.account, usingApiKey = hasKey)
            }
            SettingsSection.General -> GeneralSection(vm)
            SettingsSection.Memory -> MemorySection()
            SettingsSection.Display -> DisplaySection(vm)
            SettingsSection.Model -> ModelSection(vm) { open(ProviderRoute(it.takeUnless { id -> id == NEW_PROVIDER })) }
            SettingsSection.Agent -> AgentSection(vm) { open(AppNotesRoute) }
            SettingsSection.Extensions -> io.github.jackwener.dsh.feature.extensions.ExtensionsSection(open, onTop)
            SettingsSection.Usage -> UsageSection(vm)
            SettingsSection.Phone -> PhoneSection(vm) { open(NotifAppsRoute) }
            SettingsSection.About -> AboutSection(vm)
        }
    }

/** 模型服务 → a provider: the preset picker (a preset opens the editor as the next level), or the editor; [onDone] returns to 模型服务. */
@Composable
fun ProviderScreen(route: ProviderRoute, onBack: () -> Unit, open: (Route) -> Unit, onDone: () -> Unit, vm: SettingsViewModel = hiltViewModel()) =
    SettingsPage(stringResource(R.string.prov_title), onBack) {
        ProviderPage(vm, route.id ?: NEW_PROVIDER, route.preset, onPreset = { open(ProviderRoute(preset = it)) }, onDone = onDone)
    }

/** 会话模式 → a mode (view / edit / new); [onReplace] swaps this page for another mode (复制). */
@Composable
fun ModeScreen(route: ModeRoute, onBack: () -> Unit, onReplace: (String) -> Unit, vm: SettingsViewModel = hiltViewModel()) {
    val id = route.id ?: NEW_MODE
    val title = if (id == NEW_MODE) stringResource(R.string.mode_new)
        else if (io.github.jackwener.dsh.core.model.SessionModes.builtIns.any { it.id == id }) stringResource(R.string.mode_view_title) else stringResource(R.string.mode_edit_title)
    SettingsPage(title, onBack) { ModePage(vm, id, onDone = onBack, onOpen = onReplace) }
}

@Composable
private fun SettingsIndex(extUpdates: Int, onOpen: (SettingsSection) -> Unit) {
    val c = Dsh.colors
    Spacer(Modifier.height(8.dp))
    SettingsCard {
        SettingsSection.entries.forEachIndexed { i, s ->
            SettingsRow(stringResource(s.label), divider = i > 0, onClick = { onOpen(s) },
                leading = { DIcon(s.icon, size = 18.dp, tint = c.labelSecondary) },
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        // 扩展: "N 个可更新" (updates are never automatic, §7.3).
                        if (s == SettingsSection.Extensions && extUpdates > 0) Tag(stringResource(R.string.ext_updates_badge, extUpdates), Tone.Info)
                        DIcon(R.drawable.dsw_chevron_right_outline, size = 14.dp, tint = c.labelTertiary)
                    }
                })
        }
    }
}

/** Re-evaluates on every ON_RESUME (coming back from a system settings page). */
@Composable
private fun resumeTick(): Int {
    val owner = LocalLifecycleOwner.current
    var tick by remember { mutableStateOf(0) }
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) tick++ }
        owner.lifecycle.addObserver(obs); onDispose { owner.lifecycle.removeObserver(obs) }
    }
    return tick
}

@Composable
private fun GeneralSection(vm: SettingsViewModel) {
    val s by vm.settings.collectAsStateWithLifecycle()
    val engine by vm.engineState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val tick = resumeTick()
    val canOverlay = remember(tick) { Settings.canDrawOverlays(context) }
    val isAssistant = remember(tick) { vm.isDefaultAssistant() }
    // The floating ball needs "display over other apps" first; it is only switched on once granted.
    var wantBall by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(canOverlay) { if (wantBall && canOverlay) { wantBall = false; vm.setBall(true) } }
    val openOverlay = {
        wantBall = true
        runCatching { context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))) }
            .onFailure { runCatching { context.startActivity(PermissionCatalog.appDetails(context)) } }
        Unit
    }
        SettingsGroupTitle("引擎")
        SettingsRow(stringResource(R.string.engine), when (val e = engine) {
            EngineState.Ready -> stringResource(R.string.engine_ready); EngineState.Starting -> stringResource(R.string.starting_engine)
            EngineState.Stopped -> stringResource(R.string.engine_idle); is EngineState.Failed -> e.message.take(300)
        }, leading = { StateDot(when (engine) { EngineState.Ready -> DotKind.Done; is EngineState.Failed -> DotKind.Error; else -> DotKind.Idle }) },
            trailing = { DButton(stringResource(R.string.restart_engine), { vm.restartEngine(); vm.runDoctor() }, variant = BtnVariant.Outline, size = BtnSize.Sm) })
        KeepAliveCard(vm)

    Spacer(Modifier.height(8.dp))
    SettingsCard {
        SettingsRow(stringResource(R.string.set_permission), stringResource(R.string.set_permission_desc), divider = false, stacked = true) {
            Segmented(PermissionPreset.entries.map { stringResource(PresetUi.label(it)) }, s.defaultPreset.ordinal, { vm.setDefaultPreset(PermissionPreset.entries[it]) })
        }
        SettingsRow(stringResource(R.string.set_appearance), stacked = true) {
            Segmented(listOf(stringResource(R.string.theme_light), stringResource(R.string.theme_dark), stringResource(R.string.theme_system)),
                when (s.theme) { ThemeMode.Light -> 0; ThemeMode.Dark -> 1; ThemeMode.System -> 2 },
                { vm.setTheme(listOf(ThemeMode.Light, ThemeMode.Dark, ThemeMode.System)[it]) })
        }
        // In-app language picker (#40): 跟随系统 + the languages in locales_config (AppLanguage).
        val languages = remember { AppLanguage.supported(context) }
        val language = remember(tick) { AppLanguage.current(context) }
        SettingsRow(stringResource(R.string.set_language), stringResource(R.string.set_language_desc), stacked = true) {
            Segmented(listOf(stringResource(R.string.language_system)) + languages.map(AppLanguage::displayName), AppLanguage.selectedIndex(language, languages), { i ->
                context.findActivity()?.let { AppLanguage.set(it, if (i == 0) null else languages[i - 1]) }
            })
        }
        SettingsRow(stringResource(R.string.set_work_details), stringResource(R.string.set_work_details_desc), stacked = true) {
            Segmented(listOf(stringResource(R.string.details_compact), stringResource(R.string.details_standard), stringResource(R.string.details_detailed)),
                s.workDetails.ordinal, { vm.setWorkDetails(WorkDetails.entries[it]) })
        }
        SettingsRow(stringResource(R.string.set_busy_send), stringResource(R.string.set_busy_send_desc), stacked = true) {
            Segmented(listOf(stringResource(R.string.busy_queue), stringResource(R.string.busy_steer)), s.busySend.ordinal, { vm.setBusySend(BusySend.entries[it]) })
        }
    }
    SettingsGroupTitle(stringResource(R.string.set_entry_points))
    SettingsCard {
        SettingsRow(stringResource(R.string.allow_external_apps), stringResource(R.string.allow_external_apps_desc),
            trailing = { DSwitch(s.allowExternalApps, { vm.setAllowExternalApps(it) }) })
    }
}

@Composable
private fun ModelSection(vm: SettingsViewModel, onProvider: (String) -> Unit) {
    val c = Dsh.colors
    val s by vm.settings.collectAsStateWithLifecycle()
    val hasKey by vm.hasKeyFlow.collectAsStateWithLifecycle()
    val status by vm.keyStatus.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var key by remember { mutableStateOf("") }
    val masked = remember(hasKey) { vm.maskedKey }
    Spacer(Modifier.height(8.dp))
    // dsh provider card: grey fill, API key field, Cancel / Apply.
    Column(Modifier.fillMaxWidth().clip(Radius.lg).background(c.bgModule).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            io.github.jackwener.dsh.core.designsystem.Whale(width = 20.dp)
            Spacer(Modifier.width(8.dp))
            Text("DeepSeek", Modifier.weight(1f), style = DshType.s14m, color = c.labelPrimary)
            Tag(stringResource(if (hasKey) R.string.key_connected else R.string.key_missing), if (hasKey) Tone.Success else Tone.Warn)
        }
        Text(stringResource(R.string.api_key_label), style = DshType.xs13m, color = c.labelSecondary)
        DInput(key, { key = it }, placeholder = masked ?: "sk-…", secret = true, keyboardType = KeyboardType.Password)
        when (status) {
            null -> {}
            "checking" -> Text(stringResource(R.string.key_checking), style = DshType.xxs12, color = c.labelTertiary)
            else -> Text(stringResource(R.string.key_invalid, status!!), style = DshType.xxs12, color = c.error)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.key_get), Modifier.weight(1f).clip(Radius.sm).clickable { openKeyPage(context) }.padding(vertical = 4.dp),
                style = DshType.xs13, color = c.link)
            if (hasKey) DButton(stringResource(R.string.key_clear), { vm.clearKey() }, variant = BtnVariant.Outline, size = BtnSize.Sm)
            if (key.isNotEmpty()) DButton(stringResource(R.string.cancel), { key = "" }, variant = BtnVariant.Outline, size = BtnSize.Sm)
            DButton(stringResource(R.string.apply), { scope.launch { if (vm.saveKey(key) == null) key = "" } }, size = BtnSize.Sm, enabled = key.isNotBlank())
        }
    }
    ProvidersCard(vm, onProvider)
    DefaultModelCard(vm)
}

@Composable
private fun AgentSection(vm: SettingsViewModel, onAppNotes: () -> Unit) {
    val c = Dsh.colors
    val s by vm.settings.collectAsStateWithLifecycle()
    val context = LocalContext.current
    SettingsGroupTitle(stringResource(R.string.set_capabilities))
    Text(stringResource(R.string.set_capabilities_desc), Modifier.padding(start = 4.dp, bottom = 8.dp), style = DshType.xs13, color = c.labelTertiary)
    SettingsCard {
        ToolGroup.entries.forEachIndexed { i, g ->
            val (title, desc) = groupLabel(g)
            SettingsRow(stringResource(title), stringResource(desc), divider = i > 0, trailing = { DSwitch(g in s.enabledGroups, { vm.setGroup(g, it) }) })
        }
    }
    SettingsCard(Modifier.padding(top = 8.dp)) {
        SettingsRow(stringResource(R.string.app_notes), stringResource(R.string.app_notes_desc), divider = false, onClick = onAppNotes,
            trailing = { DIcon(R.drawable.dsw_chevron_right_outline, size = 14.dp, tint = c.labelTertiary) })
    }
    SettingsGroupTitle(stringResource(R.string.set_agent_loop))
    SettingsCard {
        var daily by remember(s.dailyTokenLimit) { mutableStateOf(if (s.dailyTokenLimit > 0) s.dailyTokenLimit.toString() else "") }
        var session by remember(s.sessionTokenLimit) { mutableStateOf(if (s.sessionTokenLimit > 0) s.sessionTokenLimit.toString() else "") }
        SettingsRow(stringResource(R.string.session_limit), stringResource(R.string.limit_hint), divider = false, stacked = true) {
            DInput(session, { session = it.filter(Char::isDigit) }, placeholder = "0", keyboardType = KeyboardType.Number)
        }
        SettingsRow(stringResource(R.string.daily_limit), stringResource(R.string.limit_hint), stacked = true) {
            DInput(daily, { daily = it.filter(Char::isDigit) }, placeholder = "0", keyboardType = KeyboardType.Number)
        }
        Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.CenterEnd) {
            DButton(stringResource(R.string.save), {
                vm.setLimits(daily.toLongOrNull() ?: 0, session.toLongOrNull() ?: 0)
                android.widget.Toast.makeText(context, R.string.saved, android.widget.Toast.LENGTH_SHORT).show()
            }, size = BtnSize.Sm)
        }
    }
    WebSection(vm)
}

internal fun groupLabel(g: ToolGroup) = when (g) {
    ToolGroup.Files -> R.string.grp_files to R.string.grp_files_desc
    ToolGroup.Apps -> R.string.grp_apps to R.string.grp_apps_desc
    ToolGroup.Screen -> R.string.grp_screen to R.string.grp_screen_desc
    ToolGroup.System -> R.string.grp_system to R.string.grp_system_desc
    ToolGroup.Notifications -> R.string.grp_notif to R.string.grp_notif_desc
    ToolGroup.Comms -> R.string.grp_comms to R.string.grp_comms_desc
    ToolGroup.Media -> R.string.grp_media to R.string.grp_media_desc
    ToolGroup.Clipboard -> R.string.grp_clip to R.string.grp_clip_desc
    ToolGroup.Browser -> R.string.grp_browser to R.string.grp_browser_desc
    ToolGroup.Rules -> R.string.grp_rules to R.string.grp_rules_desc
}

@Composable
private fun WebSection(vm: SettingsViewModel) {
    val s by vm.settings.collectAsStateWithLifecycle()
    val hasKey by vm.hasKeyFlow.collectAsStateWithLifecycle()
    // Mirrors EngineManager.webSearch: DeepSeek search needs the API key, or the account while a DeepSeek model is in use.
    val search = hasKey || s.choice.isDeepSeek
    SettingsGroupTitle(stringResource(R.string.set_web_group))
    SettingsCard {
        SettingsRow(stringResource(R.string.web_search_title), stringResource(if (search) R.string.web_search_desc else R.string.web_search_off_desc), divider = false,
            trailing = { if (search) Tag(stringResource(R.string.enabled), Tone.Success) else Tag(stringResource(R.string.web_search_needs_key), Tone.Warn) })
        SettingsRow(stringResource(R.string.web_fetch_title), stringResource(R.string.web_fetch_desc), trailing = { Tag(stringResource(R.string.enabled), Tone.Success) })
    }
}

@Composable
private fun UsageSection(vm: SettingsViewModel) {
    val c = Dsh.colors
    val usage by vm.usage.collectAsStateWithLifecycle()
    val s by vm.settings.collectAsStateWithLifecycle()
    val today = usage.firstOrNull { it.day == java.time.LocalDate.now().toString() }
    SettingsGroupTitle(stringResource(R.string.usage_today))
    SettingsCard {
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            Stat(stringResource(R.string.usage_input), Fmt.tokens(today?.inputTokens ?: 0))
            Stat(stringResource(R.string.usage_cached), Fmt.tokens(today?.cachedTokens ?: 0))
            Stat(stringResource(R.string.usage_output), Fmt.tokens(today?.outputTokens ?: 0))
        }
        today?.let { cacheHitRate(it.cachedTokens, it.inputTokens) }?.let { SettingsRow(stringResource(R.string.usage_cache_hit), Fmt.percent(it)) }
        if (s.dailyTokenLimit > 0) SettingsRow(stringResource(R.string.daily_limit), Fmt.tokens(s.dailyTokenLimit))
    }
    SettingsGroupTitle(stringResource(R.string.usage_30d))
    SettingsCard {
        val max = usage.maxOfOrNull { it.inputTokens + it.outputTokens }?.coerceAtLeast(1) ?: 1
        if (usage.isEmpty()) SettingsRow(stringResource(R.string.usage_none), divider = false)
        usage.forEachIndexed { i, u ->
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                val day = remember(u.day) { runCatching { java.time.LocalDate.parse(u.day) }.getOrNull() }
                Row { Text(day?.let { stringResource(R.string.date_md, it.monthValue, it.dayOfMonth) } ?: u.day, Modifier.weight(1f), style = DshType.xs13, color = c.labelSecondary)
                    val hit = cacheHitRate(u.cachedTokens, u.inputTokens)?.let { " · " + stringResource(R.string.usage_cache_hit_short, Fmt.percent(it)) }.orEmpty()
                    Text("${Fmt.tokens(u.inputTokens + u.outputTokens)} tok$hit", style = DshType.mono12, color = c.labelTertiary) }
                Box(Modifier.padding(top = 4.dp).fillMaxWidth().height(4.dp).clip(CircleShape).background(c.borderL2)) {
                    Box(Modifier.fillMaxWidth((u.inputTokens + u.outputTokens).toFloat() / max).height(4.dp).clip(CircleShape).background(c.kindMessages))
                }
            }
            if (i < usage.lastIndex) io.github.jackwener.dsh.core.designsystem.HDivider()
        }
    }
}

@Composable
private fun Stat(label: String, value: String) = Column {
    Text(value, style = DshType.l20, color = Dsh.colors.labelPrimary)
    Text(label, style = DshType.xxs12, color = Dsh.colors.labelTertiary)
}

/** 手机权限: every Android permission the tools may need, with status and a jump to its system page. */
@Composable
private fun PhoneSection(vm: SettingsViewModel, onNotificationApps: () -> Unit) {
    val c = Dsh.colors
    val context = LocalContext.current
    val zh = isZh()
    var bump by remember { mutableStateOf(0) }
    val tick = resumeTick() + bump
    // Runtime permissions denied with "don't ask again": 去授权 opens the app's settings page instead.
    var requested by remember { mutableStateOf<String?>(null) }
    var blocked by rememberSaveable { mutableStateOf(setOf<String>()) }
    val runtime = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        bump++
        val id = requested
        if (id != null && res.values.none { it } && PermissionCatalog.permanentlyDenied(context, res.keys)) blocked = blocked + id
    }
    Text(stringResource(R.string.set_phone_desc), Modifier.padding(start = 4.dp, top = 12.dp, bottom = 8.dp), style = DshType.xs13, color = c.labelTertiary)
    SettingsCard {
        PermissionCatalog.all.forEachIndexed { i, p ->
            val granted = remember(tick) { p.check(context) }
            SettingsRow(p.title(zh), p.why(zh), divider = i > 0,
                leading = { StateDot(if (granted) DotKind.Done else DotKind.Idle) },
                trailing = {
                    if (granted) Text(stringResource(R.string.granted), style = DshType.xs13, color = c.labelTertiary)
                    else DButton(stringResource(if (p.id in blocked) R.string.open_system_settings else R.string.go_grant), {
                        val rt = p.runtime
                        if (rt != null && p.id !in blocked) { requested = p.id; runtime.launch(rt.toTypedArray()) }
                        else if (rt != null) runCatching { context.startActivity(PermissionCatalog.appDetails(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        else runCatching { context.startActivity((p.intent(context) ?: PermissionCatalog.appDetails(context)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    }, variant = BtnVariant.Outline, size = BtnSize.Sm)
                })
        }
    }
    SettingsCard(Modifier.padding(top = 8.dp)) {
        val dhizukuReady = remember(tick) { DhizukuBridge.isReady(context) }
        val dhizukuGranted = remember(tick) { DhizukuBridge.isGranted() }
        SettingsRow(
            if (zh) "Dhizuku 设备所有者" else "Dhizuku (device owner)",
            if (zh) "用设备所有者权限管理应用：屏蔽卸载、隐藏/挂起应用、禁用摄像头等"
            else "Device-owner powers: block uninstall, hide apps, disable camera…",
            divider = false,
            leading = { StateDot(if (dhizukuGranted) DotKind.Done else DotKind.Idle) },
            trailing = {
                if (dhizukuGranted) Text(stringResource(R.string.granted), style = DshType.xs13, color = c.labelTertiary)
                else DButton(stringResource(R.string.go_grant), {
                    if (!dhizukuReady) {
                        runCatching { context.startActivity(PermissionCatalog.appDetails(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    } else {
                        DhizukuBridge.requestPermission(context) { bump++ }
                    }
                }, variant = BtnVariant.Outline, size = BtnSize.Sm)
            })
    }
    Text(stringResource(R.string.restricted_hint), Modifier.padding(start = 4.dp, top = 8.dp), style = DshType.xxs12, color = c.labelTertiary)
    SettingsGroupTitle("Dhizuku 工具")
    SettingsCard {
        val dhzReady = remember(tick) { io.github.jackwener.dsh.core.platform.DhizukuBridge.isReady(context) && io.github.jackwener.dsh.core.platform.DhizukuBridge.isGranted() }
        SettingsRow("设备所有者执行通道", if (dhzReady) "已就绪：命令直接经 Dhizuku 接口执行（不需要密钥）" else "未授权：请在上方「Dhizuku 设备所有者」点「去授权」", divider = false,
            leading = { StateDot(if (dhzReady) DotKind.Done else DotKind.Idle) },
            trailing = {
                if (!dhzReady) DButton("去授权", { io.github.jackwener.dsh.core.platform.DhizukuBridge.requestPermission(context) { bump++ } }, variant = BtnVariant.Outline, size = BtnSize.Sm)
            })
        Text("这些权限十分危险，请谨慎使用：锁屏、隐藏/挂起应用、禁用摄像头或截屏、改权限、阻止卸载、全局代理都会真实生效且可能不可逆。",
            Modifier.padding(horizontal = 16.dp, vertical = 6.dp), style = DshType.xxs12, color = c.amber)
    }
    SettingsGroupTitle(stringResource(R.string.set_more))
    SettingsCard {
        SettingsRow(stringResource(R.string.notification_apps), stringResource(R.string.notification_apps_desc), divider = false, onClick = onNotificationApps,
            trailing = { DIcon(R.drawable.dsw_chevron_right_outline, size = 14.dp, tint = c.labelTertiary) })
        val kind = remember { RomKeepAlive.kinds(KeepAliveLauncher.rom.vendor).first() }
        SettingsRow(stringResource(R.string.keep_alive), keepAliveHint(kind, zh), onClick = { KeepAliveLauncher.open(context, kind) },
            trailing = { DIcon(R.drawable.dsw_chevron_right_outline, size = 14.dp, tint = c.labelTertiary) })


        // 自动检查: one tap starts a read-only self-check conversation (tools, node tree, DO paths).
        SettingsRow(stringResource(R.string.self_check), stringResource(R.string.self_check_desc),
            trailing = {
                DButton(stringResource(R.string.self_check_run), {
                    vm.runSelfCheck { id ->
                        val i = android.content.Intent(context, io.github.jackwener.dsh.MainActivity::class.java)
                            .putExtra(io.github.jackwener.dsh.MainActivity.EXTRA_SESSION, id)
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        runCatching { context.startActivity(i) }
                    }
                }, size = BtnSize.Sm)
            })
    }
    SettingsGroupTitle(stringResource(R.string.shz_group))
    ShellAccessCard()
    val s by vm.settings.collectAsStateWithLifecycle()
    SettingsCard(Modifier.padding(top = 8.dp)) {
        val degraded = remember { vm.agentScreenDegraded }
        SettingsRow(stringResource(R.string.agent_screen_setting), stringResource(R.string.agent_screen_setting_desc) +
            (if (degraded) "\n" + stringResource(R.string.agent_screen_setting_desc_degraded) else ""), divider = false,
            trailing = { DSwitch(s.agentScreen, vm::setAgentScreen) })
    }
}

@Composable
private fun AboutSection(vm: SettingsViewModel) {
    val c = Dsh.colors
    val s by vm.settings.collectAsStateWithLifecycle()
    val context = androidx.compose.ui.platform.LocalContext.current
    val checks by vm.doctor.collectAsStateWithLifecycle()
    val engine by vm.engineState.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.runDoctor() }
    Spacer(Modifier.height(8.dp))
    SettingsCard {
        // 安装检测：静默安装（Dhizuku/pm）完成后，当前进程仍是旧版本，这里提示重启
        val installedBuild = remember {
            runCatching { context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode }.getOrDefault(0L)
        }
        val newerInstalled = installedBuild > io.github.jackwener.dsh.BuildConfig.VERSION_CODE.toLong()
        SettingsRow(if (newerInstalled) "已安装新版本（build " + installedBuild + "）" else "DSH 地平线版",
            if (newerInstalled) "重启应用后生效（当前运行 build " + io.github.jackwener.dsh.BuildConfig.VERSION_CODE + "）"
            else "由 DSH 智能体与 chiheiheideya 共创", divider = true,
            leading = { io.github.jackwener.dsh.core.designsystem.Whale(width = 22.dp, tint = io.github.jackwener.dsh.core.designsystem.BRAND_WHALE_BLUE) },
            trailing = {
                if (newerInstalled) io.github.jackwener.dsh.core.designsystem.DButton("重启应用", {
                    io.github.jackwener.dsh.core.platform.DataTransfer.restartIntoRestore(context)
                }, variant = BtnVariant.Outline, size = BtnSize.Sm)
            })
        SettingsRow("声明", "基于 DeepSeek Harness 的社区项目，与 DeepSeek 官方无关。", stacked = true, divider = true)
        io.github.jackwener.dsh.feature.update.MyVersionRow(vm.updater)
        io.github.jackwener.dsh.feature.update.OfficialUpdateRow()
        io.github.jackwener.dsh.feature.update.UpdateSettingsRows(vm.updater, s.autoUpdateCheck, { vm.setAutoUpdateCheck(it) })
        var exportState by remember { mutableStateOf<String?>(null) }
        var importState by remember { mutableStateOf<String?>(null) }
        // 数据导入（文件夹）：选「数据导出」整包或「按会话分目录」的导出；会话现在就导入完，不用重启。
        val importPicker = rememberLauncherForActivityResult(
            androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()
        ) { uri ->
            if (uri == null) {
                importState = "未选择文件/文件夹，已取消导入"
                android.widget.Toast.makeText(context, importState, android.widget.Toast.LENGTH_SHORT).show()
            } else {
                importState = "正在复制…"
                vm.importPickedFolder(uri) { msg ->
                    importState = msg
                    android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
        // 全部会话：按会话分目录流式导出（不再整库 JSON，避免 OOM 闪退）
        var exportPick by remember { mutableStateOf(false) }
        SettingsRow("导出会话（仅会话内容）", "选择要导出的会话（可全选）", divider = true,
            trailing = { DButton("导出", { exportPick = true }, variant = BtnVariant.Outline, size = BtnSize.Sm) })
        if (exportPick) {
            val list by vm.sessionPickList.collectAsStateWithLifecycle()
            var chosen by remember { mutableStateOf(setOf<String>()) }
            DDialog({ exportPick = false }, "请选择需要导出的会话", buttons = {
                DButton("全选", { chosen = list.map { it.id }.toSet() }, variant = BtnVariant.Outline)
                DButton(if (chosen.isEmpty()) "取消" else "导出选中（" + chosen.size + "）", {
                    if (chosen.isEmpty()) { exportPick = false } else {
                        exportPick = false
                        vm.exportSessions(chosen) { p ->
                            exportState = p
                            android.widget.Toast.makeText(context, p, android.widget.Toast.LENGTH_LONG).show()
                        }
                    }
                })
            }) {
                androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(list.size) { i ->
                        val it = list[i]
                        val sel = it.id in chosen
                        Row(Modifier.fillMaxWidth().clickable { chosen = if (sel) chosen - it.id else chosen + it.id }.padding(vertical = 8.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(if (sel) "☑" else "☐", style = DshType.s14, color = if (sel) c.info else c.labelTertiary)
                            Spacer(Modifier.width(8.dp))
                            Text(it.title.ifBlank { it.id }, style = DshType.s14, color = c.labelPrimary, maxLines = 1)
                        }
                    }
                }
            }
        }
        SettingsRow("导入会话（仅会话内容）", "选「导出会话」生成的目录（或其中某个会话文件夹），转换后写进本机会话库，导入完立刻显示", divider = true,
            trailing = { DButton("选择目录", { importPicker.launch(null) }, variant = BtnVariant.Outline, size = BtnSize.Sm) })
        // 数据导出（文件夹）：全部会话库、设置、插件、API Key、浏览器 Cookie。
        val transferScope = rememberCoroutineScope()
        // 复制进度（DataTransfer 里按已复制字节更新）：显示「128/400MB」
        val transferProgress by io.github.jackwener.dsh.core.platform.DataTransfer.progress.collectAsStateWithLifecycle()
        SettingsRow("导出数据（应用全部数据）", "设置、API Key、登录态、浏览器 Cookie、插件与引擎数据；不含会话（会话用上面的「导出会话」）", divider = true,
            trailing = { DButton("导出", {
                exportState = "正在导出…"
                transferScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    val res = io.github.jackwener.dsh.core.platform.DataTransfer.exportToDownloads(context)
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        exportState = res.fold(
                            { pr -> "已导出 " + pr.second + " 个文件到 " + pr.first },
                            { e -> "导出失败：" + (e.message ?: "未知错误") })
                    }
                }
            }, variant = BtnVariant.Outline, size = BtnSize.Sm) })
        transferProgress?.let { p ->
            val doneMb = p.done / (1024 * 1024)
            val totalMb = p.total / (1024 * 1024)
            val text = if (p.total > 0) p.label + " " + doneMb + "/" + totalMb + "MB" else p.label + " " + doneMb + "MB"
            Text(text, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp), style = DshType.xxs12, color = c.labelSecondary)
        }
        exportState?.let { msg ->
            Text(msg, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp), style = DshType.xxs12, color = c.labelTertiary)
        }
        SettingsRow("导入数据（应用全部数据）", "选「数据导出」整包：恢复设置、密钥、Cookie 与插件，需要重启应用生效；会话请用上面的「导入会话」", divider = true,
            trailing = { DButton("选择文件夹", { importPicker.launch(null) }, variant = BtnVariant.Outline, size = BtnSize.Sm) })
        val importProgress by vm.importProgress.collectAsStateWithLifecycle()
        importProgress?.let { p ->
            Text("正在导入 " + p.done + "/" + p.total + "：" + p.name, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
                style = DshType.xxs12, color = c.labelSecondary)
        }
        importState?.let { msg ->
            Text(msg, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp), style = DshType.xxs12, color = c.labelTertiary)
        }
        val s by vm.settings.collectAsStateWithLifecycle()
        // 导入/导出失败日志：放在「引擎」下面，和引擎日志挨着，方便直接看/截图
        val transferError by vm.transferError.collectAsStateWithLifecycle()
        transferError?.let { err ->
            Text("导入/导出日志：" + err, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
                style = DshType.xxs12, color = c.labelTertiary)
        }
        // A plugin that keeps the engine from starting: start once with every third-party plugin paused (PLUGINS-DESIGN §7.6).
        val ext: io.github.jackwener.dsh.feature.extensions.ExtensionsViewModel = hiltViewModel()
        val shizukuLicense = remember {
            runCatching { context.assets.open("shizuku/LICENSE").bufferedReader().use { it.readText() } }.getOrNull()
        }
        var showLicense by remember { mutableStateOf(false) }
        if (shizukuLicense != null) SettingsRow(stringResource(R.string.about_oss_title),
            stringResource(R.string.about_oss_shizuku, io.github.jackwener.dsh.BuildConfig.SHIZUKU_VERSION), divider = true,
            onClick = { showLicense = !showLicense },
            trailing = { DIcon(R.drawable.dsw_chevron_right_outline, size = 14.dp, tint = c.labelTertiary) })
        if (showLicense && shizukuLicense != null) Box(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
            CodeCard(shizukuLicense, label = "Shizuku · LICENSE (Apache-2.0)", maxHeight = 320.dp)
        }
        // Every other third-party project this build links against (the dev build adds Dhizuku's API).
        var showOss by remember { mutableStateOf(false) }
        SettingsRow("第三方开源组件", "本版链接的全部开源项目与许可证（点击展开）", divider = true,
            onClick = { showOss = !showOss },
            trailing = { DIcon(R.drawable.dsw_chevron_right_outline, size = 14.dp, tint = c.labelTertiary) })
        if (showOss) Box(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
            CodeCard(OSS_NOTICE, label = "第三方开源组件 · NOTICE", maxHeight = 420.dp)
        }
    }
    SettingsGroupTitle(stringResource(R.string.doctor))
    SettingsCard {
        checks.forEachIndexed { i, ch ->
            SettingsRow(ch.title, ch.detail, divider = i > 0,
                leading = { StateDot(when (ch.ok) { true -> DotKind.Done; false -> DotKind.Error; null -> DotKind.Idle }) },
                onClick = ch.fix?.let { f -> { runCatching { vm.context.startActivity(f.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } } })
        }
        Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.CenterEnd) {
            DButton(stringResource(R.string.doctor_rerun), { vm.runDoctor() }, variant = BtnVariant.Outline, size = BtnSize.Sm, icon = R.drawable.dsw_refresh_outline)
        }
    }
    // A report for bug reports (also the place 打开自检 from a failed turn leads to). Shown in full before anything leaves the page.
    val report by vm.diagnostics.collectAsStateWithLifecycle()
    SettingsCard(Modifier.padding(top = 12.dp)) {
        SettingsRow(stringResource(R.string.diag_entry), stringResource(R.string.diag_entry_desc), divider = false, onClick = { vm.openDiagnostics() },
            trailing = { DIcon(R.drawable.dsw_chevron_right_outline, size = 14.dp, tint = c.labelTertiary) })
    }
    report?.let { DiagnosticsSheet(it, vm::closeDiagnostics) }
    vm.engineLog?.let { log ->
        SettingsGroupTitle(stringResource(R.string.engine_log))
        CodeCard(log, label = "engine.log", maxHeight = 320.dp)
    }
    vm.lastEngineExit?.let { record ->
        SettingsGroupTitle(stringResource(R.string.engine_last_exit))
        CodeCard(record, label = "exit / tombstone", maxHeight = 320.dp)
    }
}

/** 引擎常驻, then vendor keep-alive: detected ROM, recents-lock tip and one button per setting worth changing. */
@Composable
private fun KeepAliveCard(vm: SettingsViewModel) {
    val c = Dsh.colors
    val context = LocalContext.current
    val zh = isZh()
    val tick = resumeTick()
    val rom = KeepAliveLauncher.rom
    val s by vm.settings.collectAsStateWithLifecycle()
    SettingsCard {
        SettingsRow(stringResource(R.string.engine_keep_alive), stringResource(R.string.engine_keep_alive_desc), divider = false,
            trailing = { DSwitch(s.engineKeepAlive, vm::setEngineKeepAlive) })
        SettingsRow(stringResource(R.string.keep_alive_device, rom.label(zh)),
            stringResource(R.string.keep_alive_desc) + "\n" + RomKeepAlive.recentsHint(rom.vendor).text(zh))
        RomKeepAlive.kinds(rom.vendor).forEach { kind ->
            // Re-read on every resume so coming back from system settings updates the battery row.
            val status = remember(tick, kind) { KeepAliveLauncher.status(context, kind) }
            val statusText = stringResource(when (status) {
                RomKeepAlive.RowStatus.Exempt -> R.string.keep_alive_exempt
                RomKeepAlive.RowStatus.NotExempt -> R.string.keep_alive_not_exempt
                RomKeepAlive.RowStatus.Unreadable -> R.string.keep_alive_unreadable
                RomKeepAlive.RowStatus.ManualCheck -> R.string.keep_alive_manual_check
            })
            // Vendor switches can't be read, so those rows get no dot: a grey dot read as "off". State is always spelled out in text.
            val dot = when (status) {
                RomKeepAlive.RowStatus.Exempt -> DotKind.Done
                RomKeepAlive.RowStatus.NotExempt -> DotKind.Error
                RomKeepAlive.RowStatus.Unreadable -> DotKind.Warn
                RomKeepAlive.RowStatus.ManualCheck -> null
            }
            SettingsRow(stringResource(when (kind) {
                RomKeepAlive.Kind.AutoStart -> R.string.keep_alive_autostart
                RomKeepAlive.Kind.Background -> R.string.keep_alive_background
                RomKeepAlive.Kind.Battery -> R.string.keep_alive_battery
            }), keepAliveHint(kind, zh) + if (status == RomKeepAlive.RowStatus.Exempt) "" else "\n" + statusText,
                leading = if (dot == null) null else ({ StateDot(dot) }),
                trailing = {
                    if (status == RomKeepAlive.RowStatus.Exempt) Text(statusText, style = DshType.xs13, color = c.labelTertiary)
                    else DButton(stringResource(R.string.keep_alive_open), { KeepAliveLauncher.open(context, kind) }, variant = BtnVariant.Outline, size = BtnSize.Sm)
                })
        }
    }
}

/** The vendor hint, prefixed with "App info" when no vendor screen resolves and App info is what opens. */
@Composable
private fun keepAliveHint(kind: RomKeepAlive.Kind, zh: Boolean): String {
    val context = LocalContext.current
    val vendor = KeepAliveLauncher.rom.vendor
    val hint = RomKeepAlive.hint(vendor, kind).text(zh)
    val direct = remember(kind) { kind == RomKeepAlive.Kind.Battery || KeepAliveLauncher.hasVendorScreen(context, kind) }
    return if (direct || RomKeepAlive.targets(vendor, kind).firstOrNull() == RomKeepAlive.APP_DETAILS) hint
    else stringResource(R.string.keep_alive_via_app_info, hint)
}

/** Notification whitelist: which apps' notifications the agent may read (default none). */
@Composable
fun NotificationAppsScreen(onBack: () -> Unit, vm: SettingsViewModel = hiltViewModel()) {
    val c = Dsh.colors
    val s by vm.settings.collectAsStateWithLifecycle()
    val loaded by vm.installedApps.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.loadInstalledApps() }
    val apps = loaded.orEmpty()
    var q by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().background(c.bgBase).statusBarsPadding().imePadding()) {
        DTopBar(stringResource(R.string.notification_apps), onBack)
        Box(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) { DInput(q, { q = it }, placeholder = stringResource(R.string.search)) }
        if (loaded == null) Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { io.github.jackwener.dsh.core.designsystem.Spinner(20.dp) }
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp).navigationBarsPadding()) {
            items(apps.filter { q.isBlank() || it.first.contains(q, true) || it.second.contains(q, true) }, key = { it.second }) { (label, pkg) ->
                SettingsRow(label, pkg, trailing = { DSwitch(pkg !in s.notificationBlocked, { vm.toggleNotificationApp(pkg) }) })
            }
        }
    }
}

/**
 * First run without a credential (dsh onboarding's model step): whale + 探索未至之境, then the
 * choice — 登录 DeepSeek 账号 (primary; the sign-in dialog and the in-app sign-in screen take over) or 使用 API
 * Key (the key card). Straight into the conversation once either exists.
 */
@Composable
fun Onboarding(showKey: Boolean, onShowKey: (Boolean) -> Unit, onDone: () -> Unit, onThirdParty: () -> Unit = {}, vm: SettingsViewModel = hiltViewModel()) {
    val c = Dsh.colors
    val scope = rememberCoroutineScope()
    val status by vm.keyStatus.collectAsStateWithLifecycle()
    val account = vm.account
    val accountState by account.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var key by remember { mutableStateOf("") }
    LaunchedEffect(accountState.signedIn) { if (accountState.signedIn) onDone() }
    Column(Modifier.fillMaxSize().background(c.bgBase).statusBarsPadding().navigationBarsPadding().imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(48.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            io.github.jackwener.dsh.core.designsystem.Whale(width = 34.dp)
            Spacer(Modifier.width(10.dp))
            Text(stringResource(R.string.hero_title), style = DshType.xl24.copy(fontWeight = androidx.compose.ui.text.font.FontWeight(500)), color = c.labelPrimary)
        }
        Spacer(Modifier.height(12.dp))
        Text(stringResource(R.string.onb_tagline), style = DshType.s14, color = c.labelTertiary, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        Spacer(Modifier.height(32.dp))
        SettingsCard {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.acct_login_title), style = DshType.base16m, color = c.labelPrimary)
                Text(stringResource(R.string.acct_login_desc), style = DshType.xs13, color = c.labelTertiary)
                DButton(stringResource(R.string.onb_sign_in), { account.startSignIn() }, Modifier.fillMaxWidth(), size = BtnSize.Lg,
                    enabled = !accountState.active)
                DButton(stringResource(R.string.onb_use_key), { onShowKey(!showKey) }, Modifier.fillMaxWidth(), variant = BtnVariant.Outline, size = BtnSize.Lg)
                if (showKey) {
                    HDividerSpaced()
                    Text(stringResource(R.string.onb_key_body), style = DshType.xs13, color = c.labelTertiary)
                    DInput(key, { key = it }, placeholder = "sk-…", secret = true, keyboardType = KeyboardType.Password)
                    when (status) {
                        null -> {}
                        "checking" -> Text(stringResource(R.string.key_checking), style = DshType.xxs12, color = c.labelTertiary)
                        else -> Text(stringResource(R.string.key_invalid, status!!), style = DshType.xxs12, color = c.error)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.key_get), Modifier.weight(1f).clip(Radius.sm).clickable { openKeyPage(context) }.padding(vertical = 6.dp),
                            style = DshType.xs13, color = c.link)
                        DButton(stringResource(R.string.continue_), { scope.launch { if (vm.saveKey(key) == null) onDone() } }, enabled = key.isNotBlank() && status != "checking")
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(stringResource(R.string.onb_third_party), Modifier.clip(Radius.sm).clickable(onClick = onThirdParty).padding(8.dp), style = DshType.xs13, color = c.link)
        Spacer(Modifier.height(4.dp))
        Text(stringResource(R.string.onb_disclaimer), style = DshType.xxs12, color = c.labelTertiary, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
}

@Composable
private fun HDividerSpaced() = io.github.jackwener.dsh.core.designsystem.HDivider(Modifier.padding(vertical = 4.dp))

/** Third-party projects linked into this build; the dev build also links Dhizuku s API. */
private val OSS_NOTICE = """
本版使用的第三方开源组件：

· Shizuku（RikkaApps，github.com/RikkaApps/Shizuku）— Apache License 2.0
  内置官方安装包，仅用于一键安装 Shizuku
· Dhizuku API 2.7.0（iamr0s，github.com/iamr0s/Dhizuku）— Apache License 2.0
  设备所有者直连（本版新增，不需要 cli 桥）
· AndroidX / Jetpack Compose / Material 3 — Apache License 2.0
· AndroidX Browser（Custom Tabs）— Apache License 2.0
· Kotlin / kotlinx.coroutines / kotlinx.serialization — Apache License 2.0
· Hilt（Dagger）2.60.1 — Apache License 2.0
· Room 2.8.5 — Apache License 2.0
· OkHttp / Okio — Apache License 2.0
· Coil 3.6.3 — Apache License 2.0
· multiplatform-markdown-renderer 0.46.0（Mike Penz）— Apache License 2.0
· Node.js 24（引擎运行时，随 APK 内置）— MIT License

完整许可证文本见各项目仓库的 LICENSE 文件。
""".trimIndent()


/** 记忆：全局记忆（跨会话）+ 对话记忆（当前/最近会话）。 */
@Composable
private fun MemorySection() {
    val c = Dsh.colors
    val context = androidx.compose.ui.platform.LocalContext.current
    var global by remember { mutableStateOf("") }
    var session by remember { mutableStateOf("") }
    var sessionId by remember { mutableStateOf("") }
    var reload by remember { mutableStateOf(0) }
    LaunchedEffect(reload) {
        global = io.github.jackwener.dsh.core.session.MemoryStore.read(io.github.jackwener.dsh.core.session.MemoryStore.globalFile(context))
        val dir = java.io.File(context.filesDir, "dsh-home/sessions")
        val recent = dir.listFiles()?.filter { it.isDirectory && java.io.File(it, "memory.md").isFile }?.maxByOrNull { it.lastModified() }
        sessionId = recent?.name ?: ""
        session = recent?.let { io.github.jackwener.dsh.core.session.MemoryStore.read(java.io.File(it, "memory.md")) } ?: ""
    }
    Spacer(Modifier.height(8.dp))
    SettingsGroupTitle("记忆")
    SettingsCard {
        SettingsRow("记忆说明", "记忆是模型长期记住的信息：全局记忆跨会话保留（每次对话都可用），对话记忆只在当前对话里有效。模型用 memory_write 写入、memory_read 读取。", stacked = true, divider = false)
    }
    SettingsGroupTitle("全局记忆")
    SettingsCard {
        if (global.isBlank()) SettingsRow("暂无全局记忆", "模型记住的长期偏好/重要事实会出现在这里", stacked = true, divider = false)
        else SettingsRow(global.take(4000), "", stacked = true, divider = false)
    }
    SettingsGroupTitle("对话记忆" + if (sessionId.isNotBlank()) "（最近会话）" else "")
    SettingsCard {
        if (session.isBlank()) SettingsRow("暂无对话记忆", "本对话里模型用 memory_write(scope=session) 写入的内容会出现在这里", stacked = true, divider = false)
        else SettingsRow(session.take(4000), "", stacked = true, divider = false)
    }
}

/** 显示方式：全屏/状态栏 + 屏幕刷新率（重启生效）。 */
@Composable
private fun DisplaySection(vm: SettingsViewModel) {
    val svm = vm
    val c = Dsh.colors
    val context = androidx.compose.ui.platform.LocalContext.current
    val mode by svm.displayMode.collectAsStateWithLifecycle()
    var notice by remember { mutableStateOf<String?>(null) }
    val display = remember {
        runCatching { context.getSystemService(android.content.Context.WINDOW_SERVICE).let { (it as android.view.WindowManager).defaultDisplay } }.getOrNull()
    }
    val hwMax = remember { display?.supportedModes?.maxOfOrNull { Math.round(it.refreshRate) } ?: 60 }
    val sysRate = remember { display?.refreshRate?.let { Math.round(it) } ?: 60 }
    // 当前应用请求的帧率（设置里已保存的，或系统当前）
    val requested by svm.refreshRate.collectAsStateWithLifecycle()
    val current = if (requested > 0) requested else sysRate
    fun apply(rate: Int) {
        // 立即应用（不重启）
        runCatching {
            val act = context as? android.app.Activity
            act?.window?.attributes = act.window.attributes.apply { preferredRefreshRate = rate.toFloat() }
        }
    }
    Spacer(Modifier.height(8.dp))
    // 标题行里的中卡片
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.display_mode_title), Modifier.weight(1f), style = DshType.s14m, color = c.labelPrimary)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ModeCard("全屏模式", mode == "fullscreen", isStatus = false) { svm.setDisplayMode("fullscreen") }
            ModeCard("状态栏模式", mode == "status", isStatus = true) { svm.setDisplayMode("status") }
        }
    }
    Spacer(Modifier.height(14.dp))
    // 刷新率
    Text(stringResource(R.string.screen_refresh_rate), Modifier.padding(horizontal = 16.dp), style = DshType.s14m, color = c.labelPrimary)
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("当前：" + current + " 帧" + (if (requested == 0) "（自动）" else ""), Modifier.weight(1f), style = DshType.xxs12, color = c.labelTertiary)
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf(30, 60, 120, 144, 165, 188).forEach { r ->
                val selected = current == r
                Text(r.toString(), Modifier.clip(RoundedCornerShape(8.dp))
                    .background(if (selected) c.labelPrimary else c.hoverSolid)
                    .clickable {
                        when {
                            r > hwMax -> notice = "超过屏幕可显示的刷新率!"
                                        r == current -> notice = "当前已是 " + r + " 帧"
                            r == 30 -> { svm.setRefreshRate(30); apply(30); notice = "已切换到 30 帧；较低的帧率可能会影响使用体验" }
                            else -> { svm.setRefreshRate(r); apply(r); notice = "已切换到 " + r + " 帧" }
                        }
                    }.padding(horizontal = 12.dp, vertical = 8.dp),
                    style = DshType.s14,
                    color = if (selected) c.labelOnPrimary else c.labelSecondary)
            }
        }
    }
    notice?.let {
        Text(it, Modifier.padding(horizontal = 16.dp, vertical = 6.dp), style = DshType.xxs12,
            color = if (it.startsWith("超过") || it.startsWith("系统不允许")) c.error else c.labelSecondary)
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.End) {
        if (notice?.startsWith("已切换到") == true) Text("可能需要重启应用才能生效", style = DshType.xxs12, color = c.labelTertiary)
    }
}

/** 显示方式小卡片：全屏 = 灰屏 + 边框；状态栏 = 灰屏 + 顶部横条。 */
@Composable
private fun ModeCard(label: String, selected: Boolean, isStatus: Boolean, onClick: () -> Unit) {
    val c = Dsh.colors
    Column(Modifier.clip(RoundedCornerShape(10.dp))
        .border(2.dp, if (selected) c.info else c.borderL2, RoundedCornerShape(10.dp))
        .clickable { onClick() }.padding(horizontal = 22.dp, vertical = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        // 自绘图标：灰色小屏幕（状态栏模式多一条顶部横条）
        Column(Modifier.width(52.dp).height(36.dp).clip(RoundedCornerShape(5.dp)).background(c.hoverSolid)) {
            if (isStatus) {
                Box(Modifier.fillMaxWidth().height(8.dp).background(c.labelTertiary))
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(label, style = DshType.s14, color = if (selected) c.info else c.labelSecondary)
    }
}


/** 显示方式的大卡片（左右并排，点击切换）。 */
@Composable
private fun DisplayCard(label: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val c = Dsh.colors
    Column(modifier.clip(RoundedCornerShape(14.dp))
        .border(if (selected) 2.dp else 1.dp, if (selected) c.info else c.borderL2, RoundedCornerShape(14.dp))
        .clickable { onClick() }.padding(vertical = 18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        androidx.compose.material3.Icon(androidx.compose.ui.res.painterResource(R.drawable.dsw_fullscreen_outline), null,
            Modifier.size(36.dp), tint = if (selected) c.info else c.labelTertiary)
        Spacer(Modifier.height(8.dp))
        Text(label, style = DshType.s14m, color = if (selected) c.info else c.labelPrimary)
    }
}
