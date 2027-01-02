package com.norhaven.app

import android.app.Application
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.norhaven.app.data.About
import com.norhaven.app.data.Api
import com.norhaven.app.data.ApiException
import com.norhaven.app.data.HubService
import com.norhaven.app.data.Kept
import com.norhaven.app.data.MailApi
import com.norhaven.app.data.NetworkSettings
import com.norhaven.app.data.Node
import com.norhaven.app.data.NoticeLevel
import com.norhaven.app.data.NoticeSource
import com.norhaven.app.data.Overview
import com.norhaven.app.data.Phone
import com.norhaven.app.data.Phones
import com.norhaven.app.data.Problems
import com.norhaven.app.data.PushDevice
import com.norhaven.app.data.Session
import com.norhaven.app.data.Store
import com.norhaven.app.data.TelegramSettings
import com.norhaven.app.data.addPhone
import com.norhaven.app.data.normalizeServer
import com.norhaven.app.data.parsing
import com.norhaven.app.data.phoneLayout
import com.norhaven.app.data.phones
import com.norhaven.app.data.readable
import com.norhaven.app.data.removePhone
import com.norhaven.app.data.renamePhone
import com.norhaven.app.data.savePhone
import com.norhaven.app.data.segment
import com.norhaven.app.data.spaced
import com.norhaven.app.notify.Hub
import com.norhaven.app.notify.MailService
import com.norhaven.app.notify.Notifier
import com.norhaven.app.notify.Push
import com.norhaven.app.notify.copyText
import com.norhaven.app.widget.Photo
import com.norhaven.app.widget.Skin
import com.norhaven.app.widget.Spot
import com.norhaven.app.widget.WidgetKind
import com.norhaven.app.widget.WidgetViews
import com.norhaven.app.widget.Widgets
import java.io.IOException
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** 盖在模块上面的整页设置；[MAIN] 是 App 自己的设置，其他的从它、从模块自己的设置或从总览打开。 */
enum class SettingsPage {
    MAIN, NOTIFY, CONNECT, PHONES, TELEGRAM, LOG, WATCH, BRIEF, LOOK, ICON, FEEL, LOCK, WIDGETS, PHOTO, TILES, RULES, RULE, CHAT, ASSISTANT, AI_MODEL, NORHAVEN, PROMPT, USAGE, AI_ACTIONS, SENT, NETWORK, BACKUP, DAV, RESTORE, ABOUT, RELEASES, PROBLEMS,

    /** 添加和管理模块，[MODULE] 是其中一个，[SERVICE] 和 [ACTIONS] 是某个服务的连接和操作记录，[ALERTS] 是 Komari 的告警规则。 */
    MODULES, ADD, MODULE, SERVICE, ACTIONS, BOARD, ALERTS,

    /** 邮件模块的。 */
    DUCK, STATS, CLAW_LINK, SYNC, CODES, MAIL_NETWORK, MAIL_TELEGRAM,
}

data class ListState<T>(
    val items: List<T> = emptyList(),
    /** 已从服务器读取的条数，用作下一页的起点。 */
    val offset: Int = 0,
    val total: Int = 0,
    val loading: Boolean = false,
    val loaded: Boolean = false,
    val error: String? = null,
    /** 下一页没有读到的原因，显示在列表最下面。 */
    val tailError: String? = null,
    /** 每读完一次加一，页面据此判断还要不要接着读。 */
    val round: Int = 0,
) {
    val hasMore get() = loaded && offset < total

    /** 可以去读下一页；上次没读到时要等用户点重试。 */
    val canGrow get() = hasMore && !loading && tailError == null

    /** 从 [offset] 开始的那一页没有读到。 */
    fun failed(offset: Int, reason: String): ListState<T> =
        if (offset > 0) copy(loading = false, tailError = reason, round = round + 1) else copy(loading = false, loaded = true, error = reason, round = round + 1)

    /** 去掉已经删除的一项。 */
    fun without(gone: (T) -> Boolean): ListState<T> =
        if (items.none(gone)) this else copy(items = items.filterNot(gone), offset = maxOf(0, offset - 1), total = maxOf(0, total - 1))
}

/** 登录失败的原因；[address] 为真时是地址有问题。 */
data class LoginProblem(val text: String, val address: Boolean)

/** 服务器上的设置；还没读到的项为 null。 */
data class ServerState(
    val network: NetworkSettings? = null,
    val telegram: TelegramSettings? = null,
    val phones: Phones? = null,
    val error: String? = null,
)

@OptIn(FlowPreview::class)
class AppModel(app: Application) : AndroidViewModel(app) {
    val store = Store(app)

    var session by mutableStateOf(store.session())
        private set
    var locked by mutableStateOf(session != null && store.fingerprint)
    var toast by mutableStateOf<String?>(null)
        private set

    /** 点按时是否震动。 */
    var feelOn by mutableStateOf(store.feel)
        private set

    /** 正在大屏模式里。 */
    var wall by mutableStateOf(false)

