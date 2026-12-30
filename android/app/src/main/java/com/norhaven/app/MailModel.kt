package com.norhaven.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.norhaven.app.data.ApiException
import com.norhaven.app.data.Attachment
import com.norhaven.app.data.Connection
import com.norhaven.app.data.DayCount
import com.norhaven.app.data.DuckAccount
import com.norhaven.app.data.DuckAddress
import com.norhaven.app.data.HubService
import com.norhaven.app.data.Listener
import com.norhaven.app.data.MAILPIT
import com.norhaven.app.data.Mail
import com.norhaven.app.data.MailApi
import com.norhaven.app.data.MailDetail
import com.norhaven.app.data.MailStats
import com.norhaven.app.data.Mailbox
import com.norhaven.app.data.MailboxSummary
import com.norhaven.app.data.NetworkSettings
import com.norhaven.app.data.SyncSettings
import com.norhaven.app.data.TelegramSettings
import com.norhaven.app.data.spaced
import java.io.IOException
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class FilterKind { ALL, UNREAD, CODE, CONNECTION }

data class Filter(val kind: FilterKind, val label: String, val connectionId: String? = null)

data class HomeState(
    val codes: List<Mail> = emptyList(),
    /** 最近收到的几封。 */
    val recent: List<Mail> = emptyList(),
    val unreadTotal: Int = 0,
    val loaded: Boolean = false,
    val error: String? = null,
)

/** ClawEmail 上的设置；还没读到的项为 null。 */
data class MailServer(
    val connections: List<Connection>? = null,
    val sync: SyncSettings? = null,
    val network: NetworkSettings? = null,
    val telegram: TelegramSettings? = null,
    val error: String? = null,
)

/** 还没发出的邮件，关掉写信面板后仍然保留。 */
data class Draft(
    val from: String? = null,
    val to: String = "",
    val cc: String = "",
    val bcc: String = "",
    val subject: String = "",
    val body: String = "",
    val html: Boolean = false,
)

data class DetailState(val id: Long, val mail: Mail?, val detail: MailDetail? = null, val error: String? = null)

/** 邮件模块：收件、Duck 地址、邮箱和它们的设置，内容来自添加的那个 ClawEmail。停用或要重新登录时不读取任何内容。 */
class MailModel(private val app: AppModel, private val work: CoroutineScope) {
    var scope by mutableStateOf<Mailbox?>(null)
        private set
    var mailboxes by mutableStateOf<List<Mailbox>>(emptyList())
        private set

    /** 刚删除的邮件。 */
    private val removed = Removed<Long, Mail>()
    private var allHome by mutableStateOf(HomeState())
    val home: HomeState
        get() = allHome.copy(
            codes = allHome.codes.filter { it.id !in removed }, recent = allHome.recent.filter { it.id !in removed },
            unreadTotal = maxOf(0, allHome.unreadTotal - removed.count { it.unread }),
        )

    /** 最近七天每天收到几封，最后一天是今天；还没读到时为空。 */
    var days by mutableStateOf<List<DayCount>>(emptyList())
        private set

    /** 收件页当前范围内的未读数。 */
    private var allUnread by mutableStateOf(0)
    val scopeUnread get() = maxOf(0, allUnread - removed.count { it.unread })
    var filter by mutableStateOf(ALL)
        private set
    var keyword by mutableStateOf("")
        private set
    private var allInbox by mutableStateOf(ListState<Mail>())
    val inbox: ListState<Mail> get() = allInbox.copy(items = allInbox.items.filter { it.id !in removed }, total = maxOf(0, allInbox.total - removed.count { true }))
    var detail by mutableStateOf<DetailState?>(null)
        private set

    var duckAccounts by mutableStateOf<List<DuckAccount>>(emptyList())
        private set
    var duckAccount by mutableStateOf<String?>(null)
        private set
    var duckKeyword by mutableStateOf("")
        private set

