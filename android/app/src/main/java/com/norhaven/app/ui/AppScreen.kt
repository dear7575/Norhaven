package com.norhaven.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.indication
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.norhaven.app.AppIcon
import com.norhaven.app.AppModel
import com.norhaven.app.HubModel
import com.norhaven.app.Module
import com.norhaven.app.SettingsPage
import com.norhaven.app.Tab
import com.norhaven.app.data.Mail
import com.norhaven.app.data.plain
import com.norhaven.app.data.StoreKind
import com.norhaven.app.data.prettyCode
import com.norhaven.app.data.shortTime
import com.norhaven.app.notify.Push
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.launch

/** 系统授权情况，每次回到 App 时更新。 */
@Immutable
data class SystemState(
    val notificationsAllowed: Boolean = true,
    val backgroundAllowed: Boolean = true,
    val canLock: Boolean = true,
    val islandSupported: Boolean = true,
    val islandAllowed: Boolean = true,
)

@Composable
fun AppScreen(
    model: AppModel,
    system: SystemState,
    theme: String,
    onTheme: (String) -> Unit,
    onUnlock: () -> Unit,
    onFingerprint: (Boolean, () -> Unit) -> Unit,
    onIcon: (AppIcon) -> Unit,
    onAllowNotifications: () -> Unit,
    onAllowBackground: () -> Unit,
    onAllowIsland: () -> Unit,
) {
    val openRow = remember { mutableStateOf<Any?>(null) }
    // 锁定时页面会拿掉，先记下填到一半的内容和看到的位置，解锁后接着来。
    val kept = rememberSaveableStateHolder()
    val lists = remember(model.session == null) { Tab.entries.associateWith { LazyListState() } }
    LaunchedEffect(model.session == null) { if (model.session == null) kept.removeState(KEPT) }
    CompositionLocalProvider(LocalFeelOn provides model.feelOn, LocalOpenRow provides openRow, LocalAppIcon provides model.icon) {
        Surface(Modifier.fillMaxSize(), color = palette.page, contentColor = palette.text) {
            Box(Modifier.fillMaxSize()) {
                when {
                    model.session == null -> LoginScreen(model)
                    model.locked -> LockScreen(onUnlock)
                    model.wall -> WallScreen(model)
                    else -> kept.SaveableStateProvider(KEPT) {
                        Main(model, system, lists) {
                            SettingsScreen(model, system, theme, onTheme, onFingerprint, onIcon, onAllowNotifications, onAllowBackground, onAllowIsland)
                        }
                    }
                }
                if (model.session != null && !model.locked && !model.wall) UndoBar(model.undo, if (model.dockTabs.size > 1 || model.mail.detail != null) 68.dp else 6.dp, model::cancelUndo)
                Toast(model.toast)
            }
        }
    }
}

private const val KEPT = "main"

/** [keys] 变了才执行，刚显示时不执行。 */
@Composable
private fun OnChange(vararg keys: Any?, action: () -> Unit) {
    val seen = remember { mutableListOf(*keys) }
    LaunchedEffect(*keys) {
        if (seen == keys.toList()) return@LaunchedEffect
        seen.clear()
        seen.addAll(keys)
        action()
    }
}

