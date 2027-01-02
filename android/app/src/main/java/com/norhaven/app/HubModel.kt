package com.norhaven.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.graphics.Bitmap
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.norhaven.app.data.ApiException
import com.norhaven.app.data.Firing
import com.norhaven.app.data.HubService
import com.norhaven.app.data.MenuButton
import com.norhaven.app.data.LoginForm
import com.norhaven.app.data.LoginReply
import com.norhaven.app.data.Node
import com.norhaven.app.data.NodeHistory
import com.norhaven.app.data.NodeTrend
import com.norhaven.app.data.Notice
import com.norhaven.app.data.OpenIncident
import com.norhaven.app.data.NoticeLevel
import com.norhaven.app.data.NoticePage
import com.norhaven.app.data.NoticeSource
import com.norhaven.app.data.OTHER_AREA
import com.norhaven.app.data.ServiceAction
import com.norhaven.app.data.parsing
import com.norhaven.app.data.spaced
import com.norhaven.app.notify.Notifier
import com.norhaven.app.widget.Widgets
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 通知列表的筛选，同一时间只选一项。 */
data class NoticeFilter(val unread: Boolean = false, val alert: Boolean = false, val sourceId: String? = null)

/** 节点的排序；离线的始终在最前。 */
enum class NodeSort(val label: String) { NAME("名称"), CPU("CPU 占用"), RAM("内存占用"), DISK("硬盘占用"), SPEED("网速") }

/** 管理中心的内容：接入的服务、节点和通知。 */
class HubModel(private val model: AppModel, private val scope: CoroutineScope) {
    /** 接入的服务；null 表示还没读到。 */
    var services by mutableStateOf<List<HubService>?>(null)
        private set
    var servicesError by mutableStateOf<String?>(null)
        private set

    /** 服务器能否保存账号登录信息；还没读到时为 null。 */
    var encryption by mutableStateOf<Boolean?>(null)
        private set

    /** 在用的服务。 */
    val active by derivedStateOf { services?.filter { it.enabled } }
    val komari by derivedStateOf { active?.filter { it.isKomari } }
    val allKomari get() = services.orEmpty().filter { it.isKomari }

    /** 用管理员账号登录了的 Komari，可以管理节点；登录失效时只能查看。 */
    val admins by derivedStateOf { komari.orEmpty().filter { it.signed && !it.needsLogin } }
    val nodes by derivedStateOf { active.orEmpty().flatMap { it.nodes.orEmpty() } }

    // 节点列表的筛选。
    var onlyOffline by mutableStateOf(false)
        private set
    var area by mutableStateOf<String?>(null)
        private set
    var group by mutableStateOf<String?>(null)
    var sort by mutableStateOf<NodeSort?>(null)
    var nodeKeyword by mutableStateOf("")

    /** 正在查看的节点，为空时没有打开。 */
    var openNode by mutableStateOf<Node?>(null)

    /** 正在查看的一次离线。 */
    var openIncident by mutableStateOf<Long?>(null)

    /** 还没结束的离线。 */
    var incidents by mutableStateOf<List<OpenIncident>>(emptyList())
        private set

    /** 正在发生的告警。 */
    var alerts by mutableStateOf<List<Firing>>(emptyList())
        private set

    private var wanted = ""

    /** 从桌面组件打开节点 [key]；节点还没读到时，读到了再打开。 */
    fun openWhenRead(key: String) {
        openNode = nodes.firstOrNull { it.key == key }
        wanted = if (openNode == null) key else ""
    }

    /** 刚删除的通知。 */
    private val removed = Removed<Long, Notice>()
    private var allNotices by mutableStateOf(ListState<Notice>())
    val notices: ListState<Notice> get() = allNotices.copy(items = allNotices.items.filter { it.id !in removed }, total = maxOf(0, allNotices.total - removed.count { true }))
    private var allRecent by mutableStateOf<List<Notice>>(emptyList())
    val recent: List<Notice> get() = allRecent.filter { it.id !in removed }
    var recentLoaded by mutableStateOf(false)
        private set
    private var allUnread by mutableStateOf(0)
    val unread get() = maxOf(0, allUnread - removed.count { it.unread })
    var filter by mutableStateOf(ALL)
        private set
    var keyword by mutableStateOf("")
        private set
    var opened by mutableStateOf<Notice?>(null)