    /** 地图上看的监测线路，为空时是平均值。 */
    var mapLine by mutableStateOf(store.mapLine)
        private set

    /** 地图上“我在哪”。 */
    var mapHome by mutableStateOf(store.mapHome)
        private set

    /** 停在节点页面时每隔几秒刷新。 */
    var nodeSeconds by mutableStateOf(store.nodeSeconds)
        private set

    /** 选用的图标，桌面和 App 内一起换。 */
    var icon by mutableStateOf(AppIcon.of(store.icon))
        private set

    var tab by mutableStateOf(Tab.HOME)

    /** 模块的顺序。 */
    var order by mutableStateOf(ModuleOrder.of(store.modules))
        private set

    /** 总览上卡片的顺序和隐藏；为空时还没有改过，跟着模块的顺序。 */
    private var boardOrder by mutableStateOf(store.board?.let(ModuleOrder::of))
    private var boardCounts by mutableStateOf(BoardCard.countsOf(store.boardCounts))

    /** 打开 App 时先显示的模块，为空时是总览。 */
    var start by mutableStateOf(StartModule.of(store.start))
        private set

    val mail = MailModel(this, viewModelScope)
    val hub = HubModel(this, viewModelScope)
    val menu = MenuModel(this, viewModelScope)
    val panel = PanelModel(this)
    val board = BoardModel(this, viewModelScope)
    val search = SearchModel(this, viewModelScope)
    val update = UpdateModel(this, viewModelScope)
    val alerts = AlertModel(this)
    val rules = RuleModel(this)
    val assistant = AssistantModel(this, viewModelScope)
    val links = LinkModel(this)

    /** 正在修改提醒方式的来源。 */
    var levelOf by mutableStateOf<String?>(null)

    /** 依次打开的设置页，最后一个在最上面。 */
    var settingsPages by mutableStateOf<List<SettingsPage>>(emptyList())
        private set

    /** 正在显示的设置页，为空时没有打开设置；赋值时关掉原来打开的。 */
    var settings: SettingsPage?
        get() = settingsPages.lastOrNull()
        set(value) {
            settingsPages = listOfNotNull(value)
        }

    /** [SettingsPage.MODULE] 显示的是哪个模块。 */
    var editingModule by mutableStateOf<String?>(null)
    var refreshing by mutableStateOf(false)
        private set
    var server by mutableStateOf(ServerState())
        private set

    /** 刚删除、还能撤销的一项。 */
    var undo by mutableStateOf<Undo?>(null)
        private set

    private var toastJob: Job? = null
    private var undoJob: Job? = null

    /** 真正删除时用；这时 App 可能正在退出，不能跟着界面一起停。 */
    private val lasting = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var serverJob: Job? = null

    /** 连不上服务器时，正在显示的是什么时候的内容；连得上时为空。 */
    var lostAt by mutableStateOf<Instant?>(null)
        private set
    private val kept = Kept(app, store) { lostAt = it }

    /** 离开 App 时存下看到的内容。 */
    fun keepContent() {
        if (session != null) lasting.launch(Dispatchers.IO) { kept.save() }
        shareLayout()
    }

    // ---------- 登录 ----------

    /** 登录成功返回 null，否则返回失败原因。 */
    suspend fun login(server: String, password: String): LoginProblem? {
        val url = normalizeServer(server, allowHttp = BuildConfig.DEBUG)
            ?: return LoginProblem(if (server.trim().startsWith("http://")) "为了保护密码，只支持 https 开头的地址" else "请填写正确的服务器地址", true)
        return try {
            val typed = Session(url, password)
            Api(typed).check()
            val next = ownSession(typed) ?: typed
            store.saveSession(next)
            takeLayout(next)
            kept.clear()
            Widgets.refresh(getApplication())
            session = next
            tab = Tab.HOME
            mail.recall()
            MailService.sync(getApplication())
            Push.sync(getApplication(), force = true)
            reload()
            null
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            LoginProblem(error.readable(), (error as? ApiException)?.code != 401)
        }
    }

    /** 用后台密码换成这台手机自己的 Token；服务器还是旧版时没有这个功能，返回空。 */
    private suspend fun ownSession(typed: Session): Session? = try {
        Session(typed.baseUrl, "", Api(typed).addPhone(Build.MODEL.take(60).ifBlank { "安卓手机" }, store.pushId))
    } catch (error: ApiException) {
        if (error.code in setOf(404, 405)) null else throw error
    }

    /** 从 4.0 以前升级上来时手机里存着后台密码，换成 Token 后删掉；这次没换成的下次打开再试。 */
    private fun dropPassword() {
        val old = session?.takeIf { it.token.isEmpty() } ?: return
        viewModelScope.launch {
            try {
                val next = ownSession(old) ?: return@launch
                if (session != old) return@launch
                store.saveToken(next.token)
                session = next
            } catch (error: IOException) {
                failure(error)
            }
        }
    }