    /** “邮箱”页的搜索。 */
    var boxKeyword by mutableStateOf("")
    private val removedDuck = Removed<Long, DuckAddress>()
    private var allDuck by mutableStateOf(ListState<DuckAddress>())
    val duck: ListState<DuckAddress> get() = allDuck.copy(items = allDuck.items.filter { it.id !in removedDuck }, total = maxOf(0, allDuck.total - removedDuck.count { true }))

    var server by mutableStateOf(MailServer())
        private set
    var draft by mutableStateOf(Draft())

    private var homeJob: Job? = null
    private var inboxJob: Job? = null
    private var duckJob: Job? = null
    private var serverJob: Job? = null

    /** 添加的 ClawEmail；没有添加时为空。 */
    var service by mutableStateOf(remembered())
        private set
    val on get() = service?.run { enabled && viewable } == true

    private fun remembered(): HubService? = app.store.mail?.split('\n', limit = 2)?.takeIf { it.size == 2 }?.let { (id, name) -> HubService(id, HubService.MAIL, name, "", true) }

    /** 服务列表还没读到时，先按记得的来；从通知进来时编号是已知的。 */
    fun recall(id: String? = null) {
        if (id == null || service?.id != id) service = if (id == null) remembered() else HubService(id, HubService.MAIL, "邮件", "", true)
    }

    /** 换成刚读到的内容；停用、移除、换了一个或要重新登录时，清掉原来的邮件。 */
    fun follow(next: HubService?) {
        val was = service?.id.takeIf { on }
        service = next
        app.store.mail = next?.takeIf { on }?.let { "${it.id}\n${it.name}" }
        val now = next?.id?.takeIf { on }
        if (now == was) return
        clear()
        if (now != null) reload()
    }

    /** 退出登录。 */
    fun leave() {
        clear()
        service = null
    }

    private fun api(): MailApi? = service?.takeIf { on }?.let { one -> app.api()?.let { MailApi(it, one.id) } }

    /** ClawEmail 的密码换过时，马上重新读取它的状态，好让用户知道要重新登录。 */
    private fun failure(error: IOException): String {
        if ((error as? ApiException)?.code == 409) app.hub.refreshServices()
        return app.failure(error)
    }

    private suspend fun attempt(block: suspend CoroutineScope.() -> Unit) = try {
        coroutineScope(block)
    } catch (error: IOException) {
        failure(error)
        Unit
    }

    private suspend fun action(block: suspend (MailApi) -> Unit): String? = app.action {
        try {
            block(api() ?: throw ApiException(0, "邮件还没有连接"))
        } catch (error: IOException) {
            failure(error)
            throw error
        }
    }

    // ---------- 读取 ----------

    fun clear() {
        listOf(homeJob, inboxJob, duckJob, serverJob).forEach { it?.cancel() }
        removed.clear()
        removedDuck.clear()
        server = MailServer()
        draft = Draft()
        allUnread = 0
        allHome = HomeState()
        days = emptyList()
        allInbox = ListState()
        allDuck = ListState()
        duckAccounts = emptyList()
        mailboxes = emptyList()
        detail = null
        scope = null
        filter = ALL
        keyword = ""
        duckKeyword = ""
        duckAccount = null
    }

    /** 静默刷新当前内容，不清空已显示的列表。 */
    fun reload() {
        if (!on) return
        loadHome()
        loadInbox(reset = false)
        if (app.tab == Tab.INBOX) loadDays()
        if (mailboxes.isEmpty()) loadMailboxes()
        if (allDuck.loaded || app.tab == Tab.DUCK) loadDuck(reset = false)
        loadConnections()
    }

    /** 下拉刷新时让 ClawEmail 先从各邮箱收取一次。 */
    suspend fun collect() {
        if (!on) return
        attempt { api()?.mails(limit = 1, connectionId = scope?.connectionId, mailbox = scope?.email, sync = true) }
    }

