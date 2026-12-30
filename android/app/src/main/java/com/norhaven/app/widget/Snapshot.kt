package com.norhaven.app.widget

import com.norhaven.app.Trouble
import com.norhaven.app.data.Api
import com.norhaven.app.data.ApiException
import com.norhaven.app.data.HubService
import com.norhaven.app.data.Mail
import com.norhaven.app.data.MailApi
import com.norhaven.app.data.RenewletHome
import com.norhaven.app.data.day
import com.norhaven.app.data.objects
import com.norhaven.app.data.text
import com.norhaven.app.ui.comingRenewals
import com.norhaven.app.ui.dueText
import kotlinx.coroutines.async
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

data class MailLine(val id: Long, val sender: String, val subject: String, val unread: Boolean, val at: Instant?, val code: String?)

data class MailPart(val service: String, val unread: Int, val lines: List<MailLine>) {
    /** 一小时内的新验证码。 */
    fun codes(now: Instant) = lines.filter { it.code != null && it.at?.isAfter(now - Duration.ofHours(1)) == true }

    /** 最新的验证码排在最前面，其余按时间。 */
    fun shown(now: Instant): List<MailLine> = codes(now).take(1).let { first -> first + (lines - first.toSet()) }
}

data class NodePart(val online: Int, val total: Int, val offline: List<String>, val up: Long, val down: Long)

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
) {
    fun save(): String = JSONObject()
        .put("at", at?.toString()).put("problem", problem).put("stale", JSONArray(stale.map { it.name })).put("notices", notices)
        .put("pending", JSONArray(pending.map { JSONObject().put("key", it.key).put("title", it.title).put("note", it.note).put("bad", it.bad).put("since", it.since?.toString()) }))
        .put("mail", mail?.let { part ->
            JSONObject().put("service", part.service).put("unread", part.unread).put("lines", JSONArray(part.lines.map {
                JSONObject().put("id", it.id).put("sender", it.sender).put("subject", it.subject).put("unread", it.unread).put("at", it.at?.toString()).put("code", it.code)
            }))
        })
        .put("nodes", nodes?.let { JSONObject().put("online", it.online).put("total", it.total).put("offline", JSONArray(it.offline)).put("up", it.up).put("down", it.down) })
        .put("renew", renew?.let { JSONObject().put("service", it.service).put("name", it.name).put("cost", it.cost).put("due", it.due?.toString()).put("count", it.count).put("sum", it.sum) })
        .toString()

    companion object {
        private const val LINES = 4

        /** 更新 App 后格式变了时当作没有，重新读取。 */
        fun of(saved: String): Snapshot? = try {
            val body = JSONObject(saved)
            Snapshot(
                time(body.text("at")), body.text("problem"),
                body.optJSONArray("stale")?.let { list -> List(list.length()) { list.getString(it) } }.orEmpty().mapNotNullTo(HashSet()) { name -> WidgetKind.entries.firstOrNull { it.name == name } },
                body.objects("pending").map { PendingLine(it.getString("key"), it.getString("title"), it.optString("note"), it.optBoolean("bad"), time(it.text("since"))) },
                body.optInt("notices"),
                body.optJSONObject("mail")?.let { part ->
                    MailPart(part.getString("service"), part.getInt("unread"), part.objects("lines").map {
                        MailLine(it.getLong("id"), it.optString("sender"), it.optString("subject"), it.optBoolean("unread"), time(it.text("at")), it.text("code"))
                    })
                },
                body.optJSONObject("nodes")?.let { part -> NodePart(part.getInt("online"), part.getInt("total"), part.getJSONArray("offline").let { list -> List(list.length()) { list.getString(it) } }, part.getLong("up"), part.getLong("down")) },
                body.optJSONObject("renew")?.let { RenewPart(it.getString("service"), it.optString("name"), it.optString("cost"), day(it.text("due")), it.getInt("count"), it.text("sum")) },
            )
        } catch (_: JSONException) {
            null
        }

        private fun time(text: String?): Instant? = text?.let { runCatching { Instant.parse(it) }.getOrNull() }

        /** 读取最新内容，只读桌面上放了的 [kinds] 用得到的。 */
        suspend fun read(api: Api, old: Snapshot?, kinds: Set<WidgetKind>): Snapshot = coroutineScope {
            val last = old ?: Snapshot()
            val services = try {
                api.hubOverview().services.filter { it.enabled }
            } catch (error: IOException) {
                return@coroutineScope last.copy(problem = if ((error as? ApiException)?.code == 401) "需要重新登录" else "连不上服务器")
            }
            val stale = java.util.Collections.synchronizedSet(HashSet<WidgetKind>())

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

            val board = WidgetKind.BOARD in kinds
            val notices = async { if (board) part(WidgetKind.BOARD, last.notices) { api.notices(limit = 1).unread } else 0 }
            val mail = async {
                val service = services.firstOrNull { it.isMail }?.takeIf { board || WidgetKind.MAIL in kinds } ?: return@async null
                part(WidgetKind.MAIL, last.mail?.takeIf { it.service == service.id }) { mail(MailApi(api, service.id), service.id) }
            }
            val renew = async {
                val service = services.firstOrNull { it.kind == "renewlet" }?.takeIf { board || WidgetKind.RENEW in kinds } ?: return@async null
                part(WidgetKind.RENEW, last.renew?.takeIf { it.service == service.id }) {
                    renew(service.id, RenewletHome(api.outside(service.id, "GET", "home") as? JSONObject ?: throw ApiException(0, "返回的内容无法识别")))
                }
            }
            val nodes = nodes(services)
            if (nodes == null && services.any { it.isKomari }) stale += WidgetKind.SERVERS
            Snapshot(
                Instant.now(), null, notices = notices.await(), mail = mail.await(), renew = renew.await(),
                nodes = nodes ?: last.nodes.takeIf { services.any { it.isKomari } },
                pending = Trouble.of(services).map(::line), stale = stale.toSet(),
            )
        }

        private suspend fun mail(api: MailApi, service: String): MailPart {
            val recent = api.mails(limit = 40).items
            val unread = api.mails(limit = 1, unread = true).total
            // 验证码可能不在最近几封里，单独带上。
            val picked = (recent.take(LINES) + recent.filter { it.code != null }.take(LINES)).distinctBy { it.id }
            return MailPart(service, unread, picked.map(::line))
        }

        private fun line(mail: Mail) = MailLine(mail.id, mail.sender, mail.subject, mail.unread, mail.at, mail.code)

        fun line(trouble: Trouble): PendingLine = when (trouble) {
            is Trouble.Down -> PendingLine(trouble.key, trouble.title, "", !trouble.service.needsLogin, null)
            is Trouble.Attention -> PendingLine(trouble.key, trouble.title, trouble.issue.note.lines().first(), trouble.issue.bad, null)
            is Trouble.Offline -> PendingLine(trouble.key, trouble.title, "", true, trouble.node.lastSeen)
        }

        /** 几个 Komari 的合在一起；一个都没有读到时为空。 */
        fun nodes(services: List<HubService>): NodePart? {
            val nodes = services.filter { it.isKomari }.mapNotNull { it.nodes }.ifEmpty { return null }.flatten()
            return NodePart(nodes.count { it.online }, nodes.size, nodes.filter { !it.online }.map { it.name }, nodes.sumOf { it.netOut ?: 0 }, nodes.sumOf { it.netIn ?: 0 })
        }

        fun renew(service: String, home: RenewletHome): RenewPart {
            val all = home.items.filter { it.due != null && (it.running || it.status == "expired") }.sortedBy { it.due }
            // 过期的在“需要处理”里提醒，这里写往后最近的一笔；只剩过期的时才写它。
            val next = all.firstOrNull { !it.due!!.isBefore(home.today) } ?: all.lastOrNull()
            return RenewPart(service, next?.name.orEmpty(), next?.cost.orEmpty(), next?.due, comingRenewals(home).size, dueText(home))
        }
    }
}
