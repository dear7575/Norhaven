package com.norhaven.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.norhaven.app.data.LinkItem
import com.norhaven.app.data.Links
import com.norhaven.app.data.Node
import com.norhaven.app.data.links
import com.norhaven.app.data.readable
import com.norhaven.app.data.saveLinks
import com.norhaven.app.data.saveProxyHome
import java.io.IOException

/** 节点和续费、站点、脚本之间的关联；没有添加对应的模块时就没有。 */
class LinkModel(private val app: AppModel) {
    /** 为空时还没读到。 */
    var all by mutableStateOf<Links?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    fun clear() {
        all = null
        error = null
    }

    suspend fun load() {
        val api = app.api() ?: return
        try {
            all = api.links()
            error = null
        } catch (failure: IOException) {
            error = failure.readable()
        }
    }

    suspend fun save(node: Node, on: List<String>, off: List<String>): String? = app.action {
        all = it.saveLinks(node.key, on, off)
        app.show("已保存")
    }

    suspend fun setHome(service: String, node: String): String? = app.action { all = it.saveProxyHome(service, node) }

    /** 打开关联的那一项。 */
    fun open(item: LinkItem) {
        if (item.kind == "script") return app.hub.scripts.firstOrNull { it.id == item.target }?.let(app.menu::open) ?: app.show("这个脚本已停用或移除")
        val service = app.hub.services.orEmpty().firstOrNull { it.id == item.service } ?: return
        app.hub.openNode = null
        app.enter(service, when (item.kind) {
            "renew" -> "item/${item.target}"
            "docker" -> "hosts/${item.target}"
            else -> item.target
        })
    }
}