    var sources by mutableStateOf<List<NoticeSource>?>(null)
        private set
    var sourcesError by mutableStateOf<String?>(null)
        private set

    /** 正在修改连接设置的服务；[NEW] 表示接入新的，[newKind] 是要接入的种类。 */
    var editingService by mutableStateOf<String?>(null)
    var newKind by mutableStateOf("")

    private var servicesJob: Job? = null
    private var recentJob: Job? = null
    private var noticesJob: Job? = null

    fun clear() {
        listOf(servicesJob, recentJob, noticesJob).forEach { it?.cancel() }
        services = null
        alerts = emptyList()
        incidents = emptyList()
        openIncident = null
        servicesError = null
        encryption = null
        trends = emptyMap()
        trendless = emptySet()
        showArea(null)
        group = null
        sort = null
        nodeKeyword = ""
        openNode = null
        allNotices = ListState()
        allRecent = emptyList()
        recentLoaded = false
        allUnread = 0
        removed.clear()
        filter = ALL
        keyword = ""
        opened = null
        sources = null
        sourcesError = null
        Pictures.clear(model.getApplication())
        editingService = null
        newKind = ""
    }

    fun reload() {
        loadServices()
        loadRecent()
        if (allNotices.loaded || model.tab == Tab.NOTICES) loadNotices(reset = false)
        loadSources()
    }

    suspend fun join() = listOf(servicesJob, recentJob, noticesJob).forEach { it?.join() }

    // ---------- 服务和节点 ----------

    /** 上一次还没读完时不重复读取。 */
    fun loadServices() {
        val api = model.api() ?: return
        if (servicesJob?.isActive == true) return
        servicesJob = scope.launch {
            try {
                val overview = api.hubOverview()
                val first = services == null
                services = overview.services
                alerts = overview.alerts
                incidents = overview.incidents
                if (first && model.tab == Tab.HOME) model.board.load()
                encryption = overview.encryption
                servicesError = null
                model.followService(overview.services)
                if (model.lostAt == null) model.followTroubles(overview)
                if (!recentLoaded) loadRecent()
                openNode = openNode?.let { old -> nodes.firstOrNull { it.key == old.key } ?: old } ?: nodes.firstOrNull { it.key == wanted }?.takeIf { model.tab == Tab.KOMARI }
                wanted = ""
                if (group != null && nodes.none { it.group == group }) group = null
                if (area != null && nodes.none { it.area == area }) area = null
                if (nodes.all { it.online }) onlyOffline = false
            } catch (error: IOException) {
                servicesError = model.failure(error)
            }
        }
    }

    /** 列表里的走势，按 [Node.key] 查。 */
    var trends by mutableStateOf<Map<String, NodeTrend>>(emptyMap())
        private set
    /** 没有读到走势的服务，例如服务器还是旧版；它们的节点只写数值。 */
    var trendless by mutableStateOf<Set<String>>(emptySet())
        private set

    suspend fun loadTrends() {
        val api = model.api() ?: return
        coroutineScope {
            komari.orEmpty().filter { it.nodes.orEmpty().isNotEmpty() }.forEach { service ->
                launch {
                    try {
                        val found = parsing { api.nodeTrends(service.id) }.mapKeys { "${service.id}/${it.key}" }
                        // 读取期间可能已经退出登录或移除了它。
                        if (komari.orEmpty().none { it.id == service.id }) return@launch
                        trends = trends.filterKeys { !it.startsWith("${service.id}/") } + found
                        trendless = trendless - service.id
                    } catch (error: IOException) {
                        model.failure(error)
                        // 已经画出来的留着，下次再读。
                        if (trends.keys.none { it.startsWith("${service.id}/") }) trendless = trendless + service.id
                    }
                }
            }
        }
    }

