package com.norhaven.app

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/** 示例服务器的 AI 助手：设置、模型列表、回答和发送记录。 */
class FakeAssistant(private val now: Instant) {
    var on = false
    var style = "openai"
    var url = ""
    var model = ""
    var hasKey = false
    var sees = listOf("nodes", "renew", "sites")
    var limit = 50
    var models = listOf("model-a-mini", "model-a-large", "model-b-fast", "model-b-pro", "model-c-chat", "model-d", "model-e", "model-f", "model-g", "model-h")

    /** 不为空时，获取列表或提问会失败。 */
    var broken: String? = null
    val asked = ArrayList<JSONObject>()
    val log = ArrayList<JSONObject>()
    private var waiting: JSONObject? = null

    /** 已经连好并打开。 */
    fun connect() {
        on = true
        url = "https://api.example.com/v1"
        model = "model-a-mini"
        hasKey = true
    }

    private fun home(kinds: Set<String>) = JSONObject().put("on", on).put("style", style).put("url", url).put("model", model).put("hasKey", hasKey).put("sees", JSONArray(sees)).put("limit", limit)
        .put("available", JSONArray(listOfNotNull("nodes".takeIf { "komari" in kinds }, "renew".takeIf { "renewlet" in kinds }, "sites".takeIf { "npm" in kinds || "sites" in kinds }, "notices", "mails".takeIf { "clawemail" in kinds })))
        .put("today", log.size).put("records", log.size).put("encryption", true)

    private fun record(kind: String, title: String, sent: String, answer: String) {
        log.add(0, JSONObject().put("id", log.size + 1).put("at", now.epochSecond).put("kind", kind).put("title", title).put("model", model).put("host", "api.example.com").put("size", sent.length).put("error", "").put("sent", sent).put("answer", answer))
    }

    private val lazy = JSONObject(
        """{"answer":"**香港 01** 最闲：处理器平均 2%，流量只用了 3%。\n- 没有站点跑在上面\n- 明天到期，每月 ¥32","failed":["NPM"],
        "chart":{"title":"近 7 天处理器平均占用","unit":"%","rows":[{"name":"香港 01","value":2,"on":true},{"name":"东京 02","value":18.5,"on":false},{"name":"洛杉矶 01","value":24,"on":false}]},
        "refs":[{"type":"node","service":"k1","serviceKind":"komari","serviceName":"Komari","id":"n2","name":"香港 01"},{"type":"renew","service":"r1","serviceKind":"renewlet","serviceName":"Renewlet","id":"vps","name":"香港 VPS"}]}""",
    )

    /** 不属于这些接口时返回 null。 */
    fun answer(method: String, path: String, body: JSONObject, kinds: Set<String>): JSONObject? {
        if (!path.startsWith("/api/assistant")) return null
        broken?.takeIf { method == "POST" }?.let { return JSONObject().put("error", it).put("status", 502) }
        return when ("$method ${path.removePrefix("/api/assistant")}") {
            "GET " -> home(kinds)
            "PATCH " -> {
                if (body.has("on")) on = body.getBoolean("on")
                if (body.has("limit")) limit = body.getInt("limit")
                body.optJSONArray("sees")?.let { list -> sees = List(list.length()) { list.getString(it) } }
                home(kinds)
            }
            "POST /models" -> JSONObject().put("models", JSONArray(models))
            "POST /test" -> JSONObject().put("seconds", 1.24).put("reply", "可以")
            "PUT /model" -> {
                style = body.getString("style")
                url = body.getString("url")
                model = body.getString("model")
                hasKey = body.optString("key").isNotEmpty() || !body.has("key") && hasKey
                home(kinds)
            }
            "DELETE /model" -> {
                on = false
                url = ""
                model = ""
                hasKey = false
                home(kinds)
            }
            "POST /ask" -> {
                asked += body
                record("ask", body.getString("question"), "问题：${body.getString("question")}\n[节点]\nn1 东京 02 离线\nn2 香港 01 在线", lazy.getString("answer"))
                // 真的服务器回答慢，先给一个编号。
                waiting = lazy
                JSONObject().put("job", "j1")
            }
            "POST /mail" -> {
                record("mail", body.getString("subject"), body.getString("text"), "一句话总结")
                JSONObject().put("data", JSONObject("""{"answer":"下周二 02:00 维护 30 分钟，**不用处理**。","refs":[],"chart":null,"failed":[]}"""))
            }
            "GET /jobs/j1" -> JSONObject().put("data", waiting)
            "GET /log" -> JSONObject().put("items", JSONArray(log))
            "DELETE /log" -> JSONObject().put("success", true).also { log.clear() }
            else -> log.first { "/log/${it.getInt("id")}" == path.removePrefix("/api/assistant") }
        }
    }
}
