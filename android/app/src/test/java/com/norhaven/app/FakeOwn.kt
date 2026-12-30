package com.norhaven.app

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/** 示例服务器自己的功能：登录的手机、告警规则、关联、失联检查、简报和备份。 */
class FakeOwn(private val now: Instant, private val hub: FakeHub) {
    val phones = CopyOnWriteArrayList<JSONObject>()

    /** 每台手机的 Token；第一个是测试里已经登录好的。 */
    val tokens = CopyOnWriteArrayList(listOf(TOKEN to "d1"))

    /** 旧版服务器没有这些接口。 */
    var old = false
    var layout: JSONObject? = null
    val watchers = CopyOnWriteArrayList<JSONObject>()
    val brief = JSONObject("""{"on":false,"at":"08:30","skipQuiet":true}""")
    val backup = JSONObject("""{"auto":false,"password":false,"serverKeep":7,"dav":null,"state":{}}""")
    var davError: String? = null
    val links = CopyOnWriteArrayList<JSONObject>()
    var home = ""
    val setup = JSONObject("""{"rules":{"offline":{"on":true,"limit":0,"seconds":120},"disk":{"on":true,"limit":85,"seconds":0},"traffic":{"on":true,"limit":85,"seconds":0},"ram":{"on":false,"limit":95,"seconds":600},"cpu":{"on":false,"limit":95,"seconds":600}},"recover":true,"nodes":[]}""")

    init {
        phone("d1", "Pixel 9", 0)
        phone("d2", "Redmi K70", 2)
        phone("d3", "旧手机", 90)
    }

    private fun phone(id: String, name: String, daysAgo: Long) {
        phones += JSONObject().put("id", id).put("name", name).put("lastAt", now.minusSeconds(daysAgo * 86_400).epochSecond).put("createdAt", now.minusSeconds(200 * 86_400).epochSecond).put("pushId", if (id == "d3") JSONObject.NULL else "id-$id")
    }

    /** 给示例节点加上续费、站点和脚本。 */
    fun addLinks() {
        fun link(id: String, kind: String, name: String, note: String, value: String, state: String, more: JSONObject.() -> Unit = {}) {
            links += JSONObject().put("id", id).put("kind", kind).put("target", id.substringAfter('/')).put("name", name).put("note", note).put("value", value).put("state", state)
                .put("service", if (kind == "script") "" else id.substringBefore('/')).put("serviceKind", if (kind == "renew") "renewlet" else if (kind == "site") "npm" else "script")
                .put("local", false).put("node", "").put("suggested", "").put("reason", "").apply(more)
        }
        link("r1/vps", "renew", "香港 VPS", "$8 / 月，需要手动续费", "明天到期", "warn") { put("suggested", "k1/n2").put("reason", "名称相近") }
        link("n1/proxy-hosts/11", "site", "app.example.com", "证书还剩 62 天", "正常", "ok") { put("local", true) }
        link("n1/proxy-hosts/12", "site", "blog.example.com", "证书还剩 9 天", "快到期", "warn") { put("suggested", "k1/n2").put("reason", "转发到这台的地址") }
        link("n1/proxy-hosts/13", "site", "files.example.com", "证书还剩 62 天", "正常", "ok") { put("node", "k1/n3") }
        link("script/ssh", "script", "登录脚本", "", "", "ok")
    }

    /** 登录凭证对应的手机；不对时返回 null。 */
    fun phoneOf(token: String?) = tokens.firstOrNull { it.first == token }?.second?.takeIf { id -> phones.any { it.getString("id") == id } }

    private fun linksBody(): JSONObject {
        val items = links.map { one -> JSONObject(one.toString()).apply { if (getBoolean("local") && getString("node").isEmpty()) put("node", home) } }
        return JSONObject().put("objects", JSONArray(items)).put("nodes", JSONArray())
            .put("homes", JSONArray(hub.services.filter { it.getString("kind") == "npm" }.map { JSONObject().put("service", it.getString("id")).put("name", it.getString("name")).put("node", home) }))
    }

    /** 一个节点单独的设置，没有时先建一个。 */
    private fun nodeSetup(id: String): JSONObject {
        val nodes = setup.getJSONArray("nodes")
        return (0 until nodes.length()).map(nodes::getJSONObject).firstOrNull { it.getString("node") == id } ?: JSONObject().put("node", id).put("rules", JSONObject()).put("level", "").put("paused", 0).also(nodes::put)
    }

    private fun files() = JSONArray(listOf(1L, 25L, 49L).map { hours ->
        val at = now.minusSeconds(hours * 3600).atZone(java.time.ZoneId.systemDefault()).toLocalDateTime().withNano(0)
        JSONObject().put("name", "norhaven-$hours.nhb").put("at", "$at").put("modules", 6).put("scripts", 2)
    })

