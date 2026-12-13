package io.github.jackwener.dsh

import android.content.Intent
import kotlinx.coroutines.flow.first
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.github.jackwener.dsh.core.platform.Browser
import io.github.jackwener.dsh.feature.account.SignInRouting
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.rememberNavController
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.jackwener.dsh.core.account.AccountRepository
import io.github.jackwener.dsh.core.data.SecretStore
import io.github.jackwener.dsh.feature.account.AccountToastHost
import io.github.jackwener.dsh.feature.account.LocalAccount
import io.github.jackwener.dsh.feature.account.SignInDialog
import androidx.compose.runtime.CompositionLocalProvider
import io.github.jackwener.dsh.core.data.SettingsRepository
import io.github.jackwener.dsh.core.data.ThemeMode
import io.github.jackwener.dsh.core.designsystem.Dsh
import io.github.jackwener.dsh.core.designsystem.DshTheme
import io.github.jackwener.dsh.feature.conversation.HomeViewModel
import io.github.jackwener.dsh.feature.settings.SettingsSection
import io.github.jackwener.dsh.core.account.PlatformPage
import io.github.jackwener.dsh.nav.HomeRoute
import io.github.jackwener.dsh.nav.OnboardingKeyRoute
import io.github.jackwener.dsh.nav.PlatformWebRoute
import io.github.jackwener.dsh.nav.dshGraph
import io.github.jackwener.dsh.nav.onboardingOnStack
import io.github.jackwener.dsh.nav.startOnboarding
import io.github.jackwener.dsh.nav.toHome
import io.github.jackwener.dsh.service.TapTargets
import io.github.jackwener.dsh.nav.openSettings
import androidx.navigation.NavHostController
import androidx.navigation.NavDestination.Companion.hasRoute
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import androidx.lifecycle.lifecycleScope
import javax.inject.Inject

@HiltViewModel
class MainViewModel @Inject constructor(settings: SettingsRepository, secrets: SecretStore, account: AccountRepository) : ViewModel() {
    private val deepSeek = secrets.read() != null || account.signedIn
    /** null = still loading (keeps the splash up). Second: a model credential exists — an API key, a
     *  DeepSeek account login (cached from the engine), or an enabled third-party provider. */
    val boot = settings.settings.map { it.theme to (deepSeek || it.providers.any { p -> p.enabled }) }.stateIn(viewModelScope, SharingStarted.Eagerly, null)
}

