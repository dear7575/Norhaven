package com.norhaven.app

import java.time.Instant
import java.time.LocalDate
import org.json.JSONArray
import org.json.JSONObject

/** 示例服务器的 AI 助手：设置、模型列表、逐段发来的回答、要确认的单子、用量和各种记录。 */
class FakeAssistant(private val now: Instant) {
    var on = false
    var style = "openai"
    var url = ""
    var model = ""
    var hasKey = false
    var chatPrompt = ""
    var manage = true
    var act = true
    var manageModel = ""
    var managePrompt = ""
    var turns = 10
    var remind = 30_000
    var budget = 0
    var models = listOf("model-a-mini", "model-a-large", "model-b-fast", "model-b-pro", "model-c-chat", "model-d", "model-e", "model-f", "model-g", "model-h")

    /** 只能聊天的模型。 */
    val plain = setOf("model-c-chat")
    private val tools = HashMap<String, Boolean>()

    /** 不为空时，获取列表、测试或提问会失败。 */
    var broken: String? = null

    /** 今天用到上限了。 */
    var full = false

    /** 为真时只写一半，等到停下为止。 */
    var endless = false

    /** 每次只发这么多步就断开，用来试接着收。 */
    var chunk = Int.MAX_VALUE

    /** 执行到这一件时失败。 */
    var failing: String? = null
    val asked = ArrayList<JSONObject>()
    val confirmed = ArrayList<List<String>>()
    val files = LinkedHashMap<String, Pair<String, Int>>()
    val log = ArrayList<JSONObject>()
    val runs = LinkedHashMap<String, MutableList<JSONObject>>()

    /** 已经连好并打开。 */
    fun connect() {
        on = true
        url = "https://api.example.com/v1"
        model = "model-a-mini"
        hasKey = true
    }

    private fun home() = JSONObject().put("on", on).put("style", style).put("url", url).put("model", model).put("hasKey", hasKey).put("chatPrompt", chatPrompt).put("manage", manage).put("act", act)
        .put("manageModel", manageModel).put("managePrompt", managePrompt).put("defaultPrompt", PROMPT).put("turns", turns).put("remind", remind).put("budget", budget)
        .put("today", 18_200).put("records", log.size).put("encryption", true).put("tools", JSONObject(tools as Map<*, *>))

    fun record(title: String, sent: String, answer: String) {
        log.add(0, JSONObject().put("id", log.size + 1).put("at", now.epochSecond).put("kind", "norhaven").put("title", title).put("model", model).put("host", "api.example.com").put("size", sent.length).put("error", "").put("sent", sent).put("answer", answer))
    }

    private fun step(type: String, vararg parts: Pair<String, Any?>) = JSONObject().put("type", type).also { step -> parts.forEach { (name, value) -> step.put(name, value) } }

    private fun done(answer: String, tokens: Int = 6000, extra: JSONObject.() -> Unit = {}) = step("done", "answer" to answer, "refs" to JSONArray(), "chart" to JSONObject.NULL, "failed" to JSONArray(), "model" to model, "input" to tokens - 200, "output" to 200, "guessed" to false, "cut" to false, "stopped" to false).apply(extra)

    private fun plan(id: String, vararg steps: JSONObject) = step("plan", "plan" to JSONObject().put("id", id).put("steps", JSONArray(steps.toList())))

    private fun act(id: String, title: String, target: String, module: String, danger: Boolean = false, text: String = "", vararg details: Pair<String, String>) =
        JSONObject().put("id", id).put("title", title).put("target", target).put("module", module).put("danger", danger).put("text", text).put("details", JSONArray(details.map { JSONObject().put("label", it.first).put("value", it.second) }))