    /** 单独接入或移除 Mailpit 后，这里要不要包括它的邮件会跟着变。 */
    fun regroup() {
        if (!on) return
        scope = null
        loadHome()
        loadInbox(reset = true)
        loadMailboxes()
        loadDays()
    }

    suspend fun join() = listOf(homeJob, inboxJob, duckJob).forEach { it?.join() }

    /** 需要处理的事项里要提示断开的 Claw 账号。 */
    private fun loadConnections() {
        val api = api() ?: return
        // 先等结果再复制：直接写在 copy 里会用等待前的旧内容，盖掉这期间读到的其他设置。
        work.launch { attempt { api.connections().let { server = server.copy(connections = it) } } }
    }

    /** 打开邮件的设置时读取；各项互不影响，先到先显示。 */
    fun loadServer() {
        val api = api() ?: return
        if (!on) return
        loadMailboxes()
        loadDuckAccounts()
        serverJob?.cancel()
        server = server.copy(error = null)
        serverJob = work.launch {
            suspend fun read(block: suspend () -> Unit) {
                try {
                    block()
                } catch (error: IOException) {
                    val message = failure(error)
                    if (app.session != null) server = server.copy(error = message)
                }
            }
            launch { read { api.connections().let { server = server.copy(connections = it) } } }
            launch { read { api.syncSettings().let { server = server.copy(sync = it) } } }
            launch { read { api.network().let { server = server.copy(network = it) } } }
            launch { read { api.telegram().let { server = server.copy(telegram = it) } } }
        }
    }

    val filters: List<Filter>
        get() {
            val claw = mailboxes.mapNotNull { it.connectionId }.filter { it != MAILPIT }.distinct()
            return buildList {
                add(ALL)
                add(UNREAD)
                add(CODE)
                claw.forEachIndexed { index, id -> add(Filter(FilterKind.CONNECTION, if (claw.size == 1) "Claw" else "Claw ${index + 1}", id)) }
            }
        }

    fun chooseScope(mailbox: Mailbox?) {
        scope = mailbox
        if (mailbox != null && filter.kind == FilterKind.CONNECTION) filter = ALL
        loadHome()
        loadInbox(reset = true)
    }

    /** 只看某个邮箱的邮件，清掉原来的筛选和搜索。 */
    fun showMailbox(box: Mailbox?) {
        keyword = ""
        filter = ALL
        chooseScope(box)
        openInbox()
        app.settings = null
    }

    fun openInbox(next: Filter = filter) {
        if (next != filter) chooseFilter(next)
        app.tab = Tab.INBOX
    }

    /** 先读取最新的，避免复制到上次打开时的旧验证码。 */
    fun copyLatestCode() {
        work.launch {
            action { api ->
                val code = buildHome(api.mails(limit = 40).items, 0, Instant.now()).codes.firstOrNull()?.code
                if (code != null) app.copy(code, "已复制 $code", secret = true) else app.show("最近一小时没有收到验证码")
            }?.let(app::show)
        }
    }

    /** 收件页最上面的柱状图；读不到时不显示。 */
    fun loadDays() {
        val api = api() ?: return
        if (on) work.launch { attempt { api.daily(7).let { days = it } } }
    }

    private fun loadHome() {
        val api = api() ?: return
        homeJob?.cancel()
        homeJob = work.launch {
            try {
                coroutineScope {
                    // 总览始终看全部邮箱，收件页的未读数按所选邮箱计算。
                    val recent = async { api.mails(limit = 40) }
                    val unread = async { api.mails(limit = 1, unread = true).total }
                    val within = scope?.let { async { api.mails(limit = 1, unread = true, connectionId = it.connectionId, mailbox = it.email).total } } ?: unread
                    allHome = buildHome(recent.await().items, unread.await(), Instant.now())
                    allUnread = within.await()
                }
            } catch (error: IOException) {
                allHome = allHome.copy(error = failure(error))
            }
        }
    }

    fun chooseFilter(next: Filter) {
        filter = next
        if (next.kind == FilterKind.CONNECTION) scope = null
        loadInbox(reset = true)
    }

