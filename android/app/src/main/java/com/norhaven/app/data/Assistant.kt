package com.norhaven.app.data

import java.time.Instant
import java.time.LocalDate
import org.json.JSONArray
import org.json.JSONObject

/** 两种模式：随便聊，或者用 App 里的功能。 */
enum class ChatMode(val id: String, val label: String) {
    CHAT("chat", "聊天"), NORHAVEN("norhaven", "Norhaven");

    companion object {
        fun of(id: String?) = entries.firstOrNull { it.id == id } ?: CHAT
    }
}

/** AI 助手的设置，都存在服务器上；密钥只知道有没有。manage 开头的是 Norhaven 模式的。 */
data class AssistantHome(
    val on: Boolean = false,
    /** openai 或 anthropic。 */
    val style: String = OPENAI, val url: String = "", val model: String = "", val hasKey: Boolean = false,
    val chatPrompt: String = "",
    val manage: Boolean = true,
    /** 关掉后只能查看。 */
    val act: Boolean = true,
    /** 为空时和聊天用同一个。 */
    val manageModel: String = "",
    /** 为空时用 [defaultPrompt]。 */
    val managePrompt: String = "", val defaultPrompt: String = "",
    val turns: Int = 10, val remind: Int = 30_000,
    /** 每天最多用多少 token，0 是不限。 */
    val budget: Int = 0,
    val today: Int = 0, val records: Int = 0, val encryption: Boolean = true,
    /** 试过的模型能不能用工具。 */
    val tools: Map<String, Boolean> = emptyMap(),
) {
    val host get() = url.substringAfter("://").substringBefore('/')

    fun modelOf(mode: ChatMode) = if (mode == ChatMode.NORHAVEN) manageModel.ifEmpty { model } else model

    companion object {
        const val OPENAI = "openai"
        const val ANTHROPIC = "anthropic"
    }
}

/** 填写中的接口；[key] 为 null 表示用原来的密钥。 */
data class ModelForm(val style: String, val url: String, val key: String?, val model: String = "")

/** 试了一下模型：用了几秒，能不能用工具。 */
data class ModelTry(val seconds: Double, val tools: Boolean)

/** 回答里提到的一项，用来打开它；[type] 为 node、renew、proxy、site、container、notice 或 mail。 */
data class AssistantRef(val type: String, val service: String, val serviceKind: String, val serviceName: String, val id: String, val name: String)

/** 回答下面的图；数字来自服务器读到的内容，不是模型写的。 */
data class AssistantChart(val title: String, val unit: String, val rows: List<Bar>) {
    data class Bar(val name: String, val value: Double, val on: Boolean)
}

/** 直接做了的一件事，例如标记已读。 */
data class Did(val title: String, val target: String)

/** 单子上的一件事；[text] 是要发出去的全文。 */
data class PlanStep(
    val id: String, val title: String, val target: String, val module: String, val details: List<Pair<String, String>>, val text: String, val danger: Boolean,
    val state: String = WAITING, val note: String = "",
) {
    companion object {
        const val WAITING = "waiting"
        const val RUNNING = "running"
        const val DONE = "done"
        const val FAILED = "failed"
        const val SKIPPED = "skipped"
    }
}

/** 要用户确认的单子；[state] 和每一件的状态用同样的几种，SKIPPED 表示用户没有做。 */
data class ChatPlan(val id: String, val steps: List<PlanStep>, val state: String = PlanStep.WAITING, val result: String = "") {
    /** 告诉模型后来怎么样了。 */
    val summary: String
        get() {
            fun names(state: String) = steps.filter { it.state == state }.joinToString("、") { "${it.title} ${it.target}".trim() + if (state == PlanStep.FAILED) "（${it.note}）" else "" }
            if (state == PlanStep.WAITING) return "单子还没有确认"
            if (state == PlanStep.SKIPPED) return "用户没有确认，都没有做"
            return listOf("已完成" to names(PlanStep.DONE), "失败" to names(PlanStep.FAILED), "没有做" to names(PlanStep.SKIPPED) + names(PlanStep.WAITING)).filter { it.second.isNotEmpty() }.joinToString("；") { "${it.first}：${it.second}" }.take(4000)
        }
}

