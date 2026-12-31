package com.norhaven.app

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/** 示例服务器的自动处理：几条规则、最近的运行和可以选的内容。 */
class FakeRules(private val now: Instant) {
    val items = CopyOnWriteArrayList<JSONObject>()
    val runs = CopyOnWriteArrayList<JSONObject>()
    val quiet = JSONObject("""{"on":false,"from":"23:00","to":"07:00"}""")
    var failed = JSONArray()

    private fun rule(id: String, name: String, summary: String, on: Boolean, body: String) {
        items += JSONObject(body).put("id", id).put("name", name).put("summary", summary).put("on", on).put("note", "").put("lost", false).put("today", 0)
    }

    private fun run(id: String, name: String, reason: String, state: String, minutesAgo: Long, steps: String, error: String = "", script: String = "", message: Long? = null) {
        runs += JSONObject().put("id", id).put("rule", "").put("name", name).put("reason", reason).put("state", state).put("error", error).put("at", now.minusSeconds(minutesAgo * 60).epochSecond)
            .put("steps", JSONArray(steps)).put("script", script).put("message", message ?: JSONObject.NULL)
    }

    fun addRules() {
        rule("a1", "备份停了就再启动", "香港 01/pg-backup 停了 5 分钟，启动它，再通知我", true, """{"when":{"type":"container","service":"d1","id":"香港 01/pg-backup","name":"pg-backup","state":"stopped","seconds":300},"also":[],"then":[{"type":"container","service":"d1","id":"","name":"","action":"start"},{"type":"notify","level":"ring"}],"mode":"auto","fail":"stop","limit":3}""")
        rule("a2", "流量快用完就换线路", "香港 01 的本月流量到 90%，运行“切换线路”", true, """{"when":{"type":"node","service":"k1","id":"n2","name":"香港 01","metric":"traffic","limit":90,"seconds":0},"also":[{"type":"reset","service":"","id":"","name":"","days":3}],"then":[{"type":"script","id":"ssh","name":"换线路","command":"/start","steps":[{"text":"切到备用","data":"line:2"}]},{"type":"notify","level":"ring"}],"mode":"ask","fail":"stop","limit":1}""")
        rule("a3", "证书剩 7 天就续期", "任何证书剩 7 天，续期证书", false, """{"when":{"type":"cert","service":"n1","id":"","name":"","days":7},"also":[],"then":[{"type":"cert","service":"n1","id":"","name":""}],"mode":"auto","fail":"stop","limit":10}""")
        items.last().put("note", "登录已失效")
        run("r1", "流量快用完就换线路", "香港 01 的本月流量到 90%", "asking", 4, """[{"label":"运行“切到备用”","state":"","note":""},{"label":"通知我","state":"","note":""}]""")
        run("r2", "备份停了就再启动", "pg-backup 停了 5 分钟", "done", 400, """[{"label":"启动 pg-backup","state":"done","note":""},{"label":"通知我","state":"done","note":""}]""")
        run("r3", "证书剩 7 天就续期", "blog.example.com 的证书剩 7 天", "failed", 1500, """[{"label":"续期 blog.example.com 的证书","state":"failed","note":"登录已失效"}]""", "登录已失效")
        run("r4", "登记新设备", "每天 03:00", "confirm", 30, """[{"label":"运行“待登记”","state":"confirm","note":""}]""", script = "ssh", message = 5)
    }

    private fun home() = JSONObject().put("items", JSONArray(items)).put("runs", JSONArray(runs)).put("quiet", quiet)

    private fun choices(kinds: Set<String>): JSONObject {
        fun list(kind: String, body: String) = if (kind in kinds) JSONArray(body) else JSONArray()
        return JSONObject()
            .put("nodes", list("komari", """[{"service":"k1","serviceName":"Komari","id":"n1","name":"东京 02","note":""},{"service":"k1","serviceName":"Komari","id":"n2","name":"香港 01","note":"流量 62%"}]"""))
            .put("containers", list("docker", """[{"service":"d1","serviceName":"容器","id":"香港 01/pg-backup","name":"pg-backup","note":"香港 01 · 停了","allow":["restart"]},{"service":"d1","serviceName":"容器","id":"东京 02/blog","name":"blog","note":"东京 02 · 运行中","allow":["restart","update"]}]"""))
            .put("sites", list("sites", """[{"service":"w1","serviceName":"网址监测","id":"1","name":"博客","note":"blog.example.com"}]"""))
            .put("certs", list("npm", """[{"service":"n1","serviceName":"NPM","id":"5","name":"blog.example.com","note":"还剩 9 天"}]"""))
            .put("renews", list("renewlet", """[{"service":"r1","serviceName":"Renewlet","id":"vps","name":"香港 VPS","note":"明天到期"}]"""))
            .put("scripts", JSONArray("""[{"service":"","serviceName":"","id":"ssh","name":"登录脚本","note":""}]""")).put("failed", failed)
    }

    /** 不属于这些接口时返回 null。 */
    fun answer(method: String, path: String, body: JSONObject, kinds: Set<String>): JSONObject? {
        if (!path.startsWith("/api/rules")) return null
        val part = path.split('/')
        fun run() = runs.first { it.getString("id") == part[4] }
        return when {
            path == "/api/rules" && method == "GET" -> home()
            path == "/api/rules/choices" -> choices(kinds)
            path == "/api/rules/quiet" -> quiet.also { body.keys().forEach { key -> it.put(key, body.get(key)) } }
            path == "/api/rules/try" -> JSONObject("""{"met":false,"checks":[{"text":"博客 打不开 5 分钟","met":false,"note":"现在能打开"},{"text":"03:00 到 05:00","met":true,"note":"现在在这段时间里"}],"seconds":300,"plan":["重启 blog","通知我"],"ask":true}""")
            path == "/api/rules" -> JSONObject(body.toString()).put("id", "new").put("summary", "刚保存的").put("on", true).put("note", "").put("lost", false).put("today", 0)
                .also { if (it.getString("name").isEmpty()) it.put("name", "自动起的名字") }.also { items += it }
            path.startsWith("/api/rules/runs/") -> run().also {
                when (part.getOrNull(5)) {
                    "go" -> it.put("state", "done").put("steps", JSONArray(it.getJSONArray("steps").let { list -> (0 until list.length()).map { at -> list.getJSONObject(at).put("state", "done") } }))
                    "skip" -> it.put("state", "skipped")
                    "seen" -> it.put("state", "done")
                }
            }
            method == "DELETE" -> JSONObject().put("success", true).also { items.removeIf { it.getString("id") == part[3] } }
            method == "PATCH" -> items.first { it.getString("id") == part[3] }.put("on", body.getBoolean("on")).put("note", "").let { home() }
            else -> items.first { it.getString("id") == part[3] }.also { body.keys().forEach { key -> it.put(key, body.get(key)) } }
        }
    }
}