    fun search(text: String) {
        keyword = text
        loadInbox(reset = true, wait = 300)
    }

    fun loadInbox(reset: Boolean, wait: Long = 0) {
        if (reset) allInbox = ListState(loading = true)
        inboxJob?.cancel()
        inboxJob = work.launch {
            delay(wait)
            fetchInbox(0)
        }
    }

    fun moreInbox() {
        if (!allInbox.canGrow || inboxJob?.isActive == true) return
        allInbox = allInbox.copy(loading = true)
        // 看“未读”时，读过的已经不在服务器的结果里，按还没读的条数接着往下读，才不会漏掉。
        val from = if (filter.kind == FilterKind.UNREAD) allInbox.items.count { it.unread } else allInbox.offset
        inboxJob = work.launch { fetchInbox(from) }
    }

    fun retryInbox() {
        allInbox = allInbox.copy(tailError = null)
        moreInbox()
    }

    private suspend fun fetchInbox(offset: Int) {
        val api = api() ?: return
        val current = filter
        val onlyCodes = current.kind == FilterKind.CODE
        val limit = if (onlyCodes) CODE_SCAN / 2 else PAGE
        try {
            val page = api.mails(
                limit = limit,
                offset = offset,
                unread = current.kind == FilterKind.UNREAD,
                keyword = keyword,
                connectionId = scope?.connectionId ?: current.connectionId,
                mailbox = scope?.email,
            )
            val items = if (onlyCodes) page.items.filter { it.code != null } else page.items
            val total = if (onlyCodes) minOf(page.total, CODE_SCAN) else page.total
            allInbox = if (offset == 0) {
                val merged = mergeHead(items, allInbox.items)
                ListState(merged, if (merged.size > items.size) allInbox.offset else page.items.size, total, loaded = true, round = allInbox.round + 1)
            } else {
                val known = allInbox.items.mapTo(HashSet()) { it.id }
                // 这一页是空的，说明后面没有了。
                val end = if (page.items.isEmpty()) offset else total
                allInbox.copy(items = allInbox.items + items.filter { it.id !in known }, offset = offset + page.items.size, total = end, loading = false, error = null, round = allInbox.round + 1)
            }
        } catch (error: IOException) {
            allInbox = allInbox.failed(offset, failure(error))
        }
    }

    fun loadMailboxes() {
        val api = api() ?: return
        work.launch { attempt { fetchMailboxes(api) } }
    }

    private suspend fun fetchMailboxes(api: MailApi) {
        mailboxes = api.mailboxes().sortedWith(compareBy({ it.fromMailpit }, { it.email }))
        // 正在查看的邮箱被删除后，回到全部邮箱。
        val current = scope ?: return
        if (mailboxes.none { it.key == current.key }) chooseScope(null)
    }

    // ---------- 邮件 ----------

    fun open(id: Long) {
        val known = (allHome.codes + allHome.recent + allInbox.items).firstOrNull { it.id == id }
        detail = DetailState(id, known)
        loadDetail(id)
    }

    fun loadDetail(id: Long) {
        val api = api() ?: return
        work.launch {
            try {
                val loaded = api.mail(id)
                if (detail?.id == id) detail = DetailState(id, loaded.mail, loaded)
                markRead(id)
                loadHome()
            } catch (error: IOException) {
                val message = if ((error as? ApiException)?.code == 404) "这封邮件已被删除" else failure(error)
                if (detail?.id == id) detail = detail?.copy(error = message)
            }
        }
    }

    fun closeDetail() {
        detail = null
    }

    private fun markRead(id: Long) {
        allInbox = allInbox.copy(items = allInbox.items.map { if (it.id == id) it.copy(unread = false) else it })
    }