/** 一次回答；[failed] 是没有读到内容的模块，[guessed] 表示用量是估算的，[cut] 表示太长没有写完。 */
data class AssistantReply(
    val answer: String, val refs: List<AssistantRef> = emptyList(), val chart: AssistantChart? = null, val failed: List<String> = emptyList(),
    val did: List<Did> = emptyList(), val plan: ChatPlan? = null,
    val model: String = "", val input: Int = 0, val output: Int = 0, val guessed: Boolean = false, val cut: Boolean = false, val stopped: Boolean = false,
) {
    val tokens get() = input + output
}

/** 发给模型的一个文件；[id] 是它在服务器上的编号，几小时后失效。[thumb] 是图片的缩略图。 */
data class ChatFile(val id: String, val name: String, val kind: String, val size: Long, val thumb: String? = null)

/** 一问一答。[run] 不为空时还在生成或执行，离开后再回来能接着收。 */
data class AssistantTurn(val question: String, val reply: AssistantReply? = null, val error: String? = null, val files: List<ChatFile> = emptyList(), val run: String? = null) {
    val waiting get() = error == null && (reply == null || run != null)
}

/** 一个对话。[summary] 是前 [folded] 轮压缩成的摘要；[model] 为空时用设置里的。 */
data class Talk(
    val id: String, val mode: ChatMode, val title: String = "", val at: Instant = Instant.EPOCH, val turns: List<AssistantTurn> = emptyList(),
    val model: String = "", val summary: String = "", val folded: Int = 0,
) {
    val busy get() = turns.lastOrNull()?.run != null || turns.lastOrNull()?.let { it.reply == null && it.error == null } == true
    val head get() = TalkHead(id, mode, title, at, turns.size, turns.sumOf { it.reply?.tokens ?: 0 })

    /** 下次提问大约要带上多少 token：摘要、没有压缩的几轮。 */
    fun carried(rounds: Int): Int = tokensOf(summary) + turns.drop(folded).takeLast(rounds).sumOf { tokensOf(it.question) + tokensOf(it.reply?.answer.orEmpty()) }
}

/** 对话列表里的一行。 */
data class TalkHead(val id: String, val mode: ChatMode, val title: String, val at: Instant, val turns: Int, val tokens: Int)

/** 按字数估算 token：汉字大约一个字一个，其他大约四个字符一个。 */
fun tokensOf(text: String): Int {
    val wide = text.count { it.code >= 0x2E80 }
    return wide + (text.length - wide + 3) / 4
}

/** 用量写成看得懂的样子，例如 6 千、3.1 万。 */
fun tokenText(count: Long): String = when {
    count < 1000 -> "$count"
    count < 9_950 -> "${trimmed(count / 1000.0)} 千"
    count < 99_995_000 -> "${trimmed(count / 10_000.0)} 万"
    else -> "${trimmed(count / 100_000_000.0)} 亿"
}

private fun trimmed(value: Double) = "%.${if (value < 100) 1 else 0}f".format(value).removeSuffix(".0")

/** 一天里一个用途、一个模型用了多少；[kind] 为 chat、norhaven、mail 或 test。 */
data class UsageRow(val day: LocalDate, val kind: String, val model: String, val input: Long, val output: Long, val times: Int, val guessed: Boolean) {
    val tokens get() = input + output
}

data class Usage(val today: LocalDate, val rows: List<UsageRow>)

/** 一次发送的记录；[sent] 是发出去的全部内容，列表里没有。 */
data class SentRecord(val id: Long, val at: Instant, val title: String, val model: String, val host: String, val size: Int, val error: String, val sent: String, val answer: String)

/** AI 助手做过的一次修改。 */
data class AiAction(val module: String, val action: ServiceAction)

