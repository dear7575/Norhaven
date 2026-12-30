package com.norhaven.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.norhaven.app.data.ApiException
import com.norhaven.app.data.PitDetail
import com.norhaven.app.data.PitFile
import com.norhaven.app.data.PitHome
import com.norhaven.app.data.PitMail
import com.norhaven.app.data.objects
import com.norhaven.app.data.parsing
import com.norhaven.app.data.readable
import com.norhaven.app.data.segment
import com.norhaven.app.data.toPitDetail
import com.norhaven.app.data.toPitHome
import com.norhaven.app.data.toPitMail
import java.io.IOException
import java.net.URLConnection
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

enum class PitFilter(val value: String?, val label: String) { ALL(null, "全部"), UNREAD("unread", "未读"), CODE("code", "验证码") }

/** 看哪些邮件；[address] 为空时是全部地址。 */
data class PitView(val address: String? = null, val filter: PitFilter = PitFilter.ALL, val keyword: String = "")

/** 已经读到的邮件；[next] 是下一页从哪里开始，没有更多时为空。 */
data class PitList(
    val items: List<PitMail> = emptyList(), val next: Int? = null, val loaded: Boolean = false,
    /** 与 [ListState] 里的意思相同。 */
    val tailError: String? = null, val round: Int = 0,
)

/** 直接来自 Mailpit 的邮件，与“邮件”模块互不相干。 */
class MailpitModel(private val model: AppModel, private val panel: PanelModel) {
    /** 刚删除的邮件；编号不会重复，换到别的服务也不用清掉。 */
    private val removed = Removed<String, PitMail>()
    private var allHome by mutableStateOf<PitHome?>(null)
    val home: PitHome? get() = allHome?.let(::trim)
    private var allList by mutableStateOf(PitList())
    val list: PitList get() = allList.copy(items = without(allList.items))
    var error by mutableStateOf<String?>(null)
        private set
    var view by mutableStateOf(PitView())
        private set

    /** “地址”页的搜索。 */
    var addressKeyword by mutableStateOf("")
    private var turning = false

    fun clear() {
        allHome = null
        allList = PitList()
        error = null
        view = PitView()
        addressKeyword = ""
    }

    /** 换了范围后，页面会随着 [view] 重新读取。 */
    fun show(next: PitView) {
        if (next == view) return
        view = next
        allList = PitList(round = allList.round + 1)
    }

    suspend fun load() {
        val from = panel.service?.id
        val wanted = view
        // 输入停顿后再搜索。
        if (wanted.keyword.isNotEmpty() && !allList.loaded) delay(300)
        try {
            parsing {
                coroutineScope {
                    val top = async { readHome { path, query -> panel.read(path, query) } }
                    val (items, next) = page(0, wanted)
                    val latest = top.await()
                    if (panel.service?.id != from) return@coroutineScope
                    allHome = latest
                    if (view == wanted) {
                        // 静默刷新时保留已经翻出来的更早内容。
                        val edge = items.lastOrNull()?.at
                        val known = items.mapTo(HashSet()) { it.id }
                        val older = if (next == null || edge == null) emptyList() else allList.items.drop(items.size).filter { it.id !in known && it.at?.isBefore(edge) == true }
                        allList = PitList(items + older, if (older.isEmpty()) next else allList.next, true, round = allList.round + 1)
                    }
                    error = null
                }
            }
        } catch (failure: IOException) {
            if (panel.service?.id == from) error = failure.readable()
        }
    }

    /** 快滑到底时读取下一页；上次没读到时等用户点重试。 */
    suspend fun more(retry: Boolean = false) {
        val next = allList.next ?: return
        if (turning || allList.tailError != null && !retry) return
        turning = true
        val wanted = view
        // 看“未读”时，读过的已经不在 Mailpit 的结果里，按还没读的条数接着往下读，才不会漏掉。
        val start = if (wanted.filter == PitFilter.UNREAD) allList.items.count { it.unread } else next
        allList = allList.copy(tailError = null)
        val from = panel.service?.id
        try {
            val (items, next) = page(start, wanted)
            if (view == wanted && panel.service?.id == from) {
                val known = allList.items.mapTo(HashSet()) { it.id }
                allList = allList.copy(items = allList.items + items.filter { it.id !in known }, next = next, round = allList.round + 1)
            }
        } catch (failure: IOException) {
            if (view == wanted && panel.service?.id == from) allList = allList.copy(tailError = failure.readable())
        } finally {
            turning = false
        }
    }

