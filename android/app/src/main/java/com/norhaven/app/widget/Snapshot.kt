package com.norhaven.app.widget

import com.norhaven.app.data.NoticeSource
import com.norhaven.app.CardFacts
import com.norhaven.app.Trouble
import com.norhaven.app.data.Api
import com.norhaven.app.data.ApiException
import com.norhaven.app.data.HubService
import com.norhaven.app.data.Look
import com.norhaven.app.data.MailApi
import com.norhaven.app.data.Node
import com.norhaven.app.data.Notice
import com.norhaven.app.data.RenewletHome
import com.norhaven.app.data.day
import com.norhaven.app.data.objects
import com.norhaven.app.data.text
import com.norhaven.app.ui.comingRenewals
import com.norhaven.app.ui.dueText
import com.norhaven.app.ui.sign
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

/** 一件需要处理的事；[since] 不为空时显示已经多久。 */
data class PendingLine(val key: String, val title: String, val note: String, val bad: Boolean, val since: Instant?)

/** 一封邮件；[service] 是它所在的邮件或 Mailpit，[to] 是临时邮箱的收件地址。 */
data class MailLine(val id: String, val sender: String, val subject: String, val unread: Boolean, val at: Instant?, val code: String?, val service: String = "", val to: String = "")

/** ClawEmail 或全部 Mailpit 的邮件；[service] 是点开后去的那个。 */
data class MailPart(val service: String, val unread: Int, val lines: List<MailLine>) {
    /** 一小时内的新验证码。 */
    fun codes(now: Instant) = lines.filter { it.code != null && it.at?.isAfter(now - Duration.ofHours(1)) == true }

    /** 最新的验证码排在最前面，其余按时间。 */
    fun shown(now: Instant): List<MailLine> = codes(now).take(1).let { first -> first + (lines - first.toSet()) }
}

/** 一条线路的延迟；[values] 是最近一小时每 5 分钟的，[lost] 是每段里没有连通的比例。 */
data class LineState(val id: String, val name: String, val latest: Double?, val values: List<Double?> = emptyList(), val lost: List<Double> = emptyList())

data class NodeState(
    val key: String, val name: String, val online: Boolean, val days: Long, val cpu: Double?, val ram: Double?, val disk: Double?, val up: Long, val down: Long, val lines: List<LineState>,
) {
    /** 选过的线路，没有选过或已经删掉时是第一条。 */
    fun line(id: String) = lines.firstOrNull { it.id == id } ?: lines.firstOrNull()
}

data class NodePart(val online: Int, val total: Int, val offline: List<String>, val up: Long, val down: Long, val list: List<NodeState> = emptyList()) {
    /** 要显示的节点；没有选过，或者选的都已经删掉时，从头取 [usual] 个。 */
    fun chosen(picks: List<Pick>, usual: Int): List<Pair<NodeState, LineState?>> {
        val found = picks.mapNotNull { pick -> list.firstOrNull { it.key == pick.key }?.let { it to it.line(pick.line) } }
        return found.ifEmpty { (list.filter { it.lines.isNotEmpty() }.ifEmpty { list }).take(usual).map { it to it.lines.firstOrNull() } }
    }
}

data class NoticeLine(val id: Long, val title: String, val note: String, val alert: Boolean, val unread: Boolean, val at: Instant?)

/** 一条订阅的流量；[reset] 是重置的日子。 */
data class FlowLine(val key: String, val name: String, val left: Long, val used: Long, val total: Long, val reset: LocalDate?, val expires: Instant?)

data class CertLine(val title: String, val expires: Instant?)

/** [broken] 是配置出错的站点，[certs] 按到期时间排，快到期的在前。 */
data class SitePart(val service: String, val running: Int, val broken: List<String>, val certs: List<CertLine>)

/** [count] 是 30 天内要付的笔数，[sum] 是合计。 */
data class RenewPart(val service: String, val name: String, val cost: String, val due: LocalDate?, val count: Int, val sum: String?)