/**
 * The app opens straight into the conversation (dsh home). Onboarding is only the credential
 * choice when there is none (dsh: 登录 DeepSeek 账号 / 使用 API Key); everything else (Android
 * permissions) is asked just in time from the composer slot.
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @Inject lateinit var account: AccountRepository
    @Inject lateinit var extensions: io.github.jackwener.dsh.core.extensions.ExtensionsRepository
    @Inject lateinit var updater: io.github.jackwener.dsh.core.update.AppUpdater
    @Inject lateinit var sessions: io.github.jackwener.dsh.core.session.SessionStore
    @Inject lateinit var displaySettings: io.github.jackwener.dsh.core.data.SettingsRepository
    private var pendingSession by mutableStateOf<String?>(null)
    /** EXTRA_NEW_SESSION (the 新会话 app shortcut): home on a new conversation. */
    private var pendingNew by mutableStateOf(false)
    /** 当前显示方式是否全屏（决定右上角时钟是否显示）。 */
    private var fullscreenMode by mutableStateOf(false)
    /** Settings section to open (EXTRA_SECTION, e.g. the quick panel's 登录 / 添加 API Key / 打开自检). */
    private var pendingSection by mutableStateOf<String?>(null)
    private var navReady by mutableStateOf(false)

    /** Android 10–12: the in-app language (AppLanguage); 13+ does it itself. */
    override fun attachBaseContext(newBase: android.content.Context) = super.attachBaseContext(io.github.jackwener.dsh.core.platform.AppLanguage.wrap(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        val splash = installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // 显示方式与刷新率来自设置（默认状态栏模式 + 自动刷新率；改动后重启生效）
        lifecycleScope.launch {
            val mode = runCatching { displaySettings.displayMode.first() }.getOrDefault("status")
            val rate = runCatching { displaySettings.refreshRate.first() }.getOrDefault(0)
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
            val ctl = androidx.core.view.WindowInsetsControllerCompat(window, window.decorView)
            ctl.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            fullscreenMode = mode == "fullscreen"
            if (mode == "fullscreen") {
                ctl.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                window.decorView.post { ctl.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars()) }
            } else {
                ctl.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            }
            if (rate > 0) {
                window.attributes = window.attributes.apply { preferredRefreshRate = rate.toFloat() }
            }
        }
        // Only for a fresh launch: after recreation (rotation, theme) the user may have moved on.
        if (savedInstanceState == null) {
            pendingSession = sessionOf(intent)
            pendingSection = intent.getStringExtra(EXTRA_SECTION)
            pendingNew = intent.getBooleanExtra(EXTRA_NEW_SESSION, false)
        }
        handleAppLink(intent)
        if (savedInstanceState == null) handleExtensionShare(intent)
        setContent {
            val vm: MainViewModel = hiltViewModel()
            val boot by vm.boot.collectAsStateWithLifecycle()
            val theme = boot?.first
            // Until the theme is known and the first page chosen (home / onboarding).
            splash.setKeepOnScreenCondition { theme == null || !navReady }
            DshTheme(theme ?: ThemeMode.System) {
                val c = Dsh.colors
                LaunchedEffect(c.isDark) { account.darkTheme = c.isDark }
                // 用浏览器登录 (#49): the authorization page in a Custom Tab on top of this task.
                LaunchedEffect(c.isDark) {
                    repeatOnLifecycle(Lifecycle.State.STARTED) {
                        account.browserRequests.collect { url ->
                            if (!Browser.openSignIn(this@MainActivity, url, c.isDark, c.bgBase.toArgb())) {
                                Toast.makeText(this@MainActivity, R.string.web_no_browser, Toast.LENGTH_LONG).show()
                                account.onBrowserUnavailable(url)
                            }
                        }
                    }
                }
                // Platform pages (sign-in, 充值, 用量): a destination of their own (PlatformPageSync).
                val platformPage by account.page.collectAsStateWithLifecycle()
                CompositionLocalProvider(LocalAccount provides account) {
                    Box(Modifier.fillMaxSize().background(c.bgBase)) {
                        boot?.let { AppNav(it.second, platformPage) }
                        AccountToastHost(account)
                        // The update prompt (AppUpdater), over whatever page is showing.
                        io.github.jackwener.dsh.feature.update.UpdateHost(updater, onUpdate = { updater.startDownload() })
                        TermuxBanner()
                        if (fullscreenMode) ClockChip()
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingSession = sessionOf(intent)
        pendingSection = intent.getStringExtra(EXTRA_SECTION)
        pendingNew = intent.getBooleanExtra(EXTRA_NEW_SESSION, false)
        handleAppLink(intent)
        handleExtensionShare(intent)
    }

    /** The conversation to show: EXTRA_SESSION, or for EXTRA_OPEN_RUNNING the one running / waiting now (null: leave the page as it is). */
    private fun sessionOf(intent: Intent): String? =
        intent.getStringExtra(EXTRA_SESSION) ?: if (intent.getBooleanExtra(EXTRA_OPEN_RUNNING, false)) TapTargets.running(sessions.status.value) else null

    /**
     * 分享 → 安装为 DSH 扩展 (the `.ExtensionInstall` alias): copy a shared file into the app (the
     * share grant ends with this activity), then open 设置 → 扩展, which starts the install / import.
     */
    private fun handleExtensionShare(intent: Intent?) {
        if (intent?.component?.className?.endsWith(".ExtensionInstall") != true) return
        @Suppress("DEPRECATION")
        val stream = (intent.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM)) ?: intent.data?.takeIf { it.scheme == "content" || it.scheme == "file" }
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()
        if (stream == null && text.isNullOrEmpty()) return
        lifecycleScope.launch {
            val input = if (stream != null) runCatching { extensions.stage(stream).path }.getOrNull() else text
            if (input != null) { extensions.pendingInput.value = input; pendingSection = SettingsSection.Extensions.name }
        }
    }

    /**
     * `dsh-android://account/login?result=…` from the engine's sign-in completion page when it was
     * opened in a browser (用浏览器登录's Custom Tab, or the copied sign-in link); the in-app
     * screen intercepts it itself.
     */
    private fun handleAppLink(intent: Intent?) {
        if (SignInRouting.isCallback(intent?.data)) account.onSignInReturned()
    }

    /**
     * The page tree (nav.DshNavGraph), home as the fixed start. Settings links from outside the tree
     * (EXTRA_SECTION, share, the sign-in dialog) use nav.openSettings: home → 设置 → section.
     */
    @Composable
    private fun AppNav(hasCredentials: Boolean, platformPage: PlatformPage?) {
        val nav = rememberNavController()
        val home: HomeViewModel = hiltViewModel()
        val accountState by account.state.collectAsStateWithLifecycle()
        // Home is the fixed start; without a credential the first launch goes to onboarding (once, not after recreation).
        var routed by rememberSaveable { mutableStateOf(false) }
        // First, so the links below already see onboarding.
        LaunchedEffect(Unit) {
            if (!routed && !hasCredentials) nav.startOnboarding()
            routed = true; navReady = true
        }
        LaunchedEffect(pendingSession) {
            // Never a plugin's background session (#43; e.g. an old notification of one): home stays as it is.
            pendingSession?.let { id -> if (!sessions.isForeign(id)) home.open(id); nav.toHome(); pendingSession = null }
        }
        LaunchedEffect(pendingNew) {
            if (pendingNew) { home.newSession(null); nav.toHome(); pendingNew = false }
        }
        LaunchedEffect(pendingSection) {
            // Ignored during onboarding (home is not on the stack yet), as before.
            pendingSection?.let { sec -> pendingSection = null; nav.openSettings(sec) }
        }
        PlatformPageSync(nav, platformPage)
        // The dialog is a window of its own: hidden while the Platform screen is up.
        if (accountState.loginVisible && platformPage == null) SignInDialog(account, onUseApiKey = {
            if (nav.onboardingOnStack()) nav.navigate(OnboardingKeyRoute) { launchSingleTop = true } else nav.openSettings(SettingsSection.Model.name)
        })
        NavHost(nav, startDestination = HomeRoute,
        enterTransition = { androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(240)) + androidx.compose.animation.slideInHorizontally(androidx.compose.animation.core.tween(240), initialOffsetX = { it / 20 }) },
        exitTransition = { androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(200)) },
        popEnterTransition = { androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(240)) },
        popExitTransition = { androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(200)) + androidx.compose.animation.slideOutHorizontally(androidx.compose.animation.core.tween(240), targetOffsetX = { it / 20 }) }) {
            dshGraph(nav) { home }
        }
    }

    /**
     * AccountRepository.page (sign-in, 充值, 用量) ⇄ the PlatformWebRoute destination: a page pushes
     * it over the current one, closing the page pops it, and Back popping it closes the page.
     */
    @Composable
    private fun PlatformPageSync(nav: NavHostController, page: PlatformPage?) {
        val stack by nav.currentBackStack.collectAsStateWithLifecycle()
        val shown = stack.any { it.destination.hasRoute(PlatformWebRoute::class) }
        var pushed by remember { mutableStateOf(false) }
        LaunchedEffect(page != null, shown) {
            when {
                page != null && shown -> pushed = true
                page != null && !pushed -> nav.navigate(PlatformWebRoute) { launchSingleTop = true }
                page != null -> { pushed = false; account.closePage() }
                shown -> { pushed = false; nav.popBackStack(PlatformWebRoute, inclusive = true) }
                else -> pushed = false
            }
        }
    }

    companion object {
        const val EXTRA_SESSION = "session"
        /** A SettingsSection name to open on arrival. */
        const val EXTRA_SECTION = "settings_section"
        /** The ongoing notifications' tap (Notifications.openRunning): the conversation running at tap time. */
        const val EXTRA_OPEN_RUNNING = "open_running"
        /** Open home on a new conversation (the 新会话 app shortcut). */
        const val EXTRA_NEW_SESSION = "new_session"
    }
}