    fun showArea(value: String?) {
        area = value
        onlyOffline = false
    }

    fun showOffline() {
        area = null
        onlyOffline = true
    }

    /** 分组和其中的节点数，没有分组的节点不计。 */
    val nodeGroups get() = nodes.filter { it.group.isNotEmpty() }.groupingBy { it.group }.eachCount().toList()

    /** 当前分组里的节点，筛选项上的数量按它计算。 */
    val groupNodes get() = if (group == null) nodes else nodes.filter { it.group == group }

    /** 大洲和其中的节点数，多的在前。 */
    val areas get() = groupNodes.groupingBy { it.area }.eachCount().toList().sortedWith(compareBy({ it.first == OTHER_AREA }, { -it.second }))

    val shownNodes: List<Node>
        get() {
            val word = nodeKeyword.trim()
            val picked = groupNodes.filter {
                (!onlyOffline || !it.online) && (area == null || it.area == area) &&
                    (word.isEmpty() || it.matches(word))
            }
            val sorted = when (sort) {
                null -> picked
                NodeSort.NAME -> picked.sortedBy { it.name.lowercase() }
                NodeSort.CPU -> picked.sortedByDescending { it.cpu ?: -1.0 }
                NodeSort.RAM -> picked.sortedByDescending { it.ramShare ?: -1.0 }
                NodeSort.DISK -> picked.sortedByDescending { it.diskShare ?: -1.0 }
                NodeSort.SPEED -> picked.sortedByDescending { (it.netIn ?: 0) + (it.netOut ?: 0) }
            }
            return sorted.sortedBy { it.online }
        }

    /** 读取失败时抛出异常。 */
    suspend fun history(node: Node, hours: Int): NodeHistory = model.api()?.nodeHistory(node, hours) ?: throw ApiException(0, "请先登录")

    /** 能连上时返回节点数，否则返回失败原因。 */
    suspend fun test(url: String, secret: String): Pair<Int?, String?> {
        var count: Int? = null
        val error = model.action { count = it.testService(url, secret) }
        return count to error
    }

    /** [secret] 为空时，修改保留原来的密钥，新建按公开站点处理；从登录改成只查看时也当作公开站点。 */
    suspend fun saveService(old: HubService?, name: String, url: String, secret: String): String? = model.action { api ->
        val saved = api.saveService(old?.id, name, url, secret.ifBlank { null } ?: if (old == null || old.signed) "" else null)
        val others = services.orEmpty()
        services = if (old == null) others + saved else others.map { if (it.id == saved.id) saved else it }
        refresh()
        model.show(if (old == null) spaced("已添加", saved.name) else "已保存")
    }

    /** 登录并保存服务；[onCode] 在还需要验证码时调用。 */
    suspend fun login(old: HubService?, form: LoginForm, onCode: (LoginReply) -> Unit): String? = model.action { api ->
        val reply = api.loginService(old?.id, form)
        if (reply.service != null) loggedIn(old, reply.service) else onCode(reply)
    }

    suspend fun enterCode(old: HubService?, ticket: String, code: String): String? = model.action { api ->
        api.enterServiceCode(ticket, code).service?.let { loggedIn(old, it) }
    }

    private fun loggedIn(old: HubService?, saved: HubService) {
        // 概况要等下一次读取，先显示为正在读取。
        services = services.orEmpty().filter { it.id != saved.id } + saved
        if (saved.isMail) model.mail.follow(saved)
        refresh()
        if (saved.kind == "mailpit") regroup()
        model.show(if (old == null) spaced("已接入", saved.name) else if (old.isKomari && !old.signed) spaced("已登录", saved.name) else spaced("已重新登录", saved.name))
    }

    /** 在服务里做了修改后，重新读取它的概况。 */
    fun refreshServices() {
        servicesJob?.cancel()
        loadServices()
    }

