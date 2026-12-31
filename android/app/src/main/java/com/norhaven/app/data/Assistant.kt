package com.norhaven.app.data

import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject

/** AI 助手的设置，都存在服务器上；密钥只知道有没有。 */
data class AssistantHome(
    val on: Boolean = false,
    /** openai 或 anthropic。 */
    val style: String = OPENAI, val url: String = "", val model: String = "", val hasKey: Boolean = false,
    val sees: Set<String> = emptySet(),
    /** 添加了的模块里有哪些内容可以勾选。 */
    val available: Set<String> = emptySet(),
    val limit: Int = 50, val today: Int = 0, val records: Int = 0, val encryption: Boolean = true,
) {
    val host get() = url.substringAfter("://").substringBefore('/')

    companion object {
        const val OPENAI = "openai"
        const val ANTHROPIC = "anthropic"
        const val MAILS = "mails"
    }
}

/** 填写中的接口；[key] 为 null 表示用原来的密钥。 */
data class ModelForm(val style: String, val url: String, val key: String?, val model: String = "")

/** 回答里提到的一项，用来打开它；[type] 为 node、renew、proxy、site 或 container。 */
data class AssistantRef(val type: String, val service: String, val serviceKind: String, val serviceName: String, val id: String, val name: String)

/** 回答下面的图；数字来自服务器读到的内容，不是模型写的。 */
data class AssistantChart(val title: String, val unit: String, val rows: List<Bar>) {
    data class Bar(val name: String, val value: Double, val on: Boolean)
}

/** 一次回答；[failed] 是没有读到内容的模块。 */
data class AssistantReply(val answer: String, val refs: List<AssistantRef> = emptyList(), val chart: AssistantChart? = null, val failed: List<String> = emptyList())

/** 一问一答；[reply] 和 [error] 都为空时还在等。 */
data class AssistantTurn(val question: String, val reply: AssistantReply? = null, val error: String? = null)

/** 一次发送的记录；[sent] 是发出去的全部内容，列表里没有。 */
data class SentRecord(val id: Long, val at: Instant, val title: String, val model: String, val host: String, val size: Int, val error: String, val sent: String, val answer: String)

private fun JSONObject.toAssistantHome() = AssistantHome(
    optBoolean("on"), text("style") ?: AssistantHome.OPENAI, text("url").orEmpty(), text("model").orEmpty(), optBoolean("hasKey"), strings("sees").toSet(), strings("available").toSet(),
    optInt("limit", 50), optInt("today"), optInt("records"), optBoolean("encryption", true),
)

private fun JSONObject.toReply() = AssistantReply(
    text("answer").orEmpty(),
    objects("refs").map { AssistantRef(it.text("type").orEmpty(), it.text("service").orEmpty(), it.text("serviceKind").orEmpty(), it.text("serviceName").orEmpty(), it.text("id").orEmpty(), it.text("name").orEmpty()) },
    optJSONObject("chart")?.let { chart -> AssistantChart(chart.text("title").orEmpty(), chart.text("unit").orEmpty(), chart.objects("rows").map { AssistantChart.Bar(it.text("name").orEmpty(), it.optDouble("value", 0.0), it.optBoolean("on")) }) },
    strings("failed"),
)

private fun AssistantReply.toJson(): JSONObject = JSONObject().put("answer", answer).put("failed", failed.toJson())
    .put("refs", JSONArray(refs.map { JSONObject().put("type", it.type).put("service", it.service).put("serviceKind", it.serviceKind).put("serviceName", it.serviceName).put("id", it.id).put("name", it.name) }))
    .put("chart", chart?.let { chart -> JSONObject().put("title", chart.title).put("unit", chart.unit).put("rows", JSONArray(chart.rows.map { JSONObject().put("name", it.name).put("value", it.value).put("on", it.on) })) })

/** 把答完的对话存成一段文字。 */
fun saveTurns(turns: List<AssistantTurn>): String =
    JSONArray(turns.mapNotNull { turn -> turn.reply?.let { JSONObject().put("question", turn.question).put("reply", it.toJson()) } }).toString()

fun readTurns(saved: String?): List<AssistantTurn> = saved?.let { text ->
    runCatching { JSONArray(text).objects().map { AssistantTurn(it.getString("question"), it.getJSONObject("reply").toReply()) } }.getOrNull()
}.orEmpty()

private fun JSONObject.toRecord() = SentRecord(
    getLong("id"), Instant.ofEpochSecond(optLong("at")), text("title").orEmpty(), text("model").orEmpty(), text("host").orEmpty(), optInt("size"), text("error").orEmpty(), text("sent").orEmpty(), text("answer").orEmpty(),
)

private fun ModelForm.toBody() = JSONObject().put("style", style).put("url", url.trim()).put("model", model.trim()).apply { if (key != null) put("key", key.trim()) }

suspend fun Api.assistant(): AssistantHome = call("GET", "/api/assistant") { it.toAssistantHome() }

/** 只改带上的几项。 */
suspend fun Api.changeAssistant(on: Boolean? = null, sees: Set<String>? = null, limit: Int? = null): AssistantHome =
    call("PATCH", "/api/assistant", body = JSONObject().apply {
        if (on != null) put("on", on)
        if (sees != null) put("sees", JSONArray(sees))
        if (limit != null) put("limit", limit)
    }) { it.toAssistantHome() }

suspend fun Api.assistantModels(form: ModelForm): List<String> = call("POST", "/api/assistant/models", body = form.toBody()) { it.strings("models") }

/** 问一句试试，返回用了几秒。 */
suspend fun Api.testModel(form: ModelForm): Double = call("POST", "/api/assistant/test", body = form.toBody()) { it.optDouble("seconds", 0.0) }

suspend fun Api.useModel(form: ModelForm): AssistantHome = call("PUT", "/api/assistant/model", body = form.toBody()) { it.toAssistantHome() }

suspend fun Api.dropModel(): AssistantHome = call("DELETE", "/api/assistant/model") { it.toAssistantHome() }

/** 回答较慢，会等到完成。 */
private suspend fun Api.answered(path: String, body: JSONObject): AssistantReply {
    var reply = call("POST", path, body = body) { it }
    while (reply.has("job")) {
        val job = reply.getString("job")
        reply = call("GET", "/api/assistant/jobs/${segment(job)}") { it }
    }
    return reply.getJSONObject("data").toReply()
}

suspend fun Api.ask(question: String, history: List<AssistantTurn>): AssistantReply = answered(
    "/api/assistant/ask",
    JSONObject().put("question", question).put("history", JSONArray(history.mapNotNull { turn -> turn.reply?.let { JSONObject().put("question", turn.question).put("answer", it.answer) } })),
)

suspend fun Api.summarizeMail(subject: String, text: String): AssistantReply = answered("/api/assistant/mail", JSONObject().put("subject", subject).put("text", text))

suspend fun Api.sentRecords(): List<SentRecord> = call("GET", "/api/assistant/log") { body -> body.objects("items").map { it.toRecord() } }

suspend fun Api.sentRecord(id: Long): SentRecord = call("GET", "/api/assistant/log/$id") { it.toRecord() }

suspend fun Api.clearSent() = call("DELETE", "/api/assistant/log") {}