    private suspend fun page(start: Int, view: PitView): Pair<List<PitMail>, Int?> {
        val reply = panel.read("messages", mapOf("start" to "$start", "filter" to view.filter.value, "address" to view.address, "keyword" to view.keyword.trim().ifEmpty { null }))
        val found = reply as? JSONObject ?: throw ApiException(0, "返回的内容无法识别")
        return parsing { found.objects("items").map { it.toPitMail() } to if (found.isNull("next")) null else found.getInt("next") }
    }

    // ---------- 邮件 ----------

    /** 列表里已有的内容，详情还没读到时先显示。 */
    fun known(id: String): PitMail? = (allList.items + allHome?.codes.orEmpty()).firstOrNull { it.id == id }

    /** 读取失败时抛出异常；读过以后 Mailpit 会把它标为已读。 */
    suspend fun read(id: String): PitDetail {
        val detail = (panel.read("message/${segment(id)}") as? JSONObject ?: throw ApiException(0, "返回的内容无法识别")).toPitDetail()
        if (known(id)?.unread == true) {
            allList = allList.copy(items = allList.items.map { if (it.id == id) it.copy(unread = false) else it })
            allHome = allHome?.let { now ->
                now.copy(unread = maxOf(0, now.unread - 1), codes = now.codes.filter { it.id != id }, addresses = now.addresses.map { if (it.address in detail.mail.to) it.copy(unread = maxOf(0, it.unread - 1)) else it })
            }
        }
        model.hub.refreshServices()
        return detail
    }

    /** 去掉刚删除的，总览的卡片也用。 */
    fun without(items: List<PitMail>) = items.filter { it.id !in removed }

    fun trim(home: PitHome) = home.copy(unread = maxOf(0, home.unread - removed.count { it.unread }), codes = without(home.codes))

    /** 从 Mailpit 里删除，几秒内可以撤销；真正删除时可能已经在看别的模块，所以先记下是哪个服务。 */
    fun remove(mail: PitMail) {
        val api = model.api() ?: return
        val service = panel.service?.id ?: return
        model.later("已删除“${mail.subject}”", removed, mail.id, mail) {
            api.outside(service, "POST", "messages/delete", JSONObject().put("ids", JSONArray().put(mail.id)))
            if (panel.service?.id == service) {
                allList = allList.copy(items = allList.items.filter { it.id != mail.id }, next = allList.next?.let { maxOf(0, it - 1) })
                if (mail.unread) allHome = allHome?.let { it.copy(unread = maxOf(0, it.unread - 1)) }
                panel.reload()
            }
            removed.settle(mail.id)
            model.hub.refreshServices()
            if (model.tab == Tab.HOME) model.board.load()
        }
    }

    suspend fun markAllRead(): String? = panel.send("POST", "messages/read", JSONObject().put("all", true), "已全部标为已读")

    /** 清空一个地址收到的邮件；[address] 为空时清空全部。 */
    suspend fun clear(address: String?): String? {
        val body = if (address == null) JSONObject().put("all", true) else JSONObject().put("address", address)
        return panel.send("POST", "messages/clear", body) { reply ->
            if (address == null || view.address == address) show(PitView())
            model.show("已清空 ${(reply as? JSONObject)?.optInt("deleted") ?: 0} 封邮件")
        }
    }

    fun download(mail: String, file: PitFile) {
        val api = model.api() ?: return
        val service = panel.service?.id ?: return
        model.show("正在下载 ${file.name}")
        model.saveFile(file.name, URLConnection.guessContentTypeFromName(file.name) ?: "application/octet-stream") { api.downloadFile(service, mail, file.id, it) }
    }

    companion object {
        private val CODE_LIFE = Duration.ofHours(1)

        /** 未读、今天收到几封、一小时内的验证码和各个地址。 */
        suspend fun readHome(get: suspend (String, Map<String, String?>) -> Any?): PitHome {
            val since = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant()
            val home = (get("home", mapOf("since" to "$since")) as? JSONObject ?: throw ApiException(0, "返回的内容无法识别")).toPitHome()
            val edge = Instant.now() - CODE_LIFE
            return home.copy(codes = home.codes.filter { it.at?.isAfter(edge) == true }.take(3))
        }
    }
}