    /** 读取失败时抛出异常。 */
    suspend fun actions(service: HubService): List<ServiceAction> = model.api()?.serviceActions(service.id) ?: throw ApiException(0, "请先登录")

    /** 用账号接入的服务只改名称，不用重新登录。 */
    suspend fun rename(old: HubService, name: String): String? = model.action { api ->
        val saved = api.saveService(old.id, name, old.baseUrl, null)
        services = services?.map { if (it.id == saved.id) it.copy(name = saved.name) else it }
        refresh()
        model.show("已保存")
    }

    /** 先改界面，保存失败再恢复。 */
    fun enable(targets: List<HubService>, on: Boolean) {
        fun mark(ids: Set<String>, value: Boolean) {
            services = services?.map { if (it.id in ids) it.copy(enabled = value) else it }
        }
        servicesJob?.cancel()
        mark(targets.mapTo(HashSet()) { it.id }, on)
        // 启用时等服务器保存好、重新读到它以后再去读内容，太早会读取失败。
        if (!on) services?.let(model::followService)
        scope.launch {
            for (service in targets) {
                val error = model.action { it.enableService(service.id, on) }
                if (error != null) {
                    mark(setOf(service.id), !on)
                    model.show(error)
                }
            }
            refresh()
            model.board.load()
        }
    }

    suspend fun deleteService(service: HubService): String? = model.action { api ->
        api.deleteService(service.id)
        services = services?.filter { it.id != service.id }
        services?.let(model::followService)
        refresh()
        if (service.kind == "mailpit") regroup()
        model.show(spaced("已移除", service.name))
    }

    /** “邮件”里要不要包括 Mailpit 的，由服务器在读取概况时判断，所以等它读完。 */
    private fun regroup() = scope.launch {
        servicesJob?.join()
        model.mail.regroup()
    }

    /** 服务有变动后重新读取；正在进行的读取可能还是旧内容，先停掉。 */
    private fun refresh() {
        servicesJob?.cancel()
        loadServices()
        loadSources()
    }

    // ---------- 通知 ----------

    /** 处理过通知里的按钮后，重新读取通知上的按钮。 */
    fun refreshNotices() {
        loadRecent()
        if (allNotices.loaded) loadNotices(reset = false)
    }

    private fun loadRecent() {
        val api = model.api() ?: return
        recentJob?.cancel()
        recentJob = scope.launch {
            try {
                val page = api.notices(limit = RECENT)
                allRecent = page.items
                recentLoaded = true
                allUnread = page.unread
            } catch (error: IOException) {
                // 总览里少一块内容即可，不另外提示。
                model.failure(error)
            }
        }
    }

    fun choose(next: NoticeFilter) {
        filter = next
        loadNotices(reset = true)
    }

    /** 只看一个来源的通知。 */
    fun showSource(source: NoticeSource) {
        model.tab = Tab.NOTICES
        choose(NoticeFilter(sourceId = source.id))
    }

    fun search(text: String) {
        keyword = text
        loadNotices(reset = true, wait = 300)
    }

    fun loadNotices(reset: Boolean, wait: Long = 0) {
        if (reset) allNotices = ListState(loading = true)
        noticesJob?.cancel()
        noticesJob = scope.launch {
            delay(wait)
            fetch(0)
        }
    }

    fun moreNotices() {
        if (!allNotices.canGrow || noticesJob?.isActive == true) return
        allNotices = allNotices.copy(loading = true)
        // 看“未读”时，读过的已经不在服务器的结果里，按还没读的条数接着往下读，才不会漏掉。
        val from = if (filter.unread) allNotices.items.count { it.unread } else allNotices.offset
        noticesJob = scope.launch { fetch(from) }
    }

    fun retryNotices() {
        allNotices = allNotices.copy(tailError = null)
        moreNotices()
    }