    /** 从邮箱服务器上删除，几秒内可以撤销。 */
    fun remove(mail: Mail) {
        val api = api() ?: return
        // 打开过的已经算作已读，未读数不能再减一次。
        val unread = mail.unread && detail?.id != mail.id
        if (detail?.id == mail.id) detail = null
        app.later("已删除“${mail.subject}”", removed, mail.id, mail.copy(unread = unread), ::failure) {
            api.deleteMail(mail.id)
            allInbox = allInbox.without { it.id == mail.id }
            if (unread) {
                allUnread = maxOf(0, allUnread - 1)
                allHome = allHome.copy(unreadTotal = maxOf(0, allHome.unreadTotal - 1))
            }
            removed.settle(mail.id)
            loadHome()
        }
    }

    suspend fun reply(id: Long, body: String, toAll: Boolean, html: Boolean): String? = action { api ->
        api.reply(id, body, toAll, html)
        app.show("已发送")
    }

    /** 发送草稿，成功后清空。 */
    suspend fun send(from: String): String? = action { api ->
        val mail = draft
        api.send(from, addresses(mail.to), addresses(mail.cc), addresses(mail.bcc), mail.subject, mail.body, mail.html)
        draft = Draft()
        app.show("已发送")
    }

    /** 把当前范围内的邮件全部标为已读。 */
    suspend fun markAllRead(): String? = action { api ->
        val count = api.markRead(keyword, rangeConnection, scope?.email)
        loadHome()
        loadInbox(reset = filter.kind == FilterKind.UNREAD)
        app.show(if (count > 0) "已标记 $count 封为已读" else "没有未读邮件")
    }

    /** 从邮箱服务器上删除当前范围内的全部邮件。 */
    suspend fun clearInbox(): String? = action { api ->
        val (deleted, failed) = api.clear(keyword, rangeConnection, scope?.email)
        loadHome()
        loadInbox(reset = true)
        app.show(if (failed > 0) "已删除 $deleted 封，$failed 封删除失败" else "已清空 $deleted 封邮件")
    }

    private val rangeConnection get() = scope?.connectionId ?: filter.connectionId

    fun download(mailId: Long, attachment: Attachment) {
        val api = api() ?: return
        app.show("正在下载 ${attachment.name}")
        app.saveFile(attachment.name, attachment.type) { api.download(mailId, attachment.partId, it) }
    }

    // ---------- Duck ----------

    fun chooseDuckAccount(id: String?) {
        duckAccount = id
        loadDuck(reset = true)
    }

    fun searchDuck(text: String) {
        duckKeyword = text
        loadDuck(reset = true, wait = 300)
    }

    fun loadDuckAccounts() {
        val api = api() ?: return
        work.launch { attempt { duckAccounts = api.duckAccounts() } }
    }

    fun loadDuck(reset: Boolean, wait: Long = 0) {
        if (reset) allDuck = ListState(loading = true)
        loadDuckAccounts()
        duckJob?.cancel()
        duckJob = work.launch {
            delay(wait)
            fetchDuck(0)
        }
    }

    fun moreDuck() {
        if (!allDuck.canGrow || duckJob?.isActive == true) return
        allDuck = allDuck.copy(loading = true)
        duckJob = work.launch { fetchDuck(allDuck.offset) }
    }

    fun retryDuck() {
        allDuck = allDuck.copy(tailError = null)
        moreDuck()
    }

    private suspend fun fetchDuck(offset: Int) {
        val api = api() ?: return
        try {
            val page = api.duckAddresses(duckAccount, duckKeyword, PAGE, offset)
            val before = if (offset == 0) emptyList() else allDuck.items
            val known = before.mapTo(HashSet()) { it.id }
            val end = if (offset > 0 && page.items.isEmpty()) offset else page.total
            // 静默刷新时保留已经翻出来的更早内容。
            val edge = page.items.lastOrNull()?.id
            val older = if (offset == 0 && edge != null) allDuck.items.filter { it.id < edge } else emptyList()
            allDuck = ListState(before + page.items.filter { it.id !in known } + older, if (older.isEmpty()) offset + page.items.size else allDuck.offset, end, loaded = true, round = allDuck.round + 1)
        } catch (error: IOException) {
            allDuck = allDuck.failed(offset, failure(error))
        }
    }