private fun JSONObject.toAssistantHome() = AssistantHome(
    optBoolean("on"), text("style") ?: AssistantHome.OPENAI, text("url").orEmpty(), text("model").orEmpty(), optBoolean("hasKey"), text("chatPrompt").orEmpty(),
    optBoolean("manage", true), optBoolean("act", true), text("manageModel").orEmpty(), text("managePrompt").orEmpty(), text("defaultPrompt").orEmpty(),
    optInt("turns", 10), optInt("remind", 30_000), optInt("budget"), optInt("today"), optInt("records"), optBoolean("encryption", true),
    optJSONObject("tools")?.let { tools -> tools.keys().asSequence().associateWith { tools.optBoolean(it) } }.orEmpty(),
)

internal fun JSONObject.toPlan() = ChatPlan(
    getString("id"),
    objects("steps").map { step ->
        PlanStep(step.getString("id"), step.text("title").orEmpty(), step.text("target").orEmpty(), step.text("module").orEmpty(), step.objects("details").map { it.text("label").orEmpty() to it.text("value").orEmpty() },
            step.text("text").orEmpty(), step.optBoolean("danger"), step.text("state") ?: PlanStep.WAITING, step.text("note").orEmpty())
    },
    text("state") ?: PlanStep.WAITING, text("result").orEmpty(),
)

private fun ChatPlan.toJson() = JSONObject().put("id", id).put("state", state).put("result", result).put("steps", JSONArray(steps.map { step ->
    JSONObject().put("id", step.id).put("title", step.title).put("target", step.target).put("module", step.module).put("text", step.text).put("danger", step.danger).put("state", step.state).put("note", step.note)
        .put("details", JSONArray(step.details.map { JSONObject().put("label", it.first).put("value", it.second) }))
}))

internal fun JSONObject.toReply() = AssistantReply(
    text("answer").orEmpty(),
    objects("refs").map { AssistantRef(it.text("type").orEmpty(), it.text("service").orEmpty(), it.text("serviceKind").orEmpty(), it.text("serviceName").orEmpty(), it.text("id").orEmpty(), it.text("name").orEmpty()) },
    optJSONObject("chart")?.let { chart -> AssistantChart(chart.text("title").orEmpty(), chart.text("unit").orEmpty(), chart.objects("rows").map { AssistantChart.Bar(it.text("name").orEmpty(), it.optDouble("value", 0.0), it.optBoolean("on")) }) }?.takeIf { it.rows.isNotEmpty() },
    strings("failed"), objects("did").map { Did(it.text("title").orEmpty(), it.text("target").orEmpty()) }, optJSONObject("plan")?.toPlan(),
    text("model").orEmpty(), optInt("input"), optInt("output"), optBoolean("guessed"), optBoolean("cut"), optBoolean("stopped"),
)

private fun AssistantReply.toJson(): JSONObject = JSONObject().put("answer", answer).put("failed", failed.toJson())
    .put("refs", JSONArray(refs.map { JSONObject().put("type", it.type).put("service", it.service).put("serviceKind", it.serviceKind).put("serviceName", it.serviceName).put("id", it.id).put("name", it.name) }))
    .put("chart", chart?.let { chart -> JSONObject().put("title", chart.title).put("unit", chart.unit).put("rows", JSONArray(chart.rows.map { JSONObject().put("name", it.name).put("value", it.value).put("on", it.on) })) })
    .put("did", JSONArray(did.map { JSONObject().put("title", it.title).put("target", it.target) })).put("plan", plan?.toJson())
    .put("model", model).put("input", input).put("output", output).put("guessed", guessed).put("cut", cut).put("stopped", stopped)

private fun AssistantTurn.toJson() = JSONObject().put("question", question).put("reply", reply?.toJson()).put("error", error).put("run", run)
    .put("files", JSONArray(files.map { JSONObject().put("id", it.id).put("name", it.name).put("kind", it.kind).put("size", it.size).put("thumb", it.thumb) }))

