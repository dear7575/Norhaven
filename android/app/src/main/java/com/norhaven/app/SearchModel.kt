package com.norhaven.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.norhaven.app.data.Api
import com.norhaven.app.data.Box
import com.norhaven.app.data.Cert
import com.norhaven.app.data.DriveItem
import com.norhaven.app.data.HubService
import com.norhaven.app.data.searchDrive
import com.norhaven.app.data.MailApi
import com.norhaven.app.data.Monitored
import com.norhaven.app.data.Node
import com.norhaven.app.data.Notice
import com.norhaven.app.data.Renewal
import com.norhaven.app.data.RenewletHome
import com.norhaven.app.data.Site
import com.norhaven.app.data.SiteKind
import com.norhaven.app.data.StoreItem
import com.norhaven.app.data.StoreKind
import com.norhaven.app.data.objects
import com.norhaven.app.data.parsing
import com.norhaven.app.data.toDockerHome
import com.norhaven.app.data.toMonitorHome
import com.norhaven.app.data.toPitMail
import java.io.IOException
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

/** 搜到的一项。 */
sealed interface Hit {
    /** 名称对得上的模块或脚本。 */
    class Entrance(val module: Module) : Hit
    class Watched(val service: HubService, val site: Monitored) : Hit
    class Held(val service: HubService, val item: DriveItem) : Hit
    class Contained(val service: HubService, val box: Box) : Hit

    /** 一封邮件；[service] 是它所在的邮件或 Mailpit。 */
    class Letter(val service: HubService, val id: String, val sender: String, val subject: String, val at: Instant?, val unread: Boolean, val code: String?) : Hit
    class News(val notice: Notice) : Hit
    class Machine(val node: Node) : Hit
    class Web(val service: HubService, val site: Site) : Hit
    class Paper(val service: HubService, val cert: Cert) : Hit
    class Stored(val service: HubService, val item: StoreItem) : Hit
    class Bill(val service: HubService, val home: RenewletHome, val item: Renewal) : Hit
}

/** 一个模块里搜到的；[more] 表示服务器上还有没取回来的。 */
class SearchGroup(val module: Module, val hits: List<Hit> = emptyList(), val more: Boolean = false, val error: String? = null)

/** 总览里的搜索：在添加了的每个模块里都搜一遍，先搜到的先显示，一个读不到不影响别的。 */
class SearchModel(private val model: AppModel, private val scope: CoroutineScope) {
    var keyword by mutableStateOf("")
        private set
    var groups by mutableStateOf<List<SearchGroup>>(emptyList())
        private set
    var busy by mutableStateOf(false)
        private set

    /** 站点、订阅和续费一次读完，之后每输入一个字都在手机上找；以服务编号为键。 */
    private val kept = ConcurrentHashMap<String, List<Pair<Hit, (String) -> Boolean>>>()
    private var job: Job? = null

    fun clear() {
        job?.cancel()
        kept.clear()
        keyword = ""
        groups = emptyList()
        busy = false
    }

    fun search(text: String) {
        val word = text.trim()
        val same = word == keyword.trim()
        keyword = text
        if (same) return
        job?.cancel()
        busy = word.isNotEmpty()
        if (word.isEmpty()) groups = emptyList() else job = scope.launch { find(word) }
    }

    fun retry() {
        val word = keyword.trim().ifEmpty { return }
        job?.cancel()
        busy = true
        job = scope.launch { find(word, 0) }
    }

    /** 默认等输入停顿后再搜，避免每个字都请求一次。 */
    private suspend fun find(word: String, wait: Long = 300) = coroutineScope {
        delay(wait)
        val api = model.api() ?: return@coroutineScope
        val modules = model.modules.filter { it.enabled }
        val order = listOf(Module.home) + modules + Module.notices
        val found = HashMap<String, SearchGroup>()

        fun put(group: SearchGroup) {
            found[group.module.key] = group
            groups = order.mapNotNull { found[it.key] }.filter { it.hits.isNotEmpty() || it.error != null }
        }
        put(SearchGroup(Module.home, modules.filter { it.name.contains(word, true) }.map { Hit.Entrance(it) }))
        (modules + Module.notices).map { module ->
            launch {
                try {
                    parsing { read(api, module, word) }?.let(::put)
                } catch (error: IOException) {
                    put(SearchGroup(module, error = model.failure(error)))
                }
            }
        }.forEach { it.join() }
        busy = false
    }

    private suspend fun read(api: Api, module: Module, word: String): SearchGroup? {
        if (module.key == Module.NOTICES) return api.notices(LIMIT, keyword = word).let { page -> SearchGroup(module, page.items.map { Hit.News(it) }, page.total > page.items.size) }
        if (module.kind == Module.KOMARI) return SearchGroup(module, model.hub.nodes.filter { it.matches(word) }.map { Hit.Machine(it) })
        val service = module.service?.takeIf { it.viewable } ?: return null
        if (module.kind == Module.MAIL) return MailApi(api, service.id).mails(LIMIT, keyword = word).let { page ->
            SearchGroup(module, page.items.map { Hit.Letter(service, "${it.id}", it.sender, it.subject, it.at, it.unread, it.code) }, page.total > page.items.size)
        }
        if (module.kind == "mailpit") {
            val page = api.outside(service.id, "GET", "messages", query = mapOf("keyword" to word)) as? JSONObject ?: JSONObject()
            val mails = page.objects("items").map { it.toPitMail() }
            return SearchGroup(module, mails.map { Hit.Letter(service, it.id, it.sender, it.subject, it.at, it.unread, it.code) }, !page.isNull("next"))
        }
        if (module.kind == "openlist") {
            val items = try {
                api.searchDrive(service.id, "/", word)
            } catch (error: IOException) {
                // 没有在 OpenList 里打开搜索时，不用每次都说。
                if ("索引" in error.message.orEmpty()) return null
                throw error
            }
            return SearchGroup(module, items.take(LIMIT).map { Hit.Held(service, it) }, items.size > LIMIT)
        }
        val all = kept[service.id] ?: list(service) { path -> api.outside(service.id, "GET", path) }.also { kept[service.id] = it }
        return SearchGroup(module, all.filter { it.second(word) }.map { it.first })
    }

    private suspend fun list(service: HubService, get: suspend (String) -> Any?): List<Pair<Hit, (String) -> Boolean>> = coroutineScope {
        when (service.kind) {
            "npm" -> {
                val sites = SiteKind.entries.map { kind -> async { BoardModel.rows("nginx/${kind.path}", get).map { Site(kind, it) } } }
                val certs = async { BoardModel.rows("nginx/certificates", get).map(::Cert) }
                sites.awaitAll().flatten().map { Hit.Web(service, it) to it::matches } + certs.await().map { Hit.Paper(service, it) to it::matches }
            }
            "substore" -> StoreKind.entries.map { kind -> async { BoardModel.rows(kind.path, get).map { StoreItem(kind, it) } } }.awaitAll().flatten().map { Hit.Stored(service, it) to it::matches }
            "renewlet" -> RenewletHome(get("home") as? JSONObject ?: JSONObject()).let { home -> home.items.map { Hit.Bill(service, home, it) to it::matches } }
            "docker" -> (get("containers") as? JSONObject ?: JSONObject()).toDockerHome().boxes.map { Hit.Contained(service, it) to it::matches }
            "sites" -> (get("sites") as? JSONObject ?: JSONObject()).toMonitorHome().items.map { Hit.Watched(service, it) to it::matches }
            else -> emptyList()
        }
    }

    private companion object {
        /** 每个模块先取这么多，更多的去模块里看。 */
        const val LIMIT = 20
    }
}