/** 桌面组件要显示的内容。读不到新的时保留原来的，并在 [problem] 里写明原因；没有添加的模块为空。 */
data class Snapshot(
    val at: Instant? = null,
    val problem: String? = null,
    /** 服务器正常，但自己没有读到的部分。 */
    val stale: Set<WidgetKind> = emptySet(),
    val pending: List<PendingLine> = emptyList(),
    val notices: Int = 0,
    val mail: MailPart? = null,
    val nodes: NodePart? = null,
    val renew: RenewPart? = null,
    val pit: MailPart? = null,
    val recent: List<NoticeLine> = emptyList(),
    val flows: List<FlowLine>? = null,
    val sites: SitePart? = null,
    /** 添加了哪些模块，以及每种的第一个的编号。 */
    val added: Map<String, String> = emptyMap(),
    /** 各个脚本的图标和颜色。 */
    val looks: Map<String, Look> = emptyMap(),
) {
    /** 邮件和 Mailpit 加起来的未读；两个都没有时为空。 */
    val unread get() = listOfNotNull(mail, pit).ifEmpty { null }?.sumOf { it.unread }

    /** 一小时内的验证码，新的在前。 */
    fun codes(now: Instant) = listOfNotNull(mail, pit).flatMap { it.codes(now) }.sortedByDescending { it.at }

    fun save(): String = JSONObject()
        .put("at", at?.toString()).put("problem", problem).put("stale", JSONArray(stale.map { it.name })).put("notices", notices)
        .put("pending", JSONArray(pending.map { JSONObject().put("key", it.key).put("title", it.title).put("note", it.note).put("bad", it.bad).put("since", it.since?.toString()) }))
        .put("mail", mail?.let(::save)).put("pit", pit?.let(::save))
        .put("recent", JSONArray(recent.map { JSONObject().put("id", it.id).put("title", it.title).put("note", it.note).put("alert", it.alert).put("unread", it.unread).put("at", it.at?.toString()) }))
        .put("flows", flows?.let { list -> JSONArray(list.map { JSONObject().put("key", it.key).put("name", it.name).put("left", it.left).put("used", it.used).put("total", it.total).put("reset", it.reset?.toString()).put("expires", it.expires?.toString()) }) })
        .put("sites", sites?.let { part -> JSONObject().put("service", part.service).put("running", part.running).put("broken", JSONArray(part.broken)).put("certs", JSONArray(part.certs.map { JSONObject().put("title", it.title).put("expires", it.expires?.toString()) })) })
        .put("added", JSONObject(added)).put("looks", JSONObject(looks.mapValues { (_, look) -> "${look.icon},${look.hue}" }))
        .put("nodes", nodes?.let { JSONObject().put("online", it.online).put("total", it.total).put("offline", JSONArray(it.offline)).put("up", it.up).put("down", it.down).put("list", JSONArray(it.list.map(::save))) })
        .put("renew", renew?.let { JSONObject().put("service", it.service).put("name", it.name).put("cost", it.cost).put("due", it.due?.toString()).put("count", it.count).put("sum", it.sum) })
        .toString()

    companion object {
        /** 各种列表最多留几条，够最大的组件用。 */
        private const val LINES = 8

        /** 还剩这么多天内到期的证书才算快到期。 */
        const val CERT_DAYS = 30

        /** 设置页里看背景效果用的示例内容。 */
        fun sample(now: Instant = Instant.now()): Snapshot {
            fun node(name: String, delay: Double, vararg values: Int) = NodeState(name, name, true, 42, 18.0, 0.61, 0.6, 0, 0, listOf(LineState("1", "", delay, values.map { it.toDouble() }, List(values.size) { 0.0 })))
            val list = listOf(node("香港 01", 41.0, 38, 40, 37, 46, 42, 38, 49, 40, 38, 42, 45, 41), node("洛杉矶 01", 162.0, 150, 158, 151, 149, 160, 152, 171, 166, 150, 158, 151, 162), node("新加坡 01", 66.0, 66, 70, 62, 64, 72, 65, 66, 74, 66, 61, 68, 66))
            fun notice(id: Long, title: String, note: String, minutes: Long, alert: Boolean) = NoticeLine(id, title, note, alert, minutes < 30, now - Duration.ofMinutes(minutes))
            return Snapshot(now, notices = 2, nodes = NodePart(3, 3, emptyList(), 0, 0, list), recent = listOf(notice(1, "登录成功", "安全提醒", 1, false), notice(2, "东京 02 离线", "Komari", 3, true), notice(3, "备份完成", "备份脚本", 95, false)))
        }

        private fun save(part: MailPart) = JSONObject().put("service", part.service).put("unread", part.unread).put("lines", JSONArray(part.lines.map {
            JSONObject().put("id", it.id).put("sender", it.sender).put("subject", it.subject).put("unread", it.unread).put("at", it.at?.toString()).put("code", it.code).put("service", it.service).put("to", it.to)
        }))

        private fun save(node: NodeState) = JSONObject().put("key", node.key).put("name", node.name).put("online", node.online).put("days", node.days).put("cpu", node.cpu).put("ram", node.ram).put("disk", node.disk)
            .put("up", node.up).put("down", node.down).put("lines", JSONArray(node.lines.map { line ->
                JSONObject().put("id", line.id).put("name", line.name).put("latest", line.latest).put("values", JSONArray(line.values.map { it ?: JSONObject.NULL })).put("lost", JSONArray(line.lost))
            }))

        private fun mail(part: JSONObject) = part.getString("service").let { own ->
            MailPart(own, part.getInt("unread"), part.objects("lines").map {
                MailLine(it.getString("id"), it.optString("sender"), it.optString("subject"), it.optBoolean("unread"), time(it.text("at")), it.text("code"), it.text("service") ?: own, it.text("to").orEmpty())
            })
        }

        private fun node(one: JSONObject) = NodeState(
            one.getString("key"), one.getString("name"), one.optBoolean("online"), one.optLong("days"), one.number("cpu"), one.number("ram"), one.number("disk"), one.optLong("up"), one.optLong("down"),
            one.objects("lines").map { LineState(it.getString("id"), it.optString("name"), it.number("latest"), it.numbers("values"), it.numbers("lost").map { share -> share ?: 0.0 }) },
        )

        private fun JSONObject.number(name: String) = optDouble(name).takeIf { !it.isNaN() }
        private fun JSONObject.numbers(name: String): List<Double?> = optJSONArray(name)?.let { list -> List(list.length()) { at -> list.optDouble(at).takeIf { !it.isNaN() } } }.orEmpty()
        private fun JSONObject.texts(name: String): Map<String, String> = optJSONObject(name)?.let { list -> list.keys().asSequence().associateWith { list.getString(it) } }.orEmpty()
        private fun JSONObject.words(name: String): List<String> = optJSONArray(name)?.let { list -> List(list.length()) { list.getString(it) } }.orEmpty()

        /** 更新 App 后格式变了时当作没有，重新读取。 */
        fun of(saved: String): Snapshot? = try {
            val body = JSONObject(saved)
            Snapshot(
                time(body.text("at")), body.text("problem"),
                body.optJSONArray("stale")?.let { list -> List(list.length()) { list.getString(it) } }.orEmpty().mapNotNullTo(HashSet()) { name -> WidgetKind.entries.firstOrNull { it.name == name } },
                body.objects("pending").map { PendingLine(it.getString("key"), it.getString("title"), it.optString("note"), it.optBoolean("bad"), time(it.text("since"))) },
                body.optInt("notices"),
                body.optJSONObject("mail")?.let(::mail),
                body.optJSONObject("nodes")?.let { part -> NodePart(part.getInt("online"), part.getInt("total"), part.getJSONArray("offline").let { list -> List(list.length()) { list.getString(it) } }, part.getLong("up"), part.getLong("down"), part.objects("list").map(::node)) },
                body.optJSONObject("renew")?.let { RenewPart(it.getString("service"), it.optString("name"), it.optString("cost"), day(it.text("due")), it.getInt("count"), it.text("sum")) },
                body.optJSONObject("pit")?.let(::mail),
                body.objects("recent").map { NoticeLine(it.getLong("id"), it.optString("title"), it.optString("note"), it.optBoolean("alert"), it.optBoolean("unread"), time(it.text("at"))) },
                if (body.isNull("flows")) null else body.objects("flows").map { FlowLine(it.getString("key"), it.optString("name"), it.optLong("left"), it.optLong("used"), it.optLong("total"), day(it.text("reset")), time(it.text("expires"))) },
                body.optJSONObject("sites")?.let { part -> SitePart(part.getString("service"), part.getInt("running"), part.words("broken"), part.objects("certs").map { CertLine(it.optString("title"), time(it.text("expires"))) }) },
                body.texts("added"), body.texts("looks").mapValues { (_, look) -> Look(look.substringBefore(','), look.substringAfter(',')) },
            )
        } catch (_: JSONException) {
            null
        }

        private fun time(text: String?): Instant? = text?.let { runCatching { Instant.parse(it) }.getOrNull() }

        /** 读取最新内容，只读桌面上放了的 [kinds] 用得到的；[trends] 是每个“节点走势”里选了哪些，[onSources] 用来准备脚本的图片。 */
        suspend fun read(api: Api, old: Snapshot?, kinds: Set<WidgetKind>, trends: List<List<Pick>> = emptyList(), onSources: suspend (List<NoticeSource>) -> Unit = {}): Snapshot = coroutineScope {
            val last = old ?: Snapshot()
            val overview = try {
                api.hubOverview()
            } catch (error: IOException) {
                return@coroutineScope last.copy(problem = if ((error as? ApiException)?.code == 401) "需要重新登录" else "连不上服务器")
            }
            val services = overview.services.filter { it.enabled }
            val stale = java.util.Collections.synchronizedSet(HashSet<WidgetKind>())
            fun need(vararg users: WidgetKind) = users.any { it in kinds }

            /** 单独一部分读不到时留着原来的。 */
            suspend fun <T> part(kind: WidgetKind, before: T, get: suspend () -> T): T = try {
                get()
            } catch (_: IOException) {
                stale += kind
                before
            } catch (_: JSONException) {
                // 服务升级后返回的内容可能变了，不能让后台更新崩溃。
                stale += kind
                before
            }

            /** 同一种可以添加几个，有一个读不到就都留着原来的。 */
            fun <T : Any> several(kind: String, mark: WidgetKind, wanted: Boolean, before: T?, join: (List<Pair<HubService, CardFacts>>) -> T) = async {
                val own = services.filter { it.kind == kind }
                if (!wanted || own.isEmpty()) null else part(mark, before) { join(own.map { one -> async { one to Picks.facts(api, one) } }.awaitAll()) }
            }

            val notices = async {
                if (!need(WidgetKind.BOARD, WidgetKind.NOTICES)) 0 to emptyList() else part(WidgetKind.NOTICES, last.notices to last.recent) { api.notices(limit = LINES).let { page -> page.unread to page.items.map(::line) } }
            }
            val mail = async {
                val service = services.firstOrNull { it.isMail }?.takeIf { need(WidgetKind.BOARD, WidgetKind.MAIL, WidgetKind.CODE) } ?: return@async null
                part(WidgetKind.MAIL, last.mail?.takeIf { it.service == service.id }) { mail(MailApi(api, service.id), service.id) }
            }
            val pit = several("mailpit", WidgetKind.PIT, need(WidgetKind.BOARD, WidgetKind.PIT, WidgetKind.CODE), last.pit) { found -> pits(found.map { it.first.id to it.second as CardFacts.Pit }) }
            val renew = async {
                val service = services.firstOrNull { it.kind == "renewlet" }?.takeIf { need(WidgetKind.BOARD, WidgetKind.RENEW) } ?: return@async null
                part(WidgetKind.RENEW, last.renew?.takeIf { it.service == service.id }) { renew(service.id, (Picks.facts(api, service) as CardFacts.Renewals).home) }
            }
            val flows = several("substore", WidgetKind.FLOW, need(WidgetKind.FLOW), last.flows) { found -> found.flatMap { (service, facts) -> flows(service.id, facts as CardFacts.Subs) } }
            val sites = several("npm", WidgetKind.SITES, need(WidgetKind.SITES), last.sites) { found -> sites(found.map { it.first.id to it.second as CardFacts.Proxy }) }
            val looks = async { if (!need(WidgetKind.ACTIONS)) emptyMap() else part(WidgetKind.ACTIONS, last.looks) {
                val scripts = api.noticeSources()
                onSources(scripts)
                scripts.filter { it.fromScript }.associate { it.id to it.sign }
            } }
            val nodes = nodes(services)
            if (nodes == null && services.any { it.isKomari }) stale += WidgetKind.SERVERS
            val lined = nodes?.let { part ->
                val wanted = trends.flatMapTo(HashSet()) { picks -> part.chosen(picks, WidgetViews.USUAL_NODES).map { it.first.key } }
                val before = last.nodes?.list.orEmpty().associateBy { it.key }
                val fresh = services.filter { one -> one.isKomari && wanted.any { it.startsWith("${one.id}/") } }.map { one -> async { part(WidgetKind.TREND, null) { api.nodeTrends(one.id).mapKeys { "${one.id}/${it.key}" } } } }.awaitAll()
                part.copy(list = part.list.map { node ->
                    if (node.key !in wanted) return@map node
                    val got = fresh.firstNotNullOfOrNull { it?.get(node.key) }
                    node.copy(lines = node.lines.map { line ->
                        val known = got?.lines?.get(line.id)
                        // 这次没有读到走势时，留着上次的。
                        if (known != null) line.copy(values = known.values, lost = known.lost) else before[node.key]?.lines?.firstOrNull { it.id == line.id }?.let { line.copy(values = it.values, lost = it.lost) } ?: line
                    })
                })
            }
            Snapshot(
                Instant.now(), null, notices = notices.await().first, recent = notices.await().second, mail = mail.await(), pit = pit.await(), renew = renew.await(), flows = flows.await(), sites = sites.await(),
                nodes = lined ?: last.nodes.takeIf { services.any { it.isKomari } }, added = services.asReversed().associate { it.kind to it.id },
                pending = Trouble.of(services, overview.alerts).map(::line), stale = stale.toSet(), looks = looks.await(),
            )
        }

        private suspend fun mail(api: MailApi, service: String): MailPart {
            val recent = api.mails(limit = 40).items
            val unread = api.mails(limit = 1, unread = true).total
            return MailPart(service, unread, pick(recent.map { MailLine("${it.id}", it.sender, it.subject, it.unread, it.at, it.code, service) }))
        }

        /** 验证码可能不在最近几封里，单独带上。 */
        private fun pick(lines: List<MailLine>) = (lines.take(LINES) + lines.filter { it.code != null }.take(LINES)).distinctBy { it.service to it.id }

        fun pits(found: List<Pair<String, CardFacts.Pit>>): MailPart {
            val lines = found.flatMap { (service, facts) -> (facts.recent + facts.home.codes).distinctBy { it.id }.map { MailLine(it.id, it.sender, it.subject, it.unread, it.at, it.code, service, it.recipient) } }
            return MailPart((found.firstOrNull { it.second.home.unread > 0 } ?: found.first()).first, found.sumOf { it.second.home.unread }, pick(lines.sortedByDescending { it.at }))
        }

        private fun line(notice: Notice) = NoticeLine(
            notice.id, notice.headline, notice.note.take(120), notice.alert, notice.unread, notice.at,
        )

        fun flows(service: String, facts: CardFacts.Subs, today: LocalDate = LocalDate.now()) =
            facts.flows.map { (name, flow) -> FlowLine("$service/$name", name, flow.left, flow.used, flow.total, flow.resetDays?.let { today.plusDays(it.toLong()) }, flow.expires) }

        fun sites(found: List<Pair<String, CardFacts.Proxy>>): SitePart {
            val sites = found.flatMap { it.second.sites }
            val service = found.firstOrNull { one -> one.second.sites.any { it.failure != null } } ?: found.first()
            return SitePart(service.first, sites.count { it.running }, sites.filter { it.failure != null }.map { it.title }, found.flatMap { it.second.certs }.filter { it.expires != null }.sortedBy { it.expires }.take(LINES).map { CertLine(it.title, it.expires) })
        }

        fun line(trouble: Trouble): PendingLine = when (trouble) {
            is Trouble.Down -> PendingLine(trouble.key, trouble.title, "", !trouble.service.needsLogin, null)
            is Trouble.Attention -> PendingLine(trouble.key, trouble.title, trouble.issue.note.lines().first(), trouble.issue.bad, null)
            is Trouble.Offline -> PendingLine(trouble.key, trouble.title, "", true, trouble.node.lastSeen)
            is Trouble.Alarm -> PendingLine(trouble.key, trouble.title, "", true, null)
        }

        /** 几个 Komari 的合在一起；一个都没有读到时为空。 */
        fun nodes(services: List<HubService>): NodePart? {
            val nodes = services.filter { it.isKomari }.mapNotNull { it.nodes }.ifEmpty { return null }.flatten()
            return NodePart(nodes.count { it.online }, nodes.size, nodes.filter { !it.online }.map { it.name }, nodes.sumOf { it.netOut ?: 0 }, nodes.sumOf { it.netIn ?: 0 }, nodes.map(::state))
        }

        private fun state(node: Node) = NodeState(
            node.key, node.name, node.online, node.uptime / 86_400, node.cpu, node.ramShare, node.diskShare, node.netOut ?: 0, node.netIn ?: 0,
            // 旧版服务器只给平均延迟。
            node.pings.map { LineState(it.id, it.name, it.latest) }.ifEmpty { listOfNotNull(node.ping?.let { LineState("", "延迟", it) }) },
        )

        fun renew(service: String, home: RenewletHome): RenewPart {
            val all = home.items.filter { it.due != null && (it.running || it.status == "expired") }.sortedBy { it.due }
            // 过期的在“需要处理”里提醒，这里写往后最近的一笔；只剩过期的时才写它。
            val next = all.firstOrNull { !it.due!!.isBefore(home.today) } ?: all.lastOrNull()
            return RenewPart(service, next?.name.orEmpty(), next?.cost.orEmpty(), next?.due, comingRenewals(home).size, dueText(home))
        }
    }
}
