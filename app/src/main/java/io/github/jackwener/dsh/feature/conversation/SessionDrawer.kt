package io.github.jackwener.dsh.feature.conversation

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.jackwener.dsh.R
import io.github.jackwener.dsh.core.data.SessionEntity
import io.github.jackwener.dsh.core.designsystem.BtnVariant
import io.github.jackwener.dsh.core.designsystem.DButton
import io.github.jackwener.dsh.core.designsystem.DDialog
import io.github.jackwener.dsh.core.designsystem.DIcon
import io.github.jackwener.dsh.core.designsystem.DInput
import io.github.jackwener.dsh.core.designsystem.DMenu
import io.github.jackwener.dsh.core.designsystem.Dsh
import io.github.jackwener.dsh.core.designsystem.DshType
import io.github.jackwener.dsh.core.designsystem.EmptyNote
import io.github.jackwener.dsh.core.designsystem.Fmt
import io.github.jackwener.dsh.core.designsystem.IconBtn
import io.github.jackwener.dsh.core.designsystem.MenuDivider
import io.github.jackwener.dsh.core.designsystem.MenuItem
import io.github.jackwener.dsh.core.designsystem.MenuSectionTitle
import io.github.jackwener.dsh.core.designsystem.Radius
import io.github.jackwener.dsh.core.designsystem.Spinner
import io.github.jackwener.dsh.core.designsystem.Wordmark
import io.github.jackwener.dsh.core.designsystem.pressable
import io.github.jackwener.dsh.core.session.RowStatus
import kotlinx.coroutines.delay