@Composable
private fun LockScreen(onUnlock: () -> Unit) = Column(
    Modifier.fillMaxSize().padding(40.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
) {
    BrandMark(72.dp)
    Label("Norhaven 已锁定", Type.title)
    AppButton("解锁", Modifier.widthIn(min = 160.dp), ButtonKind.SOLID, onClick = onUnlock)
}

private enum class Creating { MAIL, DUCK, MAILBOX, SITE, SUB, NODE, UPLOAD }

@Composable
private fun Main(model: AppModel, system: SystemState, lists: Map<Tab, LazyListState>, settings: @Composable () -> Unit) {
    var creating by rememberSaveable { mutableStateOf<Creating?>(null) }
    var managing by rememberSaveable { mutableStateOf(false) }
    var switching by rememberSaveable { mutableStateOf(false) }
    // 正在哪个页面里搜索；换到别的页面就结束。
    var searchIn by rememberSaveable { mutableStateOf<Tab?>(null) }
    val searching = searchIn != null
    val tab = model.tab
    val list = lists.getValue(tab)
    val work = rememberCoroutineScope()

    val hub = model.hub
    // 换了查看范围就回到顶部；只切换页面时保留原来的位置。
    OnChange(model.mail.scope, model.mail.keyword) { lists.getValue(Tab.INBOX).requestScrollToItem(0) }
    OnChange(model.mail.duckAccount, model.mail.duckKeyword) { lists.getValue(Tab.DUCK).requestScrollToItem(0) }
    OnChange(model.panel.mailpit.view) { lists.getValue(Tab.PIT_INBOX).requestScrollToItem(0) }
    OnChange(hub.group, hub.area, hub.onlyOffline, hub.sort, hub.nodeKeyword) { lists.getValue(Tab.KOMARI).requestScrollToItem(0) }
    OnChange(hub.filter, hub.keyword) { lists.getValue(Tab.NOTICES).requestScrollToItem(0) }
    OnChange(model.panel.service?.id) { lists.forEach { (tab, list) -> if (tab.outside) list.requestScrollToItem(0) } }
    // “监测”和“设置”管理的是哪个 Komari；有几个时默认第一个。
    LaunchedEffect(tab.kind, hub.admins.map { it.id }) {
        if (tab.kind == Module.KOMARI && hub.admins.isNotEmpty() && hub.admins.none { it.id == model.panel.service?.id }) model.panel.open(hub.admins.first())
    }
    LaunchedEffect(tab == Tab.HOME) { if (tab == Tab.HOME) model.board.load() }
    // 看节点时跟着实时变化，其他页面隔久一些。
    val watching = tab == Tab.KOMARI || tab == Tab.MAP || hub.openNode != null
    Repeat(watching, model.nodeSeconds, everyMs = if (watching) model.nodeSeconds * 1_000L else 30_000) { hub.loadServices() }
    LaunchedEffect(tab) {
        if (tab == Tab.NOTICES && !hub.notices.loaded && !hub.notices.loading) hub.loadNotices(reset = true)
        if (tab == Tab.DUCK && !model.mail.duck.loaded && !model.mail.duck.loading) model.mail.loadDuck(reset = true)
        if (tab == Tab.DUCK) model.mail.loadDuckAccounts()
    }

    fun stopSearch() {
        searchIn = null
        model.search.clear()
        if (model.mail.keyword.isNotEmpty()) model.mail.search("")
        if (model.mail.duckKeyword.isNotEmpty()) model.mail.searchDuck("")
        if (hub.keyword.isNotEmpty()) hub.search("")
        hub.nodeKeyword = ""
        model.mail.boxKeyword = ""
        model.panel.npm.keyword = ""
        model.panel.store.keyword = ""
        model.panel.renewlet.keyword = ""
        model.panel.monitor.keyword = ""
        model.panel.docker.keyword = ""
        model.panel.drive.keyword = ""
        model.panel.mailpit.run {
            show(view.copy(keyword = ""))
            addressKeyword = ""
        }
    }

    LaunchedEffect(tab) { if (searching && searchIn != tab) stopSearch() }

    /** 从总览的搜索结果进到模块里，接着搜同一个词。 */
    fun searchInside(module: Module) {
        val word = model.search.keyword
        model.search.clear()
        when (module.kind) {
            Module.MAIL -> model.mail.run {
                openInbox()
                search(word)
            }
            Module.NOTICES -> hub.run {
                choose(HubModel.ALL)
                model.tab = Tab.NOTICES
                search(word)
            }
            else -> {
                model.enter(module)
                if (module.kind == "openlist") model.panel.drive.keyword = word else model.panel.mailpit.run { show(view.copy(keyword = word)) }
            }
        }
        searchIn = model.tab
    }

    LaunchedEffect(model.fromOutside) {
        if (!model.fromOutside) return@LaunchedEffect
        if (searching) stopSearch()
        creating = null
        managing = false
        switching = false
        model.fromOutside = false
        if (model.writing) creating = Creating.MAIL
        model.writing = false
    }

    // 先回到这个模块的第一页，再回到总览。
    BackHandler(tab != Tab.HOME) { model.tab = Tab.of(tab.kind).first().takeIf { it != tab } ?: Tab.HOME }
    BackHandler(searching) { stopSearch() }

    val reading = model.mail.detail != null
    val setting = model.settings != null
    val node = hub.openNode
    val incident = hub.openIncident
    val script = model.menu.source
    val panel = model.panel.pages.isNotEmpty()
    val detailPush = rememberPush(reading)
    val nodePush = rememberPush(node != null)
    val incidentPush = rememberPush(incident != null)
    val menuPush = rememberPush(script != null)
    val panelPush = rememberPush(panel)
    val settingsPush = rememberPush(setting)
    val glass = rememberHazeState()

    CompositionLocalProvider(LocalGlass provides glass) {
        Box(Modifier.fillMaxSize().beneath(detailPush, settingsPush, nodePush, incidentPush, menuPush, panelPush).then(if (reading || setting || node != null || incident != null || script != null || panel) Modifier.clearAndSetSemantics {} else Modifier)) {
            // 顶栏浮在内容上面，内容从顶栏高度以下开始。
            val density = LocalDensity.current
            val status = WindowInsets.statusBars.getTop(density)
            var measured by remember { mutableIntStateOf(0) }
            val top = with(density) { if (measured > 0) measured.toDp() else status.toDp() + BAR_HEIGHT }
            val back = palette.desk
            PanelContent(model)
            // 搜索时只看这一页的结果，不能滑走。
            TabPages(tab, if (searching) emptyList() else model.dockTabs, Modifier.fillMaxSize().behindGlass().background(back), { model.tab = it }) { page ->
                val list = lists.getValue(page)
                CloseRowOnScroll(list)
                when (page) {
                    Tab.HOME -> if (searchIn == Tab.HOME) SearchResults(model, top, ::searchInside) else HomeScreen(model, list, top)
                    Tab.NOTICES -> NoticeScreen(model, list, top)
                    Tab.INBOX -> InboxScreen(model, list, top)
                    Tab.DUCK -> DuckScreen(model, list, top)
                    Tab.BOXES -> MailboxScreen(model, list, top)
                    Tab.KOMARI -> KomariScreen(model, list, top)
                    Tab.MAP -> MapScreen(model, list, top)
                    Tab.MAIL_SET -> MailSettings(Root(model, list, top))
                    else -> PanelRoot(Root(model, list, top), page)
                }
            }
            val filters = tab == Tab.NOTICES
            Box(Modifier.fillMaxWidth().onSizeChanged { measured = it.height }) {
                BarVeil(list.canScrollBackward || searching, back, fade = !filters && !searching)
                Column(Modifier.fillMaxWidth().statusBarsPadding().pointerInput(Unit) { detectTapGestures {} }) {
                    if (searching) SearchBar(model, ::stopSearch) { managing = true } else TopBar(model, system, { switching = true }, { managing = true }) {
                        searchIn = model.tab
                    }
                    if (filters) NoticeFilters(hub)
                }
            }
            if (!searching) {
                if (model.dockTabs.size > 1) NavBar(
                    tabs = model.dockTabs,
                    current = tab,
                    badges = mapOf(Tab.INBOX to model.mail.home.unreadTotal, Tab.PIT_INBOX to (model.panel.mailpit.home?.unread ?: 0), Tab.CERTS to model.panel.npm.dueCerts.size),
                    create = createAction(model, tab) { creating = it },
                    onName = { model.show(it.label) },
                    onSelect = { if (it != tab) model.tab = it else work.launch { list.animateScrollToItem(0) } },
                )
                val code = model.mail.home.codes.firstOrNull()
                val passed by remember(list, code?.id) { derivedStateOf { list.firstVisibleItemIndex > 0 && list.layoutInfo.visibleItemsInfo.none { it.key == "codes" || it.key == "card-mail" || it.key == code?.id } } }
                FloatingCode(
                    code?.takeIf { passed && model.undo == null && (tab == Tab.HOME || tab == Tab.INBOX) },
                    if (tab == Tab.HOME) 6.dp else 68.dp,
                    onOpen = { model.mail.open(it.id) },
                ) { model.copy(it.code.orEmpty(), "已复制 ${it.code}", secret = true) }
            }
        }
    }

    // 关闭动画期间仍显示刚才那个节点。
    var lastNode by remember { mutableStateOf(node) }
    if (node != null) lastNode = node
    PushLayer(node != null, nodePush, { hub.openNode = null }, Modifier.beneath(detailPush, settingsPush, incidentPush, panelPush).then(if (reading || setting || incident != null || panel) Modifier.clearAndSetSemantics {} else Modifier), backEnabled = !reading && !setting && incident == null && !panel) {
        lastNode?.let { NodePage(model, it) { hub.openNode = null } }
    }

    // 从节点页或通知打开；里面受影响的脚本和网址再盖在它上面。
    var lastIncident by remember { mutableStateOf(incident) }
    if (incident != null) lastIncident = incident
    PushLayer(incident != null, incidentPush, { hub.openIncident = null }, Modifier.beneath(detailPush, settingsPush, menuPush, panelPush).then(if (reading || setting || script != null || panel) Modifier.clearAndSetSemantics {} else Modifier), backEnabled = !reading && !setting && script == null && !panel) {
        lastIncident?.let { id -> key(id) { IncidentPage(model, id) { hub.openIncident = null } } }
    }

    // 脚本的菜单：返回时先逐级退回，退到首页后再关闭。
    var lastScript by remember { mutableStateOf(script) }
    if (script != null) lastScript = script
    PushLayer(script != null, menuPush, model.menu::back, Modifier.beneath(detailPush, settingsPush).then(if (reading || setting) Modifier.clearAndSetSemantics {} else Modifier), backEnabled = !reading && !setting) {
        BackHandler(model.menu.pages.size > 1 && !reading && !setting) { model.menu.back() }
        lastScript?.let { MenuScreen(model, it) }
    }

    // 接入的服务：每一级页面都单独推入，返回时逐级退回。
    PanelLayer(model, panelPush, Modifier.beneath(detailPush, settingsPush).then(if (reading || setting) Modifier.clearAndSetSemantics {} else Modifier), backEnabled = !reading && !setting)

    PushLayer(setting, settingsPush, { model.settings = null }, Modifier.beneath(detailPush).then(if (reading) Modifier.clearAndSetSemantics {} else Modifier)) { settings() }

    // 关闭动画期间仍显示刚才那封邮件。
    var last by remember { mutableStateOf(model.mail.detail) }
    if (model.mail.detail != null) last = model.mail.detail
    PushLayer(reading, detailPush, model.mail::closeDetail) {
        last?.let { state -> DetailScreen(model, state, onDelete = model.mail::remove) }
    }

    when (creating) {
        Creating.MAIL -> ComposeSheet(model) { creating = null }
        Creating.DUCK -> CreateDuckSheet(model) { creating = null }
        Creating.MAILBOX -> CreateMailboxSheet(model) { creating = null }
        Creating.SITE -> NewSiteSheet(model) { creating = null }
        Creating.SUB -> NewSubSheet(model) { creating = null }
        Creating.NODE -> NewNodeSheet(model) { creating = null }
        Creating.UPLOAD -> UploadSheet(model, model.panel.drive.last ?: "/") { creating = null }
        null -> Unit
    }
    if (managing) InboxMenu(model) { managing = false }
    if (switching) ModuleSheet(model) { switching = false }
    DriveOverlay(model)
    SharedOverlay(model)
    hub.opened?.let { NoticeSheet(model, it) { hub.opened = null } }
    hub.pressing?.let { (notice, button) ->
        ConfirmDialog("${button.plain}？", notice.title, button.plain, { hub.pressing = null }) {
            hub.pressing = null
            model.menu.open(notice, button)
            null
        }
    }
    hub.source(model.levelOf)?.let { LevelSheet(model, it) { model.levelOf = null } }

    val covered = searching || creating != null || managing || switching || reading || setting || node != null || incident != null || script != null || panel || hub.opened != null || model.panel.drive.opened != null || hub.pressing != null || model.levelOf != null
    UpdatePrompt(model, clear = !covered, about = model.settings == SettingsPage.ABOUT && !reading)
}

/** 加号按当前页面新增对应的内容，在设置页时与第一个页面相同；没有可新增的页面返回 null。 */
private fun createAction(model: AppModel, tab: Tab, open: (Creating) -> Unit): Pair<String, () -> Unit>? {
    val panel = model.panel
    fun sheet(name: String, kind: Creating) = name to { open(kind) }
    fun page(name: String, page: String, id: String? = null) = name to { panel.go(page, id) }
    return when (if (tab.isSettings) Tab.of(tab.kind).first() else tab) {
        Tab.INBOX -> sheet("写邮件", Creating.MAIL)
        Tab.DUCK -> sheet("生成 Duck 地址", Creating.DUCK)
        Tab.BOXES -> sheet("新建邮箱", Creating.MAILBOX)
        Tab.KOMARI, Tab.MAP -> if (model.hub.admins.isNotEmpty()) sheet("新增节点", Creating.NODE) else null
        Tab.PINGS -> page("新增监测", "task", "new")
        Tab.SITES -> sheet("新增站点", Creating.SITE)
        Tab.CERTS -> page("新增证书", "new-certificate")
        Tab.ACCESS -> page("新增访问控制", "access-lists", "new")
        Tab.SUBS -> sheet("新增订阅", Creating.SUB)
        Tab.WATCHED -> page("添加网址", "new")
        Tab.DRIVE, Tab.TRANSFERS -> if (panel.drive.last != null || panel.drive.root?.write == true) sheet("上传或新建", Creating.UPLOAD) else null
        Tab.CONTAINERS, Tab.MACHINES -> page("添加机器", "new")
        Tab.FILES -> page("新增文件", "edit", "file/")
        Tab.SYNC -> page("新增同步任务", "edit-task")
        // 只读 Token 不能新增。
        Tab.RENEWALS, Tab.CALENDAR, Tab.STATS -> if (panel.renewlet.home?.editable == true) page("新增续费项目", "edit") else null
        else -> null
    }
}

/** 图标进入 App 的设置，旁边切换模块，右侧是当前页面的操作。 */
@Composable
private fun TopBar(model: AppModel, system: SystemState, onSwitch: () -> Unit, onMore: () -> Unit, onSearch: () -> Unit) = Row(
    Modifier.fillMaxWidth().height(BAR_HEIGHT).padding(horizontal = 11.dp),
    horizontalArrangement = Arrangement.spacedBy(6.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    val push by Push.state.collectAsState()
    val trouble = hasTrouble(model, system, push)
    val avatar = rememberPress(0.92f)
    Box(
        Modifier.size(48.dp).tap(avatar, shade = false) { model.openSettings(SettingsPage.MAIN) }
            .semantics { contentDescription = if (trouble) "设置，有问题需要处理" else "设置" },
        Alignment.Center,
    ) {
        Box(avatar.shrink.size(38.dp)) {
            Box(Modifier.softShadow(4.dp, CircleShape).clip(CircleShape).indication(avatar.source, LocalIndication.current)) { BrandMark(38.dp) }
            if (trouble) Box(Modifier.align(Alignment.TopEnd).offset(1.dp, (-1).dp).size(11.dp).clip(CircleShape).background(palette.page).padding(2.dp).clip(CircleShape).background(palette.danger))
        }
    }
    val hub = model.hub
    val tab = model.tab
    Box(Modifier.weight(1f)) {
        val press = rememberPress()
        val module = model.module
        Row(
            press.shrink.height(38.dp).glass(CircleShape).tap(press, role = Role.DropdownList, onClick = onSwitch).semantics { contentDescription = "切换模块，现在是${module.name}" }.padding(start = 8.dp, end = 11.dp),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ModuleTile(module, 23.dp)
            Label(module.name, Type.buttonSmall.copy(fontSize = 14.5.sp), Modifier.weight(1f, fill = false))
            Glyph(Glyph.Down, 13.dp, tint = palette.text3)
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        val work = rememberCoroutineScope()
        val store = model.panel.store
        if (tab == Tab.NOTICES) RoundButton(Glyph.Check, "全部标为已读", enabled = hub.unread > 0) { work.launch { hub.markAllRead()?.let(model::show) } }
        // 只看一个地址时不出现，免得把别的地址也标了。
        if (tab == Tab.PIT_INBOX && model.panel.mailpit.view.address == null) model.panel.mailpit.let { pit -> RoundButton(Glyph.Check, "全部标为已读", enabled = (pit.home?.unread ?: 0) > 0) { work.launch { pit.markAllRead()?.let(model::show) } } }
        val search = when (tab) {
            Tab.HOME -> model.modules.any { it.enabled }
            Tab.NOTICES, Tab.INBOX, Tab.DUCK -> true
            Tab.BOXES -> model.mail.mailboxes.size > 1
            Tab.PIT_INBOX -> true
            Tab.PIT_ADDRESSES -> model.panel.mailpit.home?.addresses.orEmpty().size > 1
            Tab.KOMARI -> hub.nodes.size > 1
            Tab.SITES -> model.panel.npm.sites.orEmpty().size > 1
            Tab.SUBS -> store.items != null
            Tab.FILES -> store.of(StoreKind.FILE).size > 1
            Tab.RENEWALS -> model.panel.renewlet.home?.items.orEmpty().isNotEmpty()
            Tab.WATCHED -> model.panel.monitor.home?.items.orEmpty().size > 1
            Tab.DRIVE -> model.panel.drive.root != null
            Tab.CONTAINERS -> model.panel.docker.home?.boxes.orEmpty().size > 1
            else -> false
        }
        if (tab == Tab.HOME && model.assistant.on) RoundButton(Glyph.Spark, "AI 助手") { model.openSettings(SettingsPage.CHAT) }
        if (search) RoundButton(Glyph.Search, "搜索", onClick = onSearch)
        if (tab == Tab.INBOX) RoundButton(Glyph.More, "更多操作", onClick = onMore)
        if (tab == Tab.PINGS && model.panel.komari.tasks.orEmpty().size > 1) RoundButton(Glyph.Tune, "调整顺序") { model.panel.go("sort", "tasks") }
        if (tab == Tab.SUBS && store.of(StoreKind.SUB).isNotEmpty()) RoundButton(Glyph.Sync, if (store.flowBusy) "正在刷新流量" else "刷新流量", enabled = !store.flowBusy) {
            work.launch { model.show(store.loadFlows(fresh = true) ?: "流量已更新") }
        }
    }
}

@Composable
private fun SearchBar(model: AppModel, onStop: () -> Unit, onMore: () -> Unit) = Row(
    Modifier.fillMaxWidth().padding(start = 16.dp, end = 10.dp, top = 6.dp, bottom = 6.dp),
    horizontalArrangement = Arrangement.spacedBy(4.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    val hub = model.hub
    val panel = model.panel
    val inbox = model.tab == Tab.INBOX
    val (value, change, hint) = when (model.tab) {
        Tab.HOME -> Triple(model.search.keyword, model.search::search, "搜索全部模块")
        Tab.INBOX -> Triple(model.mail.keyword, model.mail::search, "搜索主题、发件人或内容")
        Tab.DUCK -> Triple(model.mail.duckKeyword, model.mail::searchDuck, "搜索地址或备注")
        Tab.BOXES -> Triple(model.mail.boxKeyword, { text: String -> model.mail.boxKeyword = text }, "搜索邮箱地址")
        Tab.PIT_INBOX -> Triple(panel.mailpit.view.keyword, { text: String -> panel.mailpit.show(panel.mailpit.view.copy(keyword = text)) }, "搜索主题、发件人或内容")
        Tab.PIT_ADDRESSES -> Triple(panel.mailpit.addressKeyword, { text: String -> panel.mailpit.addressKeyword = text }, "搜索地址")
        Tab.NOTICES -> Triple(hub.keyword, hub::search, "搜索标题或内容")
        Tab.SITES -> Triple(panel.npm.keyword, { text: String -> panel.npm.keyword = text }, "搜索域名或转发地址")
        Tab.RENEWALS -> Triple(panel.renewlet.keyword, { text: String -> panel.renewlet.keyword = text }, "搜索名称、备注或标签")
        Tab.WATCHED -> Triple(panel.monitor.keyword, { text: String -> panel.monitor.keyword = text }, "搜索名称或网址")
        Tab.DRIVE -> Triple(panel.drive.keyword, { text: String -> panel.drive.keyword = text }, "搜索文件名")
        Tab.CONTAINERS -> Triple(panel.docker.keyword, { text: String -> panel.docker.keyword = text }, "搜索容器、镜像或机器")
        Tab.SUBS, Tab.FILES -> Triple(panel.store.keyword, { text: String -> panel.store.keyword = text }, "搜索名称")
        else -> Triple(hub.nodeKeyword, { text: String -> hub.nodeKeyword = text }, "搜索名称、地区或分组")
    }
    val focus = remember { FocusRequester() }
    val manager = LocalFocusManager.current
    LaunchedEffect(Unit) { focus.requestFocus() }
    Field(
        value, change, hint,
        Modifier.weight(1f).focusRequester(focus), minHeight = 42.dp, leading = Glyph.Search, clearable = true,
        keyboard = KeyboardOptions(imeAction = ImeAction.Search), actions = KeyboardActions(onSearch = { manager.clearFocus() }),
    )
    if (inbox && model.mail.keyword.isNotBlank()) RoundButton(Glyph.More, "更多操作", onClick = onMore)
    TextAction("取消", palette.text, onClick = onStop)
}

/** 底部栏下沿到屏幕底边的距离：有手势条时让开手势条，没有时留 10dp。 */
@Composable
fun Modifier.aboveEdge() = windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom).union(WindowInsets(bottom = 10.dp)))

/** 列表底部留白，最后一行可以滚到底部栏上方。 */
@Composable
fun dockSpace(dock: Boolean = true): Dp = maxOf(WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding(), 10.dp) + if (dock) 84.dp else 14.dp

/** 浮在内容上的底部栏；四周留有不响应的边，点偏时不会打开后面的邮件。 */
@Composable
fun BoxScope.Dock(height: Dp = 54.dp, modifier: Modifier = Modifier.fillMaxWidth(), content: @Composable RowScope.() -> Unit) {
    Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().pointerInput(Unit) { detectTapGestures {} }.aboveEdge().height(height + 14.dp))
    Row(
        Modifier.align(Alignment.BottomCenter).then(modifier).aboveEdge().padding(start = 16.dp, end = 16.dp, bottom = 2.dp).height(height),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

/** 当前模块的页面和加号；只有两个页面时收窄放在中间。 */
@Composable
private fun BoxScope.NavBar(tabs: List<Tab>, current: Tab, badges: Map<Tab, Int>, create: Pair<String, () -> Unit>?, onName: (Tab) -> Unit, onSelect: (Tab) -> Unit) =
    Dock(DOCK_HEIGHT, if (tabs.size > 2 || create != null) Modifier.fillMaxWidth() else Modifier.width(222.dp)) {
        DockTabs(tabs, current, badges, onName, onSelect)
        if (create != null) {
            val press = rememberPress(0.91f)
            Box(press.shrink.size(DOCK_HEIGHT).glass(CircleShape, 10.dp).tap(press, onClick = create.second), Alignment.Center) { Glyph(Glyph.Plus, 22.dp, create.first, palette.text) }
        }
    }

private val DOCK_HEIGHT = 54.dp

/** 只有图标，各格等宽，长按显示名称；切换时底色块滑到新位置。 */
@Composable
private fun RowScope.DockTabs(tabs: List<Tab>, current: Tab, badges: Map<Tab, Int>, onName: (Tab) -> Unit, onSelect: (Tab) -> Unit) {
    val colors = palette
    val vibrate = rememberFeel()
    val latest by rememberUpdatedState(current)
    val choose by rememberUpdatedState(onSelect)
    // 换了模块时直接到位，不从上一个模块的位置滑过来。
    val place = remember(tabs) { Animatable(tabs.indexOf(current).toFloat()) }
    LaunchedEffect(tabs, current) { place.animateTo(tabs.indexOf(current).toFloat(), spring(0.78f, 420f)) }
    Row(
        Modifier.weight(1f).fillMaxHeight().glass(CircleShape, 10.dp).padding(5.dp).drawBehind {
            val cell = Size(size.width / tabs.size, size.height)
            val start = Offset(cell.width * place.value, 0f)
            val corner = CornerRadius(cell.height / 2)
            drawRoundRect(if (colors.dark) colors.raised.copy(alpha = 0.88f) else colors.field.copy(alpha = 0.92f), start, cell, corner)
            drawRoundRect(
                Brush.verticalGradient(if (colors.dark) listOf(Color(0x2EFFFFFF), Color(0x0AFFFFFF)) else listOf(Color(0xBFFFFFFF), Color(0x12000000))),
                start, cell, corner, style = Stroke(0.75.dp.toPx()),
            )
        }.scrub(tabs.size, { tabs.indexOf(latest) }) {
            vibrate(Feel.SLIDE)
            choose(tabs[it])
        },
    ) {
        tabs.forEach { tab ->
            val on = tab == current
            val tint by animateColorAsState(if (on) colors.text else colors.text3, tween(180), label = "tint")
            val press = rememberPress(0.9f)
            val badge = badges[tab] ?: 0
            Box(
                Modifier.weight(1f).fillMaxHeight().combinedClickable(press.source, null, role = Role.Tab, onLongClickLabel = "显示名称", onLongClick = {
                    vibrate(Feel.HEAVY)
                    onName(tab)
                }) {
                    vibrate(Feel.TICK)
                    onSelect(tab)
                }.semantics {
                    selected = on
                    contentDescription = tab.label
                    if (badge > 0) stateDescription = if (tab == Tab.CERTS) "$badge 项需要处理" else "$badge 条未读"
                }.then(press.shrink),
                Alignment.Center,
            ) {
                Box {
                    Glyph(tab.icon, 22.dp, tint = tint)
                    // 正在看的页面不再标数量。
                    if (badge > 0 && !on) Badge(badge, Modifier.align(Alignment.TopEnd))
                }
            }
        }
    }
}

/** 总览和收件往下翻、看不到验证码时，悬浮在底部栏上方的最新验证码。 */
@Composable
private fun BoxScope.FloatingCode(mail: Mail?, bottom: Dp, onOpen: (Mail) -> Unit, onCopy: (Mail) -> Unit) {
    var last by remember { mutableStateOf(mail) }
    if (mail != null) last = mail
    AnimatedVisibility(
        mail != null,
        Modifier.align(Alignment.BottomCenter).aboveEdge().padding(start = 12.dp, end = 12.dp, bottom = bottom),
        enter = fadeIn(tween(160)) + slideInVertically(spring(0.75f, 420f)) { it / 2 },
        exit = fadeOut(tween(140)) + slideOutVertically(tween(160)) { it / 2 },
    ) {
        val shown = last ?: return@AnimatedVisibility
        val press = rememberPress(0.97f)
        Row(
            press.shrink.fillMaxWidth().glass(RoundedCornerShape(30.dp), 10.dp, palette.accentDot.copy(alpha = 0.3f))
                .tap(press, label = "打开邮件") { onOpen(shown) }.padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Avatar(shown.sender, 30.dp)
            Column(Modifier.weight(1f), Arrangement.spacedBy(1.dp)) {
                Label(prettyCode(shown.code.orEmpty()), Type.row.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold).digits)
                Label("${shown.sender} · ${shortTime(shown.at)}", Type.facts, color = palette.text2)
            }
            AppButton("复制", compact = true, feel = Feel.DONE, description = "复制最新验证码") { onCopy(shown) }
        }
    }
}