    private suspend fun fetch(offset: Int) {
        val api = model.api() ?: return
        try {
            val page: NoticePage = api.notices(PAGE, offset, unread = filter.unread, alert = filter.alert, sourceId = filter.sourceId, keyword = keyword)
            allUnread = page.unread
            val before = if (offset == 0) emptyList() else allNotices.items
            val known = before.mapTo(HashSet()) { it.id }
            val merged = before + page.items.filter { it.id !in known }
            // 静默刷新时保留已经翻出来的更早内容。
            val edge = merged.lastOrNull()?.id
            val older = if (offset == 0 && edge != null) allNotices.items.filter { it.id < edge } else emptyList()
            // 往后读到的一页是空的，说明没有更早的了。
            val end = if (offset > 0 && page.items.isEmpty()) offset else page.total
            allNotices = ListState(merged + older, if (older.isEmpty()) offset + page.items.size else allNotices.offset, end, loaded = true, round = allNotices.round + 1)
        } catch (error: IOException) {
            allNotices = allNotices.failed(offset, model.failure(error))
        }
    }

    fun open(notice: Notice) {
        opened = notice
        markRead(notice)
    }

    /** 在通知栏里点了脚本的按钮，等用户确认的那一个。 */
    var pressing by mutableStateOf<Pair<Notice, MenuButton>?>(null)

    /** 从系统通知打开；[button] 是点的脚本按钮，会改变东西的先确认，其余的直接打开它的页面。 */
    fun open(id: Long, button: String? = null) {
        model.closeLayers()
        model.tab = Tab.NOTICES
        fun follow(notice: Notice) {
            val chosen = notice.page?.buttons?.flatten()?.firstOrNull { it.data != null && it.text.startsWith(button ?: return@firstOrNull false) }
            when {
                chosen == null -> this.open(notice)
                chosen.isRisky || chosen.isAction -> {
                    markRead(notice)
                    pressing = notice to chosen
                }
                else -> {
                    markRead(notice)
                    model.menu.open(notice, chosen)
                }
            }
        }
        val known = (allNotices.items + allRecent).firstOrNull { it.id == id }
        if (known != null) return follow(known)
        val api = model.api() ?: return
        scope.launch {
            try {
                // 只取它和更新的通知，最后一条就是它。
                api.notices(limit = 200, after = id - 1).items.firstOrNull { it.id == id }?.let(::follow) ?: model.show("这条通知已被删除")
            } catch (error: IOException) {
                model.show(model.failure(error))
            }
        }
    }

    fun markRead(notice: Notice) {
        Notifier.cancelNotice(model.getApplication(), notice.id)
        if (!notice.unread) return
        val api = model.api() ?: return
        change { if (it.id == notice.id) it.copy(unread = false) else it }
        allUnread = maxOf(0, allUnread - 1)
        scope.launch {
            try {
                api.readNotices(notice.id)
            } catch (error: IOException) {
                model.failure(error)
                loadRecent()
            }
        }
    }

    /** 选了来源时只标记这个来源的。 */
    suspend fun markAllRead(): String? = model.action { api ->
        val count = api.readNotices(sourceId = filter.sourceId)
        if (filter.sourceId == null) Notifier.cancelNotices(model.getApplication())
        change { if (filter.sourceId == null || it.sourceId == filter.sourceId) it.copy(unread = false) else it }
        loadRecent()
        loadNotices(reset = filter.unread)
        model.show(if (count > 0) "已标记 $count 条为已读" else "没有未读通知")
    }

    /** 几秒内可以撤销。 */
    fun remove(notice: Notice) {
        val api = model.api() ?: return
        Notifier.cancelNotice(model.getApplication(), notice.id)
        if (opened?.id == notice.id) opened = null
        model.later("已删除“${notice.title}”", removed, notice.id, notice) {
            api.deleteNotice(notice.id)
            allNotices = allNotices.without { it.id == notice.id }
            if (notice.unread) allUnread = maxOf(0, allUnread - 1)
            removed.settle(notice.id)
            loadRecent()
        }
    }

    private fun change(block: (Notice) -> Notice) {
        allNotices = allNotices.copy(items = allNotices.items.map(block))
        allRecent = allRecent.map(block)
    }