/** dsh left sidebar as a phone drawer: brand, 新会话, 自动化任务, flat session list (last updated), account footer. */
@Composable
fun SessionDrawer(
    sessions: List<SessionEntity>,
    status: Map<String, RowStatus>,
    currentId: String,
    onNew: () -> Unit,
    onOpen: (String) -> Unit,
    onAutomation: () -> Unit,
    /** Opens Settings, optionally at a section (SettingsSection name). */
    onSettings: (String?) -> Unit,
    /** 打开回收站（删除的会话先放这里）。 */
    onRecycleBin: () -> Unit,
    onClose: () -> Unit,
    onRename: (String, String) -> Unit,
    onPin: (String, Boolean) -> Unit,
    /** Sidebar content search: conversations with matching message snippets. */
    searchHits: List<io.github.jackwener.dsh.core.session.SessionStore.SessionSearchHit> = emptyList(),
    onSearch: (String) -> Unit = {},
    /** 修改 DSH 本身: opens the fixed, title-locked DSH 修改 conversation. */
    onDshModify: () -> Unit,
    /** 免打扰 on / off (#43). */
    onMute: (String, Boolean) -> Unit,
    onDelete: (String) -> Unit,
) {
    val c = Dsh.colors
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var expandedHits by remember { mutableStateOf(setOf<String>()) }
    LaunchedEffect(query) {
        if (query.isBlank()) onSearch("") else { delay(300); onSearch(query) }
    }
    LaunchedEffect(Unit) { while (true) { delay(30_000); now = System.currentTimeMillis() } }
    // Every conversation is listed; archived and active alike.
    val shown = sessions.filter { it.id != io.github.jackwener.dsh.core.model.SessionModes.DSH_MODIFY_ID && (query.isBlank() || it.title.contains(query, ignoreCase = true)) }

    Column(Modifier.fillMaxHeight().background(c.sidebar).statusBarsPadding().navigationBarsPadding().padding(horizontal = 12.dp, vertical = 6.dp)) {
        Row(Modifier.fillMaxWidth().height(56.dp).padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Wordmark(Modifier.weight(1f).pressable({ onNew() }, Radius.sm))
            // 构建 DSH 本身: the fixed conversation only reachable here (wrench icon).
            IconBtn(R.drawable.dsw_wrench_outline, onDshModify, size = 40.dp, iconSize = 18.dp, tint = c.labelSecondary,
                contentDescription = "DSH构建")
            IconBtn(R.drawable.dsw_panel_left_outline, onClose, contentDescription = stringResource(R.string.collapse_sidebar))
        }
        Row(Modifier.padding(horizontal = 2.dp).padding(bottom = 12.dp).fillMaxWidth().height(40.dp).clip(Radius.md).background(c.hoverSolid).pressable(onNew, Radius.md),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
            DIcon(R.drawable.dsw_new_chat_outline, size = 14.dp, tint = c.labelPrimary)
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.new_session), style = DshType.s14, color = c.labelPrimary)
        }
        PanelEntry(R.drawable.dsw_clock_outline, stringResource(R.string.automation), onAutomation)
        PanelEntry(R.drawable.dsw_shield_outline, stringResource(R.string.drawer_permissions)) { onSettings("Phone") }
        PanelEntry(R.drawable.dsw_trash_outline, "回收站") { onRecycleBin() }
        Row(Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(start = 8.dp, top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.sessions), Modifier.weight(1f), style = DshType.xs13m, color = c.labelTertiary)
            IconBtn(R.drawable.dsw_search_outline, { searching = !searching; if (!searching) query = "" }, size = 40.dp, iconSize = 14.dp, tint = c.labelTertiary,
                contentDescription = stringResource(R.string.search_sessions))
        }
        if (searching) Box(Modifier.padding(horizontal = 2.dp, vertical = 4.dp)) { DInput(query, { query = it }, placeholder = "搜索内容", minHeight = 34.dp) }
        if (query.isNotBlank()) {
            // Content search: a conversation per row; tap to unfold the matching messages.
            LazyColumn(Modifier.weight(1f)) {
                if (searchHits.isEmpty()) item { Box(Modifier.fillMaxWidth().padding(top = 64.dp), contentAlignment = Alignment.Center) { Text("搜索无结果", style = DshType.s14, color = c.labelTertiary) } }
                searchHits.forEach { hit ->
                    item(key = "hit/" + hit.sessionId) {
                        Column {
                            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).clip(Radius.md).pressable({ expandedHits = if (hit.sessionId in expandedHits) expandedHits - hit.sessionId else expandedHits + hit.sessionId }, Radius.md).padding(horizontal = 8.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Text(hit.title, Modifier.weight(1f), style = DshType.s14, color = c.labelPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(stringResource(R.string.search_hits, hit.snippets.size), style = DshType.tiny10, color = c.labelTertiary)
                            }
                            if (hit.sessionId in expandedHits) {
                                hit.snippets.forEach { snip ->
                                    // 去掉 markdown 符号；字号放大；右侧「位置」跳到该会话
                                    val clean = snip.text.replace(Regex("[*#`>\\[\\]|~_]"), "").trim()
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (snip.fromModel) Arrangement.End else Arrangement.Start,
                                        verticalAlignment = Alignment.CenterVertically) {
                                        Text(clean, Modifier.weight(1f, fill = false).clip(Radius.md).background(if (snip.fromModel) c.bgLayer1 else c.hoverSolid)
                                            .padding(horizontal = 8.dp, vertical = 4.dp),
                                            style = DshType.s14, color = c.labelSecondary, maxLines = 3, overflow = TextOverflow.Ellipsis,
                                            textAlign = if (snip.fromModel) androidx.compose.ui.text.style.TextAlign.End else androidx.compose.ui.text.style.TextAlign.Start)
                                        Text("位置", Modifier.padding(start = 6.dp).clickable { onOpen(hit.sessionId) },
                                            style = DshType.xxs12, color = c.link)
                                    }
                                    Spacer(Modifier.height(2.dp))
                                }
                            }
                        }
                    }
                }
            }
        } else {
            LazyColumn(Modifier.weight(1f)) {
                if (shown.isEmpty()) item { EmptyNote(stringResource(R.string.no_sessions)) }
                items(shown, key = { it.id }) { s ->
                    SessionRow(s, status[s.id] ?: RowStatus.Idle, s.id == currentId, now, { onOpen(s.id) }, onRename, onPin, onMute, onDelete)
                }
            }
        }
        // dsh sidebar footer: the account launcher (avatar + name, or 更多 before sign-in) owns 设置.
        val account = io.github.jackwener.dsh.feature.account.LocalAccount.current
        if (account != null) Box(Modifier.padding(top = 4.dp)) { io.github.jackwener.dsh.feature.account.DrawerAccountRow(account) { onSettings(null) } }
        else PanelEntry(R.drawable.dsw_settings_outline, stringResource(R.string.settings)) { onSettings(null) }
    }
}

