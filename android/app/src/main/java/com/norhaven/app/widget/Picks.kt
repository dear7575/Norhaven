package com.norhaven.app.widget

import android.content.Context
import androidx.annotation.DrawableRes
import com.norhaven.app.BoardModel
import com.norhaven.app.CardFacts
import com.norhaven.app.R
import com.norhaven.app.data.Api
import com.norhaven.app.data.HubService
import com.norhaven.app.data.Store
import com.norhaven.app.data.objects
import com.norhaven.app.data.parsing
import com.norhaven.app.data.text
import org.json.JSONArray
import org.json.JSONObject

/** 组件里选中的一项：节点、订阅或按钮；[line] 是节点的哪条线路，[name] 是脚本的名称。 */
data class Pick(val key: String, val line: String = "", val name: String = "") {
    companion object {
        fun save(list: List<Pick>): String = JSONArray(list.map { JSONObject().put("key", it.key).put("line", it.line).put("name", it.name) }).toString()

        fun of(saved: String?): List<Pick> = runCatching { JSONArray(saved ?: return emptyList()).objects().map { Pick(it.getString("key"), it.text("line").orEmpty(), it.text("name").orEmpty()) } }.getOrDefault(emptyList())
    }
}

/** 可以选的一项；[lines] 是节点的各条线路。 */
class PickOption(val key: String, val title: String, val note: String = "", val lines: List<Pair<String, String>> = emptyList())

/** 快捷操作里的按钮；[kinds] 里的模块至少添加了一个才能选，为空时总是能选。 */
enum class QuickAction(val label: String, val note: String, @param:DrawableRes val icon: Int, vararg val kinds: String) {
    CODE("验证码", "复制最新的验证码", R.drawable.widget_copy, HubService.MAIL, "mailpit"),
    UNREAD("未读", "未读邮件", R.drawable.widget_mail, HubService.MAIL),
    WRITE("写邮件", "", R.drawable.widget_write, HubService.MAIL),
    SERVERS("服务器", "节点列表", R.drawable.widget_server, "komari"),
    NOTICES("通知", "最近的通知", R.drawable.widget_notice),
    PIT("Mailpit", "临时邮箱", R.drawable.widget_pit, "mailpit"),
    SITES("站点", "反向代理", R.drawable.widget_site, "npm"),
    FLOW("订阅", "Sub-Store", R.drawable.widget_flow, "substore"),
    RENEW("续费", "", R.drawable.widget_renew, "renewlet"),
    ;

    fun usable(added: Set<String>) = kinds.isEmpty() || kinds.any { it in added }

    companion object {
        const val MOST = 5
        const val SCRIPT = "script:"

        /** 没有选过时，放前几个能用的。 */
        fun usual(added: Set<String>): List<Pick> = entries.filter { it.usable(added) }.take(MOST).map { Pick(it.name) }
    }
}

object Picks {
    /** 读取能选的内容；读不到时抛出异常。 */
    suspend fun options(context: Context, kind: WidgetKind): List<PickOption> {
        val api = Api(Store(context).session() ?: return emptyList())
        val services = api.hubOverview().services.filter { it.enabled }
        return parsing {
            when (kind) {
                WidgetKind.FLOW -> services.filter { it.kind == "substore" && it.viewable }.flatMap { service -> Snapshot.flows(service.id, facts(api, service) as CardFacts.Subs) }.map { PickOption(it.key, it.name) }
                WidgetKind.ACTIONS -> services.map { it.kind }.toSet().let { added ->
                    QuickAction.entries.filter { it.usable(added) }.map { PickOption(it.name, it.label, it.note) } +
                        api.noticeSources().filter { it.menu && it.enabled }.map { PickOption(QuickAction.SCRIPT + it.id, it.name, "脚本菜单") }
                }
                else -> Snapshot.nodes(services)?.list.orEmpty().map { node -> PickOption(node.key, node.name, if (node.online) "" else "离线", node.lines.map { it.id to it.name }) }
            }
        }
    }

    suspend fun facts(api: Api, service: HubService): CardFacts = BoardModel.read(service) { path, query -> api.outside(service.id, "GET", path, query = query) }
}