    // ---------- 来源 ----------

    fun loadSources() {
        val api = model.api() ?: return
        scope.launch {
            try {
                sources = api.noticeSources()
                sourcesError = null
                Pictures.sync(model.getApplication(), api, sources.orEmpty())
            } catch (error: IOException) {
                sourcesError = model.failure(error)
            }
        }
    }

    /** 脚本，每个都是一个模块。 */
    val scripts get() = sources.orEmpty().filter { it.fromScript }

    fun source(id: String?) = sources?.firstOrNull { it.id == id }

    /** 已经读到的通知里，这个来源最新的一条；告警总是红色，不算。 */
    fun latest(source: NoticeSource) = (allRecent + allNotices.items).filter { it.sourceId == source.id && !it.alert }.maxByOrNull { it.id }

    /** 换图标和颜色，传空的恢复自动，有 [picture] 时用图片；桌面组件上的脚本按钮也跟着变。 */
    suspend fun restyle(source: NoticeSource, icon: String, hue: String, picture: Bitmap? = null): String? = model.action { api ->
        keep(api.styleSource(source.id, icon, hue, picture?.let { withContext(Dispatchers.IO) { Pictures.pack(it) } }))
        Pictures.sync(model.getApplication(), api, sources.orEmpty())
        Widgets.refresh(model.getApplication())
    }

    /** 取网站的图标交给 [onFound]，[url] 为空时取这个服务自己的。 */
    suspend fun siteIcon(source: NoticeSource, url: String, onFound: (Bitmap) -> Unit): String? = model.action { api ->
        val raw = api.siteIcon(source.id, url)
        val image = try {
            withContext(Dispatchers.IO) { Pictures.open(raw) }
        } catch (_: IOException) {
            throw ApiException(0, "这个网站的图标打不开，可以从相册选一张")
        }
        onFound(image)
    }

    /** 添加后打开它的设置，里面有要填进脚本的地址。 */
    suspend fun addSource(name: String): String? = model.action { api ->
        val added = api.addSource(name)
        sources = sources.orEmpty() + added
        model.editingModule = "menu-${added.id}"
        model.openSettings(SettingsPage.MODULE)
        model.show(spaced("已添加", added.name))
    }

    /** 先改界面，保存失败再恢复。 */
    fun enable(source: NoticeSource, on: Boolean) {
        keep(source.copy(enabled = on))
        scope.launch {
            val error = model.action { it.enableSource(source.id, on) }
            if (error != null) {
                keep(source)
                model.show(error)
            }
        }
    }

    suspend fun saveSource(value: NoticeSource): String? = model.action { api -> keep(api.saveSource(value)) }

    fun setLevel(source: NoticeSource, level: NoticeLevel) = change(source.copy(level = level))

    /** 先改界面，保存失败再恢复。 */
    fun change(value: NoticeSource) {
        val old = source(value.id)
        keep(value)
        scope.launch {
            saveSource(value)?.let {
                if (old != null) keep(old)
                model.show(it)
            }
        }
    }

    suspend fun renewToken(source: NoticeSource): String? = model.action { api ->
        keep(api.renewToken(source.id))
        model.show("已更换 Token，记得改脚本")
    }

    suspend fun testSource(source: NoticeSource): String? = model.action { api ->
        api.testSource(source.id)
        loadRecent()
        model.show("已发送测试通知")
    }

    suspend fun deleteSource(source: NoticeSource): String? = model.action { api ->
        api.deleteSource(source.id)
        sources = sources?.filter { it.id != source.id }
        if (filter.sourceId == source.id) choose(ALL)
        model.show(spaced("已移除", source.name))
    }

    private fun keep(value: NoticeSource) {
        sources = sources?.map { if (it.id == value.id) value else it }
    }

    companion object {
        val ALL = NoticeFilter()
        const val NEW = ""
        private const val PAGE = 50
        private const val RECENT = 5
    }
}