@Composable
private fun PanelEntry(@DrawableRes icon: Int, label: String, onClick: () -> Unit) {
    val c = Dsh.colors
    Row(Modifier.fillMaxWidth().heightIn(min = 40.dp).pressable(onClick, Radius.md).padding(horizontal = 8.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DIcon(icon, size = 16.dp, tint = c.labelSecondary)
        Text(label, style = DshType.s14, color = c.labelPrimary)
    }
}

@Composable
private fun SessionRow(
    s: SessionEntity, st: RowStatus, selected: Boolean, now: Long, onClick: () -> Unit,
    onRename: (String, String) -> Unit, onPin: (String, Boolean) -> Unit, onMute: (String, Boolean) -> Unit,
    onDelete: (String) -> Unit,
) {
    val c = Dsh.colors
    val context = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    Box {
        Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).clip(Radius.md).background(if (selected) c.sidebarActive else androidx.compose.ui.graphics.Color.Transparent)
            .pressable(onClick, Radius.md, onLongClick = { menu = true }).padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) {
                when {
                    st == RowStatus.Approval -> Box(Modifier.size(6.dp).clip(CircleShape).background(c.warn))
                    st == RowStatus.Question -> Box(Modifier.size(6.dp).clip(CircleShape).background(c.business))
                    st == RowStatus.Running -> Spinner(12.dp, c.labelTertiary)
                    s.unread -> Box(Modifier.size(6.dp).clip(CircleShape).background(c.business))
                    s.pinned -> DIcon(R.drawable.dsw_pin_outline, size = 12.dp, tint = c.labelCaption)
                }
            }
            Spacer(Modifier.width(6.dp))
            Text(s.title.ifBlank { stringResource(R.string.untitled) }, Modifier.weight(1f), style = DshType.s14.copy(lineHeight = DshType.xs13.lineHeight),
                color = if (s.archived) c.labelCaption else c.labelPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.width(8.dp))
            if (s.muted) {
                DIcon(R.drawable.dsw_bell_off_outline, size = 12.dp, tint = c.labelCaption, contentDescription = stringResource(R.string.session_muted))
                Spacer(Modifier.width(4.dp))
            }
            val trailing = when (st) {
                RowStatus.Approval -> stringResource(R.string.row_approval)
                RowStatus.Question -> stringResource(R.string.row_answer)
                else -> Fmt.relative(context, s.updatedAt, now)
            }
            Text(trailing, style = DshType.tiny10, color = if (st == RowStatus.Approval) c.warnLabel else c.labelTertiary, maxLines = 1)
            // Explicit "…" (spec §1.2): rename / pin / archive / delete are not long-press-only.
            IconBtn(R.drawable.dsw_ellipsis_outline, { menu = true }, size = 36.dp, iconSize = 14.dp, tint = c.labelTertiary,
                contentDescription = stringResource(R.string.more_actions))
        }
        DMenu(menu, { menu = false }) {
            MenuItem(stringResource(if (s.pinned) R.string.unpin_session else R.string.pin_session), { menu = false; onPin(s.id, !s.pinned) }, R.drawable.dsw_pin_outline)
            MenuItem(stringResource(R.string.rename), { menu = false; renaming = true }, R.drawable.dsw_edit_outline)
            MenuDivider()
            MenuItem(stringResource(R.string.delete_session), { menu = false; deleting = true }, R.drawable.dsw_trash_outline, danger = true)
        }
    }
    if (renaming) {
        var title by remember { mutableStateOf(s.title) }
        DDialog({ renaming = false }, stringResource(R.string.rename), buttons = {
            DButton(stringResource(R.string.cancel), { renaming = false }, variant = BtnVariant.Outline)
            DButton(stringResource(R.string.save), { renaming = false; onRename(s.id, title.trim()) }, enabled = title.isNotBlank())
        }) { DInput(title, { title = it }) }
    }
    if (deleting) DDialog({ deleting = false }, "移入回收站？", buttons = {
        DButton(stringResource(R.string.cancel), { deleting = false }, variant = BtnVariant.Outline)
        DButton("移入回收站", { deleting = false; onDelete(s.id) }, variant = BtnVariant.Danger)
    }) { Text(stringResource(R.string.delete_session_body), style = DshType.s14, color = c.labelSecondary) }
}