    /** 新手机还没有调整过顺序时，用上原来手机的。 */
    private suspend fun takeLayout(session: Session) {
        if (!store.plainLayout) return
        try {
            Api(session).phoneLayout()?.let(::useLayout)
        } catch (_: IOException) {
            // 读不到时用默认的。
        }
    }

    private fun useLayout(value: JSONObject) {
        store.applyLayout(value)
        order = ModuleOrder.of(store.modules)
        boardOrder = store.board?.let(ModuleOrder::of)
        boardCounts = BoardCard.countsOf(store.boardCounts)
        start = StartModule.of(store.start)
        nodeSeconds = store.nodeSeconds
        mapHome = store.mapHome
        ignored = store.ignored
        dressWidgets(Skin.of(store.widgetSkin))
    }

    /** 恢复备份后，手机上的设置也换成备份里的。 */
    internal suspend fun restored(api: Api) {
        api.phoneLayout()?.let(::useLayout)
        sharedLayout = ""
        reload()
        loadServer()
    }

    private var sharedLayout = ""

    /** 手机上的设置有变化时告诉服务器：每日简报不提醒忽略了的，备份时也一起存。 */
    internal fun shareLayout() {
        val session = session ?: return
        val value = store.layout()
        val mark = "$value${ZoneId.systemDefault()}"
        if (mark == sharedLayout || lostAt != null) return
        sharedLayout = mark
        lasting.launch {
            try {
                Api(session).savePhone(value)
            } catch (_: IOException) {
                sharedLayout = ""
            }
        }
    }

    fun logout() {
        val app = getApplication<Application>()
        finishUndo()
        serverJob?.cancel()
        val previous = session
        store.clearSession()
        Widgets.redraw(app)
        MailService.sync(app)
        kept.clear()
        sharedLayout = ""
        Push.stop(app, previous, leave = true)
        Notifier.cancelAll(app)
        session = null
        wall = false
        settings = null
        server = ServerState()
        mail.leave()
        hub.clear()
        menu.close()
        panel.close()
        board.clear()
        search.clear()
        update.clear()
        Transfers.clear()
        shared = null
        storing = null
        alerts.clear()
        rules.clear()
        assistant.clear()
        links.clear()
        levelOf = null
        tab = Tab.HOME
    }

    // ---------- 需要处理 ----------

    private var ignored by mutableStateOf(store.ignored)

    private val allTroubles get() = Trouble.of(hub.active.orEmpty(), hub.alerts)

    /** 在用的模块里需要处理的；停用的不算，忽略了的也不算。 */
    val troubles get() = allTroubles.filter { it.key !in ignored }
    val ignoredTroubles get() = allTroubles.filter { it.key in ignored }

    /** 总览上不再显示这一项，几秒内可以撤销，之后也能在列表里恢复。 */
    fun ignore(item: Trouble) {
        finishUndo()
        keepIgnored(ignored + item.key)
        offer(Undo("已忽略“${item.title}”", { unignore(item) }) { null })
    }

    fun unignore(item: Trouble) = keepIgnored(ignored - item.key)

    /** 读到最新情况后，去掉已经解决的。 */
    internal fun followTroubles(overview: Overview) {
        keepIgnored(Trouble.stillThere(ignored, overview.services, overview.alerts))
        store.kinds = overview.services.filter { it.enabled }.map { it.kind }.toSet()
        shareLayout()
    }

    private fun keepIgnored(next: Set<String>) {
        if (next == ignored) return
        ignored = next
        store.ignored = next
        Widgets.redraw(getApplication())
    }

    // ---------- 列表 ----------

    /** 静默刷新当前内容，不清空已显示的列表。 */
    fun reload() {
        if (session == null) return
        mail.reload()
        hub.reload()
        viewModelScope.launch { assistant.load() }
        if (tab == Tab.HOME) board.load()
        // 别处来了新邮件或读过了，跟着更新。
        if (tab.kind == "mailpit") panel.reload()
    }

    /** 下拉刷新；看邮件时让 ClawEmail 先从各邮箱收取一次。 */
    fun pull() {
        if (session == null || refreshing) return
        refreshing = true
        viewModelScope.launch {
            if (tab == Tab.HOME || tab == Tab.INBOX) mail.collect()
            if (tab == Tab.BOXES) mail.syncMailboxes()
            reload()
            if (tab.live && tab.kind != "mailpit") panel.reload()
            if (mail.on) mail.loadMailboxes()
            mail.join()
            hub.join()
            board.join()
            refreshing = false
        }
    }

    /** 能放到桌面的组件，没有添加的模块不列出。 */
    val widgets: List<WidgetKind>
        get() = hub.services.orEmpty().filter { it.enabled }.map { it.kind }.toSet().let { added ->
            WidgetKind.entries.filter { kind -> kind.needs.isEmpty() || kind.needs.any { it in added || it == HubService.MAIL && mail.on } }
        }

    /** 桌面组件的背景。 */
    var widgetSkin by mutableStateOf(Skin.of(store.widgetSkin))
        private set

    fun dressWidgets(skin: Skin) {
        widgetSkin = skin
        store.widgetSkin = skin.save()
        Widgets.redraw(getApplication())
    }

