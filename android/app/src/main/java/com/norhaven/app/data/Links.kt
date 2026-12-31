package com.norhaven.app.data

import org.json.JSONObject

/** 可以和节点关联的一项：续费项目、反向代理的站点、监测的网址、装了容器小程序的机器或脚本。 */
data class LinkItem(
    val id: String,
    /** renew、site、watch、docker 或 script。 */
    val kind: String,
    /** 在它所在的模块里打开时用。 */
    val target: String,
    val name: String, val note: String, val value: String,
    /** ok、warn 或 bad。 */
    val state: String,
    val service: String, val serviceKind: String,
    /** 转发到本机地址，要先知道反向代理装在哪台上。 */
    val local: Boolean,
    /** 已经关联的节点，格式与 [Node.key] 相同；没有时为空。 */
    val node: String,
    /** 猜出来的节点和依据，要用户确认。 */
    val suggested: String, val reason: String,
    /** 站点转发到哪个端口。 */
    val port: String = "",
)

/** 反向代理装在哪台服务器上。 */
data class ProxyHome(val service: String, val name: String, val node: String)

data class Links(val items: List<LinkItem>, val homes: List<ProxyHome>) {
    fun of(node: String) = items.filter { it.node == node }
}

private fun JSONObject.toLinks() = Links(
    objects("objects").map {
        LinkItem(
            it.getString("id"), it.getString("kind"), it.text("target").orEmpty(), it.text("name").orEmpty(), it.text("note").orEmpty(), it.text("value").orEmpty(), it.text("state") ?: "ok",
            it.text("service").orEmpty(), it.text("serviceKind").orEmpty(), it.optBoolean("local"), it.text("node").orEmpty(), it.text("suggested").orEmpty(), it.text("reason").orEmpty(), it.text("port").orEmpty(),
        )
    },
    objects("homes").map { ProxyHome(it.getString("service"), it.text("name").orEmpty(), it.text("node").orEmpty()) },
)

suspend fun Api.links(): Links = call("GET", "/api/links") { it.toLinks() }

/** 修改一个节点的关联：[on] 是选中的，[off] 是取消的。 */
suspend fun Api.saveLinks(node: String, on: List<String>, off: List<String>): Links =
    call("PUT", "/api/links", body = JSONObject().put("node", node).put("on", on.toJson()).put("off", off.toJson())) { it.toLinks() }

suspend fun Api.saveProxyHome(service: String, node: String): Links = call("PUT", "/api/links/home", body = JSONObject().put("service", service).put("node", node)) { it.toLinks() }