    /** 不属于这些接口时返回 null；内容带 error 时表示失败。 */
    fun answer(route: String, phone: String, body: JSONObject, others: List<JSONObject>): JSONObject? {
        val (method, path) = route.split(' ')
        val part = path.split('/')
        val ok = JSONObject().put("success", true)
        if (old && Regex("/api/(devices|phone|links|watchers|brief|backup)(/.*)?").matches(path)) return error("Not Found")
        return when {
            route == "POST /api/devices" -> {
                val id = "d${phones.size + 10}"
                phone(id, body.getString("name"), 0)
                tokens += "token-$id" to id
                JSONObject().put("token", "token-$id").put("id", id)
            }
            route == "GET /api/devices" -> JSONObject().put("items", JSONArray(phones.map { JSONObject(it.toString()).put("current", it.getString("id") == phone) })).put("others", JSONArray(others))
            path.startsWith("/api/devices/") && method == "PATCH" -> phones.first { it.getString("id") == part[3] }.put("name", body.getString("name"))
            path.startsWith("/api/devices/") -> ok.also { phones.removeIf { val id = it.getString("id"); if (part[3] == "others") id != phone else id == if (part[3] == "current") phone else part[3] } }
            route == "PUT /api/phone" -> ok.also { layout = body.getJSONObject("layout") }
            route == "GET /api/phone" -> JSONObject().put("layout", layout ?: JSONObject.NULL)
            path.endsWith("/alerts") && "/nodes/" in path -> setup.also { nodeSetup(part[6]).put("rules", body.getJSONObject("rules")).put("level", body.getString("level")) }
            path.endsWith("/pause") -> setup.also { nodeSetup(part[6]).put("paused", body.getLong("seconds").let { if (it > 0) Instant.now().epochSecond + it else it }) }
            path.endsWith("/alerts") -> setup.also { if (method == "PUT") it.put("rules", body.getJSONObject("rules")).put("recover", body.getBoolean("recover")) }
            route == "GET /api/links" -> linksBody()
            route == "PUT /api/links" -> {
                fun ids(name: String) = body.getJSONArray(name).let { list -> List(list.length()) { list.getString(it) } }
                links.forEach { one ->
                    if (one.getString("id") in ids("on")) one.put("node", body.getString("node")).put("suggested", "") else if (one.getString("id") in ids("off")) one.put("node", "").put("suggested", "")
                }
                linksBody()
            }
            route == "PUT /api/links/home" -> {
                home = body.getString("node")
                linksBody()
            }
            route == "GET /api/watchers" -> JSONObject().put("items", JSONArray(watchers)).put("phones", 1)
            route == "POST /api/watchers" -> {
                watchers += JSONObject().put("id", "w${watchers.size + 1}").put("name", body.getString("name")).put("ago", JSONObject.NULL).put("testing", false).put("quiet", false)
                JSONObject().put("token", "watch-token-for-tests")
            }
            path.startsWith("/api/watchers/") && method == "DELETE" -> ok.also { watchers.removeIf { it.getString("id") == part[3] } }
            path.startsWith("/api/watchers/") -> ok.also { watchers.first { it.getString("id") == part[3] }.put("testing", true) }
            route == "GET /api/brief" -> brief
            route == "PUT /api/brief" -> brief.also { target -> body.keys().forEach { target.put(it, body.get(it)) } }
            route == "POST /api/brief/test" -> ok
            route == "GET /api/backup" -> backup
            route == "PUT /api/backup" -> backup.also {
                if (body.has("auto")) it.put("auto", body.getBoolean("auto"))
                if (body.has("password")) it.put("password", true)
            }
            route == "PUT /api/backup/dav" -> davError?.let(::error) ?: backup.put("dav", JSONObject().put("url", body.getString("url").trimEnd('/') + "/dav/").put("user", body.getString("user")).put("folder", body.getString("folder")).put("keep", body.getInt("keep")))
            route == "DELETE /api/backup/dav" -> backup.put("dav", JSONObject.NULL)
            route == "POST /api/backup/run" -> backup.put("state", JSONObject().put("server", JSONObject().put("at", now.epochSecond).put("error", "")).apply { if (!backup.isNull("dav")) put("dav", JSONObject().put("at", now.epochSecond).put("error", davError.orEmpty())) })
            route == "GET /api/backup/files" -> JSONObject().put("items", files())
            route == "POST /api/backup/restore" -> if (body.getString("password") == "right-password") JSONObject().put("modules", 6).put("scripts", 2) else error("备份密码不正确")
            else -> null
        }
    }

    private fun error(text: String) = JSONObject().put("error", text).put("status", if (text == "Not Found") 404 else 400)

    companion object {
        const val TOKEN = "phone-token-for-tests"
    }
}