    /** 按问题里的字决定怎么答。 */
    private fun steps(body: JSONObject): List<JSONObject> {
        val text = body.getString("text")
        return when {
            "报错" in text -> written(CODE)
            "贵" in text -> written(TABLE)
            "最闲" in text -> listOf(step("tool", "text" to "正在查看"), *written(LAZY).dropLast(1).toTypedArray(), done(LAZY, 34_000) {
                put("refs", JSONArray("""[{"type":"node","service":"k1","serviceKind":"komari","serviceName":"Komari","id":"n2","name":"香港 01"},{"type":"renew","service":"r1","serviceKind":"renewlet","serviceName":"Renewlet","id":"vps","name":"香港 VPS"}]"""))
                put("chart", JSONObject("""{"title":"近 7 天处理器平均占用","unit":"%","rows":[{"name":"香港 01","value":2,"on":true},{"name":"东京 02","value":18.5,"on":false},{"name":"洛杉矶 01","value":24,"on":false}]}"""))
                put("failed", JSONArray(listOf("NPM")))
            })
            "收拾" in text -> listOf(
                step("text", "text" to "东京 02 上还有 **2 个容器**和 **1 个站点**。要做这几步，你看看哪些要做："),
                plan("p1", act("s1", "停止容器", "files", "容器"), act("s2", "停用站点", "files.example.com", "反向代理", details = arrayOf("开关" to "关")), act("s3", "删除节点", "东京 02", "Komari", danger = true)),
                done("东京 02 上还有 **2 个容器**和 **1 个站点**。要做这几步，你看看哪些要做："),
            )
            "已读" in text -> listOf(step("did", "title" to "标为已读", "target" to "12 条通知"), plan("p2", act("s1", "暂停提醒", "东京 02", "Komari", details = arrayOf("到" to "今天 24:00"))), done("其余的标好了。"))
            "回复" in text -> listOf(plan("p3", act("s1", "发送邮件", "ops@example.com", "邮件", text = "你好，\n\n维护时间收到，周二凌晨可以。", details = arrayOf("主题" to "Re: 维护通知"))), done("写好了，你看看："))
            else -> written("收到：$text")
        }
    }

    private fun written(answer: String) = answer.chunked(24).map { step("text", "text" to it) } + done(answer)

    /** 逐段发来的内容，从第 [start] 步以后开始；没有这次回答时返回 null。 */
    fun stream(id: String, start: Int): String? {
        val steps = runs[id] ?: return null
        return steps.drop(start).take(chunk).withIndex().joinToString("") { (index, step) -> "id: ${start + index + 1}\ndata: $step\n\n" } + ": ping\n\n"
    }

    fun start(steps: List<JSONObject>): JSONObject {
        val id = "run${runs.size + 1}"
        runs[id] = steps.toMutableList()
        return JSONObject().put("run", id)
    }

    /** 收下一个文件。 */
    fun take(name: String, size: Int): JSONObject {
        val id = "f${files.size + 1}"
        files[id] = name to size
        return JSONObject().put("id", id).put("name", name).put("size", size).put("cut", false).put("kind", if (name.endsWith(".jpg")) "image" else if (name.endsWith(".pdf")) "pdf" else "text")
    }

    private fun usage() = JSONObject().put("today", "${LocalDate.now()}").put("items", JSONArray((0L until 12).flatMap { ago ->
        val day = "${LocalDate.now().minusDays(ago)}"
        fun row(kind: String, model: String, tokens: Long, times: Int) = JSONObject().put("day", day).put("kind", kind).put("model", model).put("input", tokens * 4 / 5).put("output", tokens / 5).put("times", times).put("guessed", false)
        listOfNotNull(row("chat", "model-b-pro", 12_000 + ago * 7_000 % 31_000, 6), row("norhaven", "model-a-mini", 5_200 + ago * 3_000 % 9_000, 3).takeIf { ago % 3 != 2L }, row("mail", "model-a-large", 1_000, 1).takeIf { ago % 2 == 0L })
    }))