/** 顶部横幅：内置 Linux(Termux) 环境下载进度 / 失败原因；完成或未开始时隐藏。 */
@androidx.compose.runtime.Composable
private fun TermuxBanner() {
    val st by io.github.jackwener.dsh.core.platform.TermuxEnv.state.collectAsStateWithLifecycle()
    val c = io.github.jackwener.dsh.core.designsystem.Dsh.colors
    val ctx = androidx.compose.ui.platform.LocalContext.current
    when (val v = st) {
        is io.github.jackwener.dsh.core.platform.TermuxEnv.State.Downloading -> {
            val pct = if (v.total > 0) (v.done * 100 / v.total).coerceIn(0, 100).toInt() else 0
            val frac = if (v.total > 0) (v.done.toFloat() / v.total).coerceIn(0f, 1f) else 0f
            androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxWidth().statusBarsPadding()
                .padding(horizontal = 12.dp).padding(top = 6.dp)) {
                androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.fillMaxWidth()
                    .clip(androidx.compose.foundation.shape.RoundedCornerShape(14.dp))
                    .background(c.bgLayer1)
                    .border(1.dp, c.borderL1, androidx.compose.foundation.shape.RoundedCornerShape(14.dp))
                    .padding(horizontal = 14.dp, vertical = 12.dp)) {
                    androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        androidx.compose.material3.CircularProgressIndicator(
                            modifier = androidx.compose.ui.Modifier.size(16.dp), strokeWidth = 2.dp, color = c.info)
                        androidx.compose.foundation.layout.Spacer(androidx.compose.ui.Modifier.width(10.dp))
                        androidx.compose.material3.Text("正在准备 Linux 环境", androidx.compose.ui.Modifier.weight(1f),
                            style = io.github.jackwener.dsh.core.designsystem.DshType.s14m, color = c.labelPrimary)
                        androidx.compose.material3.Text(pct.toString() + "%",
                            style = io.github.jackwener.dsh.core.designsystem.DshType.s14m, color = c.info)
                    }
                    androidx.compose.foundation.layout.Spacer(androidx.compose.ui.Modifier.height(8.dp))
                    androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxWidth().height(6.dp)
                        .clip(androidx.compose.foundation.shape.CircleShape).background(c.borderL2)) {
                        androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxWidth(frac).height(6.dp)
                            .clip(androidx.compose.foundation.shape.CircleShape).background(c.info))
                    }
                    androidx.compose.foundation.layout.Spacer(androidx.compose.ui.Modifier.height(6.dp))
                    androidx.compose.material3.Text(v.label + " " + (v.done / 1024 / 1024) + "MB / " + (if (v.total > 0) (v.total / 1024 / 1024).toString() else "?") + "MB",
                        style = io.github.jackwener.dsh.core.designsystem.DshType.xxs12, color = c.labelTertiary)
                }
            }
        }
        is io.github.jackwener.dsh.core.platform.TermuxEnv.State.Failed -> androidx.compose.foundation.layout.Box(
            androidx.compose.ui.Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 12.dp).padding(top = 6.dp)) {
            androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.fillMaxWidth()
                .clip(androidx.compose.foundation.shape.RoundedCornerShape(14.dp))
                .background(c.error.copy(alpha = 0.08f))
                .border(1.dp, c.error.copy(alpha = 0.4f), androidx.compose.foundation.shape.RoundedCornerShape(14.dp))
                .padding(horizontal = 14.dp, vertical = 12.dp)) {
                androidx.compose.material3.Text("Linux 环境下载失败", style = io.github.jackwener.dsh.core.designsystem.DshType.s14m, color = c.error)
                androidx.compose.foundation.layout.Spacer(androidx.compose.ui.Modifier.height(4.dp))
                androidx.compose.material3.Text(v.reason, style = io.github.jackwener.dsh.core.designsystem.DshType.xxs12, color = c.labelSecondary)
                androidx.compose.foundation.layout.Spacer(androidx.compose.ui.Modifier.height(8.dp))
                androidx.compose.foundation.layout.Row {
                    io.github.jackwener.dsh.core.designsystem.DButton("重试", {
                        io.github.jackwener.dsh.core.platform.TermuxEnv.ensure(ctx.applicationContext)
                    }, variant = io.github.jackwener.dsh.core.designsystem.BtnVariant.Outline,
                        size = io.github.jackwener.dsh.core.designsystem.BtnSize.Sm)
                }
            }
        }
        else -> {}
    }
}


/** 右上角时钟：12 小时制（上午/下午），每 30 秒刷新。 */
@androidx.compose.runtime.Composable
private fun ClockChip() {
    val now by androidx.compose.runtime.produceState(System.currentTimeMillis()) {
        while (true) {
            value = System.currentTimeMillis()
            kotlinx.coroutines.delay(30_000)
        }
    }
    val fmt = androidx.compose.runtime.remember { java.text.SimpleDateFormat("h:mm a", java.util.Locale.CHINA) }
    androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxWidth()
        .padding(end = 12.dp, top = 4.dp), contentAlignment = androidx.compose.ui.Alignment.TopEnd) {
        androidx.compose.material3.Text(fmt.format(java.util.Date(now)),
            style = io.github.jackwener.dsh.core.designsystem.DshType.xs13,
            color = io.github.jackwener.dsh.core.designsystem.Dsh.colors.labelTertiary)
    }
}