    suspend fun createDuck(accountId: String, forwardTo: String?, note: String): String? = action { api ->
        val created = api.createDuckAddress(accountId, forwardTo, note)
        app.copy(created.address, "已生成并复制 ${created.address}")
        app.tab = Tab.DUCK
        loadDuck(reset = true)
    }

    suspend fun saveDuck(item: DuckAddress, forwardTo: String?, note: String, password: String): String? = action { api ->
        val saved = api.saveDuckAddress(item.id, forwardTo, note, password)
        allDuck = allDuck.copy(items = allDuck.items.map { if (it.id == saved.id) saved else it })
        app.show("已保存")
    }

    /** 只从列表里删除，几秒内可以撤销。 */
    fun removeDuck(item: DuckAddress) {
        val api = api() ?: return
        app.later("已从列表删除，这个地址仍会转发邮件", removedDuck, item.id, item, ::failure) {
            api.deleteDuckAddress(item.id)
            allDuck = allDuck.without { it.id == item.id }
            removedDuck.settle(item.id)
        }
    }

    suspend fun duckPassword(item: DuckAddress): String = api()?.duckPassword(item.id).orEmpty()

    fun copyDuckPassword(item: DuckAddress) {
        work.launch {
            action { app.copy(duckPassword(item), "已复制 OpenAI 密码", secret = true) }?.let(app::show)
        }
    }

    suspend fun addDuckAccount(label: String, token: String): String? = action { api ->
        api.addDuckAccount(label, token)
        refreshDuckAccounts(api)
        app.show(spaced("已添加", label.trim()))
    }

    suspend fun updateDuckToken(account: DuckAccount, token: String): String? = action { api ->
        api.updateDuckToken(account.id, token)
        refreshDuckAccounts(api)
        app.show("已更新 ${account.label}")
    }

    suspend fun deleteDuckAccount(account: DuckAccount): String? = action { api ->
        api.deleteDuckAccount(account.id)
        refreshDuckAccounts(api)
        app.show(spaced("已删除", account.label))
    }

    private suspend fun refreshDuckAccounts(api: MailApi) {
        duckAccounts = api.duckAccounts()
        if (duckAccounts.none { it.id == duckAccount }) duckAccount = null
        loadDuck(reset = true)
    }

    suspend fun saveSync(value: SyncSettings): String? = action { api ->
        api.save(value).let { server = server.copy(sync = it) }
        app.show("已保存")
    }

    suspend fun saveNetwork(value: NetworkSettings): String? = action { api ->
        api.save(value).let { server = server.copy(network = it) }
        app.show("已保存")
    }

    suspend fun saveTelegram(value: TelegramSettings, token: String): String? = action { api ->
        api.saveTelegram(value, token).let { server = server.copy(telegram = it) }
        app.show("已保存")
    }

    suspend fun setTelegramCommands(on: Boolean): String? = action { api ->
        api.setTelegramCommands(on)
        api.telegram().let { server = server.copy(telegram = it) }
        app.show(if (on) "已安装邮件命令" else "已卸载邮件命令")
    }

    suspend fun sendTelegram(text: String): String? = action { api ->
        api.sendTelegram(text.trim())
        app.show("已发送到 Telegram")
    }

    /** 收信统计；读取失败时抛出异常。 */
    suspend fun stats(): MailStats = api()?.stats() ?: throw ApiException(0, "请先登录")

    suspend fun mailboxSummaries(connectionId: String, emails: List<String>): List<MailboxSummary> = api()?.mailboxSummaries(connectionId, emails).orEmpty()

    suspend fun listeners(connectionId: String): List<Listener> = api()?.listeners().orEmpty().filter { it.connectionId == connectionId }

    // ---------- 邮箱和 Claw 连接 ----------