    /** 不属于这些接口时返回 null。 */
    fun answer(method: String, path: String, body: JSONObject): JSONObject? {
        if (!path.startsWith("/api/assistant")) return null
        val rest = path.removePrefix("/api/assistant")
        broken?.takeIf { method == "POST" }?.let { return JSONObject().put("error", it).put("status", 502) }
        return when ("$method $rest") {
            "GET " -> home()
            "PATCH " -> {
                body.keys().forEach { name ->
                    when (name) {
                        "on" -> on = body.getBoolean(name)
                        "manage" -> manage = body.getBoolean(name)
                        "act" -> act = body.getBoolean(name)
                        "model" -> model = body.getString(name)
                        "manageModel" -> manageModel = body.getString(name)
                        "chatPrompt" -> chatPrompt = body.getString(name)
                        "managePrompt" -> managePrompt = body.getString(name).takeIf { it != PROMPT }.orEmpty()
                        "turns" -> turns = body.getInt(name)
                        "remind" -> remind = body.getInt(name)
                        "budget" -> budget = body.getInt(name)
                    }
                }
                home()
            }
            "POST /models" -> JSONObject().put("models", JSONArray(models))
            "POST /test" -> JSONObject().put("seconds", 1.24).put("reply", "可以").put("tools", body.getString("model") !in plain).also { tools[body.getString("model")] = body.getString("model") !in plain }
            "PUT /model" -> {
                style = body.getString("style")
                url = body.getString("url")
                model = body.getString("model")
                hasKey = body.optString("key").isNotEmpty() || !body.has("key") && hasKey
                home()
            }
            "DELETE /model" -> {
                on = false
                url = ""
                model = ""
                hasKey = false
                home()
            }
            "GET /usage" -> usage()
            "GET /actions" -> JSONObject().put("items", JSONArray("""[{"id":2,"module":"容器","action":"停止容器","target":"files","error":"","createdAt":"2026-12-30 03:12:00"},{"id":1,"module":"反向代理","action":"停用站点","target":"files.example.com","error":"没有连上","createdAt":"2026-12-29 08:00:00"}]"""))
            "POST /runs" -> {
                asked += body
                if (full && !body.optBoolean("over")) JSONObject().put("limit", JSONObject().put("used", 200_000).put("budget", 200_000))
                else if (endless) start(written("一二三四五六七八九十".repeat(8)).dropLast(1).take(2)) else start(steps(body))
            }
            "POST /compact" -> JSONObject().put("job", "j1")
            "GET /jobs/j1" -> JSONObject().put("data", JSONObject().put("summary", "用户在整理服务器，已经清理过旧镜像。"))
            "POST /mail" -> JSONObject().put("data", JSONObject().put("answer", "下周二 02:00 维护 30 分钟，**不用处理**。"))
            "POST /files/drive" -> take(body.getString("path").substringAfterLast('/'), 1200)
            "GET /log" -> JSONObject().put("items", JSONArray(log))
            "DELETE /log" -> JSONObject().put("success", true).also { log.clear() }
            else -> when {
                method == "DELETE" && rest.startsWith("/runs/") -> JSONObject().put("success", true).also {
                    endless = false
                    runs.getValue(rest.removePrefix("/runs/")).run { add(done("一二三四五六七八九十".repeat(4) + "一二三四五六七八") { put("stopped", true) }) }
                }
                rest.startsWith("/plans/") -> {
                    val picked = body.getJSONArray("steps").let { list -> List(list.length()) { list.getString(it) } }
                    confirmed += picked
                    val bad = picked.indexOf(failing)
                    val steps = (if (bad < 0) picked else picked.take(bad + 1)).flatMap { id -> listOf(step("step", "id" to id, "state" to "running", "note" to ""), step("step", "id" to id, "state" to if (id == failing) "failed" else "done", "note" to if (id == failing) "连不上反向代理" else "")) }
                    start(steps + step("done", "ok" to (bad < 0), "text" to if (bad in 0 until picked.lastIndex) "后面 ${picked.lastIndex - bad} 件没有做" else ""))
                }
                else -> log.first { "/log/${it.getInt("id")}" == rest }
            }
        }
    }

    companion object {
        const val PROMPT = "你是 Norhaven AI 助手，用中文回答，尽量简短。"
        const val CODE = "**磁盘满了**，数据库写不进去，所以容器一直重启。\n\n先看是谁占的：\n\n```bash\ndf -h\ndocker system df\n```\n\n多半是旧镜像：\n\n1. 先停掉不用的\n2. 再清理，见 [说明](https://docs.example.com/prune)"
        const val TABLE = "比 11 月多了 **${"$"}14.20**，主要是两项：\n\n| 项目 | 11 月 | 12 月 |\n|---|---|---|\n| 流量 | ${"$"}6.10 | ${"$"}15.80 |\n| 快照 | ${"$"}2.00 | ${"$"}6.50 |\n| 主机 | ${"$"}12.00 | ${"$"}12.00 |\n\n流量在 12 月 18 日超出了套餐。"
        const val LAZY = "**香港 01** 最闲：处理器平均 2%，流量只用了 3%。\n\n- 没有站点跑在上面\n- 明天到期，每月 ¥32"
    }
}