    /** 正在选用图片的哪一块；点“使用”之前，桌面上的组件不变。 */
    var framing by mutableStateOf<Skin?>(null)
        private set

    fun framePhoto(skin: Skin) {
        framing = skin
        openSettings(SettingsPage.PHOTO)
    }

    /** 把 [uri] 的图片缩小后存在手机里，再去选用哪一块。 */
    fun hangPhoto(uri: Uri) {
        viewModelScope.launch {
            val id = try {
                withContext(Dispatchers.IO) {
                    // 上次选了又没有用的，先删掉。
                    Photo.keep(getApplication(), widgetSkin.photo)
                    Photo.save(getApplication(), uri)
                }
            } catch (_: IOException) {
                return@launch show("打不开这张图片，换一张试试")
            }
            if (settings == SettingsPage.WIDGETS) framePhoto(widgetSkin.picture(true).copy(photo = id, square = Spot(), wide = Spot()))
        }
    }

    /** 选好了图片的区域，换到组件上。 */
    fun usePhoto(skin: Skin) {
        dressWidgets(skin)
        if (settings == SettingsPage.PHOTO) leaveSettings()
        viewModelScope.launch(Dispatchers.IO) { Photo.keep(getApplication(), skin.photo) }
    }

    /** 桌面组件是否隐藏内容。 */
    var widgetPrivate by mutableStateOf(store.widgetPrivate)
        private set

    fun hideWidgets(on: Boolean) {
        widgetPrivate = on
        store.widgetPrivate = on
        Widgets.redraw(getApplication())
    }

    /** 没有选过是否隐藏时，跟着指纹解锁变。 */
    fun followLock() {
        widgetPrivate = store.widgetPrivate
        Widgets.redraw(getApplication())
    }

    /** 刚从 App 外面进来，要关掉正在进行的搜索和打开着的面板。 */
    var fromOutside by mutableStateOf(false)

    /** 桌面图标菜单里的项目，没有添加的模块不出现；服务列表还没读到时先都放上。 */
    val shortcuts: List<Shortcut>
        get() = Shortcut.entries.filter {
            when (it) {
                Shortcut.CODE -> mail.on || pits.isNotEmpty()
                Shortcut.UNREAD -> mail.on
                Shortcut.NOTICES -> true
                Shortcut.SERVERS -> hub.komari?.isNotEmpty() != false
            }
        }

    /** 从 App 外面打开一项内容之前，先关掉盖在上面的页面和正在进行的搜索，否则会被挡住。 */
    fun closeLayers() {
        wall = false
        mail.closeDetail()
        settings = null
        levelOf = null
        hub.openNode = null
        hub.openIncident = null
        hub.opened = null
        menu.close()
        panel.backTo(0)
        fromOutside = true
    }

    private val pits get() = hub.services.orEmpty().filter { it.kind == "mailpit" && it.enabled }

    /** 在邮件和全部 Mailpit 里找一小时内最新的验证码；一处读不到时，用其他地方找到的。 */
    private suspend fun copyLatestCode(): String? = action { api ->
        val services = hub.services ?: api.hubOverview().services
        var failed: IOException? = null
        val found = coroutineScope {
            services.filter { it.enabled && (it.isMail || it.kind == "mailpit") }.map { service ->
                async {
                    try {
                        parsing {
                            if (service.isMail) MailModel.buildHome(MailApi(api, service.id).mails(limit = 40).items, 0, Instant.now()).codes.map { it.at to it.code }
                            else MailpitModel.readHome { path, query -> api.outside(service.id, "GET", path, query = query) }.codes.map { it.at to it.code }
                        }
                    } catch (error: IOException) {
                        failed = error
                        emptyList()
                    }
                }
            }.awaitAll().flatten()
        }
        val code = found.filter { it.first != null }.maxByOrNull { it.first!! }?.second
        if (code != null) copy(code, "已复制 $code", secret = true) else failed?.let { throw it } ?: show("最近一小时没有收到验证码")
    }

    /** 执行桌面图标菜单里的一项。 */
    fun run(shortcut: Shortcut) {
        closeLayers()
        when (shortcut) {
            // 桌面上可能还留着以前的菜单，没有这个模块时带去添加。
            Shortcut.CODE, Shortcut.UNREAD -> if (!mail.on && (shortcut == Shortcut.UNREAD || hub.services != null && pits.isEmpty())) {
                tab = Tab.HOME
                settings = if (mail.service == null) SettingsPage.ADD else SettingsPage.MODULES
            } else if (shortcut == Shortcut.UNREAD) mail.openInbox(MailModel.UNREAD) else {
                tab = Tab.HOME
                viewModelScope.launch { copyLatestCode()?.let(::show) }
            }
            Shortcut.NOTICES -> tab = Tab.NOTICES
            Shortcut.SERVERS -> if (hub.services != null && hub.komari.isNullOrEmpty()) {
                tab = Tab.HOME
                settings = SettingsPage.ADD
            } else tab = Tab.KOMARI
        }
    }