private fun JSONObject.toTurn() = AssistantTurn(
    getString("question"), optJSONObject("reply")?.toReply(), text("error"),
    objects("files").map { ChatFile(it.text("id").orEmpty(), it.text("name").orEmpty(), it.text("kind").orEmpty(), it.optLong("size"), it.text("thumb")) }, text("run"),
)

/** 把一个对话存成一段文字。 */
fun Talk.saved(): String = JSONObject().put("id", id).put("mode", mode.id).put("title", title).put("at", at.toEpochMilli()).put("model", model).put("summary", summary).put("folded", folded).put("turns", JSONArray(turns.map { it.toJson() })).toString()

/** 读不懂时返回 null。 */
fun readTalk(saved: String): Talk? = runCatching {
    JSONObject(saved).run { Talk(getString("id"), ChatMode.of(text("mode")), text("title").orEmpty(), Instant.ofEpochMilli(getLong("at")), objects("turns").map { it.toTurn() }, text("model").orEmpty(), text("summary").orEmpty(), optInt("folded")) }
}.getOrNull()

internal fun TalkHead.toJson() = JSONObject().put("id", id).put("mode", mode.id).put("title", title).put("at", at.toEpochMilli()).put("turns", turns).put("tokens", tokens)

internal fun JSONObject.toTalkHead() = TalkHead(getString("id"), ChatMode.of(text("mode")), text("title").orEmpty(), Instant.ofEpochMilli(getLong("at")), optInt("turns"), optInt("tokens"))

/** 4.5 只有一段对话，问的都是服务器的内容。 */
internal fun readOldTurns(saved: String): List<AssistantTurn> = runCatching { JSONArray(saved).objects().map { it.toTurn() } }.getOrNull().orEmpty()

private fun JSONObject.toRecord() = SentRecord(
    getLong("id"), Instant.ofEpochSecond(optLong("at")), text("title").orEmpty(), text("model").orEmpty(), text("host").orEmpty(), optInt("size"), text("error").orEmpty(), text("sent").orEmpty(), text("answer").orEmpty(),
)

private fun ModelForm.toBody() = JSONObject().put("style", style).put("url", url.trim()).put("model", model.trim()).apply { if (key != null) put("key", key.trim()) }

/** 前面的几轮；没有答成的不带，文件只有上一轮的还用得上。 */
private fun List<AssistantTurn>.toHistory() = filter { it.reply != null }.let { turns ->
    JSONArray(turns.mapIndexed { index, turn ->
        JSONObject().put("question", turn.question).put("answer", turn.reply!!.answer).put("note", turn.reply.plan?.summary.orEmpty()).put("names", JSONArray(turn.files.map { it.name }))
            .put("files", JSONArray(if (index == turns.lastIndex) turn.files.map { it.id } else emptyList()))
    })
}

// ---------- 接口 ----------

suspend fun Api.assistant(): AssistantHome = call("GET", "/api/assistant") { it.toAssistantHome() }

/** 只改带上的几项，名称见 [AssistantHome]。 */
suspend fun Api.changeAssistant(vararg changes: Pair<String, Any>): AssistantHome = call("PATCH", "/api/assistant", body = JSONObject(changes.toMap())) { it.toAssistantHome() }

suspend fun Api.assistantModels(form: ModelForm): List<String> = call("POST", "/api/assistant/models", body = form.toBody()) { it.strings("models") }

/** 问一句试试。 */
suspend fun Api.testModel(form: ModelForm): ModelTry = call("POST", "/api/assistant/test", body = form.toBody()) { ModelTry(it.optDouble("seconds", 0.0), it.optBoolean("tools")) }

suspend fun Api.useModel(form: ModelForm): AssistantHome = call("PUT", "/api/assistant/model", body = form.toBody()) { it.toAssistantHome() }

suspend fun Api.dropModel(): AssistantHome = call("DELETE", "/api/assistant/model") { it.toAssistantHome() }