    /** 下拉刷新时从每个能管理的连接重新读取邮箱。 */
    suspend fun syncMailboxes() = attempt {
        val api = api() ?: return@attempt
        api.connections().also { server = server.copy(connections = it) }.filter { it.manageable }.forEach { api.syncMailboxes(it.id) }
        fetchMailboxes(api)
    }

    suspend fun createMailbox(connectionId: String, suffix: String): String? = action { api ->
        val created = api.createMailbox(connectionId, suffix)
        fetchMailboxes(api)
        app.copy(created.email, "已创建并复制 ${created.email}")
    }

    suspend fun deleteMailbox(box: Mailbox): String? = action { api ->
        api.deleteMailbox(box.id)
        fetchMailboxes(api)
        app.show(if (box.fromMailpit) spaced("已移除", box.email) else spaced("已删除", box.email))
    }

    suspend fun saveRules(box: Mailbox, level: Int, receiveAll: Boolean, sendAll: Boolean): String? = action { api ->
        api.saveRules(box.id, level, receiveAll, sendAll)
        fetchMailboxes(api)
        app.show("已保存通讯规则")
    }

    suspend fun sendLoginCode(account: String): String? = action { api -> api.sendLoginCode(account + LOGIN_DOMAIN) }

    suspend fun bind(account: String, code: String): String? = action { api ->
        val count = api.bind(account + LOGIN_DOMAIN, code)
        afterConnection(api)
        app.show("已绑定，同步了 $count 个邮箱")
    }

    suspend fun refreshConnection(connection: Connection): String? = action { api ->
        val count = api.refreshConnection(connection.id)
        afterConnection(api)
        app.show("已刷新，同步了 $count 个邮箱")
    }

    suspend fun disconnect(connection: Connection): String? = action { api ->
        api.disconnect(connection.id)
        afterConnection(api)
        app.show(spaced("已断开", connection.name))
    }

    suspend fun deleteConnection(connection: Connection): String? = action { api ->
        api.deleteConnection(connection.id)
        if (filter.connectionId == connection.id) chooseFilter(ALL)
        afterConnection(api)
        reload()
        app.show(spaced("已删除", connection.name))
    }

    private suspend fun afterConnection(api: MailApi) {
        api.connections().let { server = server.copy(connections = it) }
        fetchMailboxes(api)
    }

    companion object {
        val ALL = Filter(FilterKind.ALL, "全部")
        val UNREAD = Filter(FilterKind.UNREAD, "未读")
        val CODE = Filter(FilterKind.CODE, "验证码")
        private const val PAGE = 50

        /** Claw 目前只支持用 163 邮箱登录。 */
        const val LOGIN_DOMAIN = "@163.com"

        /** 拆开用逗号、分号或换行隔开的多个收件人。 */
        fun addresses(text: String): List<String> = text.split(Regex("[,，;；\\n]")).map(String::trim).filter(String::isNotEmpty)

        /** 验证码只在最近的这些邮件里找，更早的早已过期。 */
        const val CODE_SCAN = 200
        private val CODE_LIFE = Duration.ofHours(1)

        /** 总览只放一小时内的验证码和未读数。 */
        fun buildHome(recent: List<Mail>, unreadTotal: Int, now: Instant) = HomeState(
            codes = recent.filter { it.code != null && it.at != null && it.at.isAfter(now - CODE_LIFE) }.take(3),
            recent = recent.take(5),
            unreadTotal = unreadTotal,
            loaded = true,
        )

        /** 用最新一页替换列表开头，保留已加载的更早内容；开头范围内已消失的邮件会去掉。 */
        fun mergeHead(head: List<Mail>, old: List<Mail>): List<Mail> {
            val edge = head.lastOrNull()?.at ?: return head
            if (old.size <= head.size) return head
            val known = head.mapTo(HashSet()) { it.id }
            return head + old.filter { it.id !in known && it.at != null && it.at.isBefore(edge) }
        }
    }
}