    /** 把 [write] 写出的内容存进手机的“下载”文件夹。 */
    fun saveFile(name: String, type: String, write: suspend (OutputStream) -> Unit) {
        viewModelScope.launch {
            val resolver = getApplication<Application>().contentResolver
            val target = resolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name.replace(Regex("[\\\\/:*?\"<>|]"), "_"))
                    put(MediaStore.Downloads.MIME_TYPE, type)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                },
            )
            if (target == null) {
                show("无法写入下载目录")
                return@launch
            }
            try {
                resolver.openOutputStream(target)!!.use { write(it) }
                resolver.update(target, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                show("已保存到“下载”")
            } catch (error: IOException) {
                resolver.delete(target, null, null)
                show(failure(error))
            }
        }
    }

    // ---------- 模块 ----------

    /** 添加了的模块，按设置的顺序，停用的也在里面；服务列表还没读到时先放上记得的邮件。 */
    val modules: List<Module> get() = order.sort(Module.all(hub.services ?: listOfNotNull(mail.service), hub.sources.orEmpty())) { it.key }

    /** 切换列表里的：总览、通知和在用的模块。 */
    val shownModules: List<Module> get() = listOf(Module.home, Module.notices) + modules.filter { it.enabled }

    /** 正在看的模块。 */
    val moduleKey: String get() = if (tab.outside) panel.service?.sourceId.orEmpty() else tab.kind

    /** 现在的模块有哪些页面；Komari 登录后才能管理延迟监测。 */
    val dockTabs: List<Tab> get() = Tab.of(tab.kind).filter { it != Tab.PINGS || hub.admins.isNotEmpty() }

    /** 总览上的卡片，按设置的顺序，隐藏的也在里面。 */
    val cards: List<BoardCard> get() = BoardCard.all(modules.filter { it.enabled }, boardOrder ?: order, boardOrder != null, boardCounts)

    fun arrangeCards(keys: List<String>) = keepBoard((boardOrder ?: ModuleOrder(hidden = order.hidden)).arrange(keys))

    fun showCard(key: String, on: Boolean) {
        // 第一次改动时连现在的顺序一起记下，否则会跟着模块的顺序变。
        keepBoard((boardOrder ?: ModuleOrder(cards.map { it.key }, order.hidden)).show(key, on))
        if (on) board.load()
    }

    fun countCard(key: String, count: Int) {
        boardCounts = boardCounts + (key to count)
        store.boardCounts = BoardCard.save(boardCounts)
    }

    private fun keepBoard(next: ModuleOrder) {
        boardOrder = next
        store.board = next.save()
    }

    /** 停用后不显示、不读取，也不提醒；登录信息保留。 */
    fun enable(module: Module, on: Boolean) {
        val source = module.source
        when {
            source != null -> hub.enable(source, on)
            else -> hub.enable(module.service?.let(::listOf) ?: hub.allKomari, on)
        }
        if (!on && start?.key == module.key) startWith(null)
    }

    /** 打开节点的管理页面。 */
    fun manage(node: Node, page: String) {
        val service = hub.admins.firstOrNull { it.id == node.serviceId } ?: return
        if (panel.service?.id != service.id) panel.open(service)
        panel.go(page, node.id)
    }

    suspend fun deleteNode(node: Node): String? {
        val service = hub.admins.firstOrNull { it.id == node.serviceId } ?: return "登录后才能删除"
        if (panel.service?.id != service.id) panel.open(service)
        return panel.send("DELETE", "nodes/${segment(node.id)}", done = spaced("已删除", node.name))
    }

    /** 切换到一个模块的第一页；脚本有菜单时打开菜单，没有时看它的通知。 */
    fun enter(module: Module) {
        val source = module.source
        when {
            !module.enabled -> configure(module)
            source?.menu == true -> menu.open(source)
            source != null -> hub.showSource(source)
            module.service != null -> enter(module.service)
            else -> tab = Tab.of(module.kind).first()
        }
    }

    /** 打开模块的设置：在用的服务是它自己的最后一个页面，脚本和停用的单独打开。 */
    fun configure(module: Module) {
        val service = module.service
        val page = Tab.settings(module.kind)
        when {
            !module.enabled || page == null -> {
                editingModule = module.key
                openSettings(SettingsPage.MODULE)
            }
            service != null && !service.isKomari && !service.viewable -> editService(service.id)
            else -> {
                settings = null
                if (service != null && page.outside) panel.open(service)
                tab = page
            }
        }
    }

    /** 打开服务的连接设置；[id] 为 [HubModel.NEW] 时接入新的，[kind] 是它的种类。 */
    fun editService(id: String, kind: String = "") {
        hub.editingService = id
        hub.newKind = kind
        openSettings(SettingsPage.SERVICE)
    }

    /** 在现在的页面上面再打开一页设置。 */
    fun openSettings(page: SettingsPage) {
        if (settings != page) settingsPages = settingsPages + page
    }

    /** 返回上一级；最后一级关闭后回到原来的模块。 */
    fun leaveSettings() {
        settingsPages = settingsPages.dropLast(1)
    }

    /** 进入一个服务，[target] 是它里面的某个页面；登录失效时先去重新登录。 */
    fun enter(service: HubService, target: String = "") {
        when {
            service.isKomari && !service.needsLogin -> tab = Tab.KOMARI
            service.isMail && service.viewable -> if (target == "accounts") openSettings(SettingsPage.CLAW_LINK) else tab = Tab.INBOX
            !service.viewable || service.kind !in PanelModel.KINDS -> editService(service.id)
            else -> {
                // 只写 hosts 时，看的是机器列表。
                panel.open(service, target.takeIf { it != "hosts" && it != "files" }.orEmpty())
                tab = Tab.under(service.kind, target)
            }
        }
    }

    /** 通知或告警说的那一项怎样打开；不知道是什么、或模块已经移除时为空。 */
    fun opener(about: About): (() -> Unit)? {
        if (about.type == About.NODE) {
            if (about.incident != null) return { hub.openIncident = about.incident }
            return hub.nodes.firstOrNull { it.serviceId == about.service && it.id == about.id }?.let { node -> { hub.openNode = node } }
        }
        if (about.type == About.RULE) return { openRule(about.id) }
        if (about.type == About.SCRIPT) return hub.scripts.firstOrNull { it.id == about.id && it.menu }?.let { script -> { menu.open(script) } }
        val target = about.target ?: return null
        return hub.services.orEmpty().firstOrNull { it.id == about.service && it.enabled }?.let { service -> { enter(service, target) } }
    }

    /** 从每日简报打开总览。 */
    fun openHome() {
        closeLayers()
        tab = Tab.HOME
    }

    /** 别的 App 分享过来、还没有接着做的。 */
    var shared by mutableStateOf<Pair<ShareTo, Shared>?>(null)

    /** 正在选放在网盘哪里的。 */
    var storing by mutableStateOf<Shared?>(null)

    /** 打开对应的页面并填好，仍由用户自己提交。 */
    fun takeShared() {
        val (to, what) = shared ?: return
        shared = null
        closeLayers()
        if (to == ShareTo.AI) return assistant.take(what)
        val service = hub.services?.firstOrNull { it.kind == to.kind && it.enabled } ?: return show("这个模块已停用或移除")
        if (to == ShareTo.DRIVE || to == ShareTo.BOOKMARK) {
            storing = what
            return
        }
        if (to == ShareTo.MAIL) {
            // 没写完的邮件不能盖掉。
            mail.draft = mail.draft.run { copy(subject = subject.ifEmpty { if (what.link != null) what.name else what.title }, body = listOf(body, what.text).filter { it.isNotBlank() }.joinToString("\n\n")) }
            return openMail(HubService.MAIL, service.id, WidgetViews.WRITE)
        }
        enter(service, when (to) {
            ShareTo.SUB -> "edit/sub/"
            ShareTo.RENEW -> "edit"
            else -> "new"
        })
        // 登录失效时先去重新登录，不留着内容。
        if (panel.service?.id == service.id) panel.given = what
    }

    /** 从上传的通知打开网盘的传输页。 */
    fun openTransfers() {
        closeLayers()
        val service = Transfers.items.firstOrNull()?.service
        val drive = hub.services?.firstOrNull { it.id == service } ?: service?.let { HubService(it, "openlist", "网盘", "", true) } ?: return
        panel.open(drive)
        tab = Tab.TRANSFERS
    }

    /** 打开自动处理里的一次运行。 */
    fun openRule(run: String) {
        closeLayers()
        rules.openRun = run
        openSettings(SettingsPage.RULES)
    }

    /** 从桌面组件点“写邮件”，页面准备好后打开。 */
    var writing by mutableStateOf(false)

    /**
     * 从通知或桌面组件打开一项，这时服务列表可能还没读到。[mail] 是邮件编号，为空时只打开收件页；
     * [kind] 是 Komari 时它是节点，是脚本时它是脚本的名称。
     */
    fun openMail(kind: String, id: String, mail: String) {
        if (kind == Module.SCRIPT) {
            val script = hub.scripts.firstOrNull { it.id == id }
            if (hub.sources != null && script?.enabled != true) return show("这个脚本已停用或移除")
            closeLayers()
            return menu.open(script ?: NoticeSource(id, "script", mail, NoticeLevel.RING, telegram = false, nightMute = false, token = null, lastAt = null, menu = true))
        }
        if (kind == About.RULE) return openRule(mail)
        val known = hub.services?.firstOrNull { it.id == id }
        if (hub.services != null && known?.enabled != true) return show("${if (kind == HubService.MAIL) "邮件" else if (kind == "mailpit") "这个 Mailpit" else known?.name ?: "这个模块"}已停用或移除")
        closeLayers()
        if (kind == Module.INCIDENT) {
            tab = Tab.KOMARI
            hub.openIncident = mail.toLongOrNull()
            return
        }
        if (kind == Module.KOMARI) {
            tab = Tab.KOMARI
            return hub.openWhenRead(mail)
        }
        if (kind == HubService.MAIL && mail == WidgetViews.WRITE) {
            this.mail.recall(id)
            tab = Tab.INBOX
            writing = true
            return
        }
        if (kind == HubService.MAIL) {
            this.mail.recall(id)
            tab = Tab.INBOX
            mail.toLongOrNull()?.let(this.mail::open)
            return
        }
        if (kind == "sites" && mail.isNotEmpty()) return enter(known ?: HubService(id, kind, SERVICE_NAMES[kind].orEmpty(), "", true), "sites/$mail")
        if (kind == "docker" && mail.isNotEmpty()) return enter(known ?: HubService(id, kind, SERVICE_NAMES[kind].orEmpty(), "", true), About(kind, id, mail, "").target.orEmpty())
        if (kind != "mailpit") return enter(known ?: HubService(id, kind, SERVICE_NAMES[kind].orEmpty(), "", true))
        panel.open(known ?: HubService(id, "mailpit", "Mailpit", "", true), if (mail.isEmpty()) "" else "message/$mail")
        tab = Tab.PIT_INBOX
    }

    fun arrangeModules(keys: List<String>) {
        order = order.arrange(keys)
        store.modules = order.save()
    }

    fun startWith(module: Module?) {
        start = module?.takeIf { it.key != Module.HOME }?.let { StartModule(it.key, it.kind, it.name) }
        store.start = start?.save()
    }

    /** 打开 App 时进入选好的模块；这时服务列表还没读到。 */
    private fun openStart() {
        val first = start?.takeIf { it.kind != Module.MAIL || mail.on } ?: return
        val page = Tab.of(first.kind).firstOrNull() ?: return
        if (page.outside) panel.open(HubService(first.key.removePrefix("svc-"), first.kind, first.name, "", true))
        tab = page
    }

    /** 正在看的服务被停用、移除或登录失效时回到总览，否则换成最新的内容。 */
    fun followService(services: List<HubService>) {
        mail.follow(services.firstOrNull { it.isMail })
        if (tab.kind == Module.MAIL && !mail.on) tab = Tab.HOME
        if (tab.kind == Module.KOMARI) if (hub.komari.isNullOrEmpty()) tab = Tab.HOME else if (tab !in dockTabs) tab = Tab.KOMARI
        val current = panel.service ?: return
        val latest = services.firstOrNull { it.id == current.id }
        if (latest != null && latest.enabled && (latest.viewable && (!latest.isKomari || latest.signed))) return panel.follow(latest)
        val watching = tab.outside
        panel.close()
        if (watching) tab = Tab.HOME
    }

    fun copy(text: String, message: String, secret: Boolean = false) {
        copyText(getApplication(), text, secret)
        show(message)
    }

    // ---------- 服务器设置 ----------

    /** 打开设置时读取；各项互不影响，先到先显示。 */
    fun loadServer() {
        val api = api() ?: return
        hub.loadServices()
        hub.loadSources()
        serverJob?.cancel()
        server = server.copy(error = null)
        serverJob = viewModelScope.launch {
            suspend fun read(block: suspend () -> Unit) {
                try {
                    block()
                } catch (error: IOException) {
                    val message = failure(error)
                    if (session != null) server = server.copy(error = message)
                }
            }
            launch { read { api.network().let { server = server.copy(network = it) } } }
            launch { read { api.telegram().let { server = server.copy(telegram = it) } } }
            launch { read { api.phones().let { server = server.copy(phones = it) } } }
        }
    }

    suspend fun saveNetwork(value: NetworkSettings): String? = action { api ->
        api.save(value).let { server = server.copy(network = it) }
        show("已保存")
    }

    suspend fun saveTelegram(value: TelegramSettings, token: String): String? = action { api ->
        api.saveTelegram(value, token).let { server = server.copy(telegram = it) }
        show("已保存")
    }

    suspend fun sendTelegram(text: String): String? = action { api ->
        api.sendTelegram(text.trim())
        show("已发送到 Telegram")
    }

    /** 移除旧版 App 登记的推送。 */
    suspend fun removeDevice(device: PushDevice): String? = action { api ->
        api.deletePush(device.id)
        server = server.copy(phones = server.phones?.let { all -> all.copy(others = all.others.filter { it.id != device.id }) })
        show(spaced("已移除", device.label))
    }

    suspend fun removePhone(phone: Phone): String? = action { api ->
        api.removePhone(phone.id)
        server = server.copy(phones = server.phones?.let { all -> all.copy(items = all.items.filter { it.id != phone.id }) })
        show(spaced("已退出", phone.name))
    }

    suspend fun removeOtherPhones(): String? = action { api ->
        api.removePhone("others")
        server = server.copy(phones = api.phones())
        show("已退出其他手机")
    }

    suspend fun renamePhone(phone: Phone, name: String): String? = action { api ->
        api.renamePhone(phone.id, name.trim())
        server = server.copy(phones = server.phones?.let { all -> all.copy(items = all.items.map { if (it.id == phone.id) it.copy(name = name.trim()) else it }) })
        show("已保存")
    }

    // ---------- 设置 ----------

    fun setNotify(on: Boolean) {
        store.notify = on
        applyChannel()
    }

    fun refreshNodesEvery(seconds: Int) {
        store.nodeSeconds = seconds
        nodeSeconds = seconds
    }

    fun showLine(name: String) {
        store.mapLine = name
        mapLine = name
    }

    fun moveHome(name: String) {
        store.mapHome = name
        mapHome = name
    }

    fun setFeel(on: Boolean) {
        store.feel = on
        feelOn = on
    }

    /**
     * 先从界面上拿掉，[UNDO_MS] 后才执行 [delete]，这期间可以撤销；失败时放回来并提示。
     *
     * 同时只留一项可以撤销，再删下一个时，上一个马上真正删除。
     */
    internal fun <K, T> later(text: String, removed: Removed<K, T>, key: K, item: T, fail: (IOException) -> String = ::failure, delete: suspend () -> Unit) {
        finishUndo()
        removed.hide(key, item)
        offer(Undo(text, { removed.restore(key) }) {
            try {
                delete()
                null
            } catch (error: IOException) {
                removed.restore(key)
                fail(error)
            }
        })
    }

    private fun offer(item: Undo) {
        undo = item
        undoJob = viewModelScope.launch {
            delay(UNDO_MS)
            finishUndo()
        }
    }

    fun cancelUndo() {
        undoJob?.cancel()
        undo?.back?.invoke()
        undo = null
    }

    /** 不再等待，马上真正删除；离开 App 时也要执行，免得删除落空。 */
    fun finishUndo() {
        val item = undo ?: return
        undo = null
        undoJob?.cancel()
        lasting.launch { item.run()?.let(::show) }
    }

    fun chooseIcon(next: AppIcon) {
        store.icon = next.id
        icon = next
    }

    /** 选择系统推送或常驻连接。 */
    fun setKeepConnected(on: Boolean) {
        store.keepConnected = on
        applyChannel()
    }

    fun showSample() {
        show("请回到桌面，5 秒后出现")
        val app = getApplication<Application>()
        viewModelScope.launch {
            delay(5000)
            Notifier.showSample(app)
        }
    }

    fun retryPush() {
        Push.sync(getApplication(), force = true)
    }

    private fun applyChannel() {
        val app = getApplication<Application>()
        MailService.sync(app)
        if (store.notify && !store.keepConnected) Push.sync(app, force = true) else Push.stop(app, session)
    }

    // ---------- 工具 ----------

    fun show(message: String) {
        toast = message
        toastJob?.cancel()
        toastJob = viewModelScope.launch {
            delay(2600)
            toast = null
        }
    }

    internal fun api(): Api? = session?.let { Api(it, kept) }

    /** 这台手机被退出或密码在别处改过时回到登录页，其余错误返回提示文字。 */
    internal fun failure(error: Throwable): String {
        if ((error as? ApiException)?.code == 401 && session != null) {
            val own = session?.token?.isNotEmpty() == true
            logout()
            show(if (own) error.readable() else "服务器密码已更改，请重新登录")
        }
        return error.readable()
    }

    internal suspend fun attempt(block: suspend CoroutineScope.() -> Unit) {
        try {
            parsing { coroutineScope(block) }
        } catch (error: IOException) {
            failure(error)
        }
    }

    /** 执行一次操作，返回失败原因。中途关掉页面不会打断它，这时改用提示告知失败。 */
    internal suspend fun action(block: suspend (Api) -> Unit): String? {
        val api = api() ?: return "请先登录"
        val work = viewModelScope.async {
            try {
                parsing { block(api) }
                null
            } catch (error: IOException) {
                failure(error)
            }
        }
        try {
            return work.await()
        } catch (closed: CancellationException) {
            viewModelScope.launch { work.await()?.let(::show) }
            throw closed
        }
    }

    // 放在最后：回复很快时会马上用到上面的全部内容。
    init {
        // 从 2.x 升级上来：原来登录的是邮件服务器，先让它停止推送，免得以后收到两份。
        store.takeOldSession()?.let { Push.stop(app, it) }
        if (session != null) openStart()
        Problems.place = { settings?.let { "设置" } ?: listOf(modules.firstOrNull { it.key == moduleKey }?.name.orEmpty(), tab.label).filter { it.isNotEmpty() }.distinct().joinToString(" · ") }
        dropPassword()
        viewModelScope.launch { Hub.changes.debounce(400).collect { reload() } }
        reload()
    }
}

/** 服务列表还没读到时，先用这个名称。 */
private val SERVICE_NAMES = mapOf("npm" to "反向代理", "substore" to "Sub-Store", "renewlet" to "Renewlet", "sites" to "网址监测", "docker" to "容器", "openlist" to "网盘")