suspend fun Api.usage(days: Int): Usage = call("GET", "/api/assistant/usage", mapOf("days" to "$days")) { body ->
    Usage(LocalDate.parse(body.getString("today")), body.objects("items").map {
        UsageRow(LocalDate.parse(it.getString("day")), it.text("kind").orEmpty(), it.text("model").orEmpty(), it.optLong("input"), it.optLong("output"), it.optInt("times"), it.optBoolean("guessed"))
    })
}

/** 提问的结果：开始回答了，或者今天用到上限了。 */
sealed interface Asked {
    class Started(val run: String) : Asked
    class Limited(val used: Int, val budget: Int) : Asked
}

/** 问一句；[over] 表示用到上限了也继续。 */
suspend fun Api.ask(talk: Talk, turn: AssistantTurn, before: List<AssistantTurn>, model: String, over: Boolean): Asked = call(
    "POST", "/api/assistant/runs",
    body = JSONObject().put("mode", talk.mode.id).put("text", turn.question).put("files", JSONArray(turn.files.map { it.id })).put("history", before.toHistory()).put("summary", talk.summary).put("model", model).put("over", over),
) { body -> body.optJSONObject("limit")?.let { Asked.Limited(it.optInt("used"), it.optInt("budget")) } ?: Asked.Started(body.getString("run")) }

/** 停下来，已经写出来的留着。 */
suspend fun Api.stopRun(run: String) = call("DELETE", "/api/assistant/runs/${segment(run)}") {}

/** 执行确认了的几件事，返回编号，经过和回答一样接收。 */
suspend fun Api.carryOut(plan: String, steps: List<String>): String = call("POST", "/api/assistant/plans/${segment(plan)}", body = JSONObject().put("steps", JSONArray(steps))) { it.getString("run") }

/** 较慢的，会等到完成。 */
private suspend fun Api.answered(path: String, body: JSONObject): JSONObject {
    var reply = call("POST", path, body = body) { it }
    while (reply.has("job")) {
        val job = reply.getString("job")
        reply = call("GET", "/api/assistant/jobs/${segment(job)}") { it }
    }
    return reply.getJSONObject("data")
}

/** 把前面的对话压缩成一段摘要。 */
suspend fun Api.compact(talk: Talk, turns: List<AssistantTurn>, model: String): String =
    answered("/api/assistant/compact", JSONObject().put("mode", talk.mode.id).put("summary", talk.summary).put("turns", turns.toHistory()).put("model", model)).getString("summary")

suspend fun Api.summarizeMail(subject: String, text: String): String = answered("/api/assistant/mail", JSONObject().put("subject", subject).put("text", text)).getString("answer")

private fun JSONObject.toChatFile(thumb: String?) = ChatFile(getString("id"), text("name").orEmpty(), text("kind").orEmpty(), optLong("size"), thumb)

/** 交给服务器一个文件，发给模型后几小时就删掉。 */
suspend fun Api.addChatFile(name: String, content: ByteArray, thumb: String? = null): ChatFile = send("/api/assistant/files", mapOf("name" to name), content) { it.toChatFile(thumb) }

/** 让服务器直接从网盘里取。 */
suspend fun Api.addDriveFile(service: String, path: String): ChatFile = call("POST", "/api/assistant/files/drive", body = JSONObject().put("service", service).put("path", path)) { it.toChatFile(null) }

suspend fun Api.sentRecords(): List<SentRecord> = call("GET", "/api/assistant/log") { body -> body.objects("items").map { it.toRecord() } }

suspend fun Api.sentRecord(id: Long): SentRecord = call("GET", "/api/assistant/log/$id") { it.toRecord() }

suspend fun Api.clearSent() = call("DELETE", "/api/assistant/log") {}

suspend fun Api.aiActions(): List<AiAction> = call("GET", "/api/assistant/actions") { body -> body.objects("items").map { AiAction(it.text("module").orEmpty(), it.toServiceAction()) } }
