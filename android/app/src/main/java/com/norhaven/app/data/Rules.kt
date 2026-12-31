package com.norhaven.app.data

import java.time.Duration
import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject

/** 脚本菜单里要按的一个按钮；[data] 每次可能不同，主要按 [text] 找。 */
data class RuleStep(val text: String, val data: String) {
    /** 去掉开头表情后的文字。 */
    val label get() = splitMark(text).second.ifEmpty { text }
}

/** 规则里的一个条件或一件要做的事，[type] 决定用到哪几项。[id] 为空表示全部，或触发的那一个。 */
data class RulePart(
    val type: String,
    val service: String = "",
    val id: String = "",
    val name: String = "",
    val metric: String = "offline",
    val limit: Int = 90,
    val seconds: Int = 0,
    val state: String = "stopped",
    val days: Int = 7,
    val at: String = "03:00",
    val from: String = "03:00",
    val to: String = "05:00",
    val action: String = "restart",
    val level: String = "ring",
    val command: String = "/start",
    val steps: List<RuleStep> = emptyList(),
    /** 从常用的里加进来、还没有选是哪一个。 */
    val open: Boolean = false,
) {
    /** 只按这种用到的内容提交。 */
    fun toBody(): JSONObject {
        val body = JSONObject().put("type", type)
        fun target() = body.put("service", service).put("id", id).put("name", name)
        when (type) {
            NODE -> target().put("metric", metric).put("limit", limit).put("seconds", seconds)
            CONTAINER -> target().put("state", state).put("seconds", seconds).put("action", action)
            SITE -> target().put("seconds", seconds)
            CERT, RENEW, RESET -> target().put("days", days)
            TIME -> body.put("at", at)
            HOURS -> body.put("from", from).put("to", to)
            NOTIFY -> body.put("level", level)
            SCRIPT -> target().put("command", command).put("steps", JSONArray(steps.map { JSONObject().put("text", it.text).put("data", it.data) }))
        }
        return body
    }

    companion object {
        const val NODE = "node"
        const val CONTAINER = "container"
        const val SITE = "site"
        const val CERT = "cert"
        const val RENEW = "renew"
        const val RESET = "reset"
        const val TIME = "time"
        const val HOURS = "hours"
        const val NOTIFY = "notify"
        const val SCRIPT = "script"
    }
}

/** 一条自动处理的规则；[on] 为假时不判断，[note] 是自动停用的原因，[lost] 表示用到的模块已经不在。 */
data class Rule(
    val id: String = "",
    val name: String = "",
    val `when`: RulePart? = null,
    val also: List<RulePart> = emptyList(),
    val then: List<RulePart> = emptyList(),
    val auto: Boolean = false,
    val stop: Boolean = true,
    val limit: Int = 1,
    val on: Boolean = true,
    val note: String = "",
    val lost: Boolean = false,
    val summary: String = "",
) {
    /** 只是通知，不用先问。 */
    val onlyNotify get() = then.all { it.type == RulePart.NOTIFY }

    /** 该选的都选好了。 */
    val ready get() = `when` != null && then.isNotEmpty() && (listOf(`when`) + also + then).none { it.open }

    fun toBody(): JSONObject = JSONObject().put("name", name).put("when", `when`?.toBody()).put("also", JSONArray(also.map { it.toBody() })).put("then", JSONArray(then.map { it.toBody() }))
        .put("mode", if (auto) "auto" else "ask").put("fail", if (stop) "stop" else "go").put("limit", limit)
}

/** 一次运行里做的一件事。 */
data class RunStep(val label: String, val state: String, val note: String)

/** 一次运行；[script] 不为空时，脚本停在 [message] 那一页等用户确认。 */
data class RuleRun(val id: String, val name: String, val reason: String, val state: String, val error: String, val at: Instant, val steps: List<RunStep>, val script: String, val message: Long?) {
    val asking get() = state == "asking"
    val confirming get() = state == "confirm"
    val busy get() = state == "queued" || state == "running"
}

/** 夜里不响：这段时间里只有离线才响。 */
data class Quiet(val on: Boolean, val from: String, val to: String)

data class RuleHome(val items: List<Rule>, val runs: List<RuleRun>, val quiet: Quiet)

/** 可以选的一个节点、容器、网址等。 */
data class RuleTarget(val service: String, val serviceName: String, val id: String, val name: String, val note: String, val allow: List<String>)

/** 每一种可以选哪些，[failed] 是没有读到的模块。 */
data class RuleChoices(private val all: Map<String, List<RuleTarget>>, val failed: List<String>) {
    fun of(type: String) = all[type].orEmpty()
}

/** 试运行的结果：每个条件现在满不满足（没有读到时为空），会做哪些。 */
data class Trial(val met: Boolean, val checks: List<TrialCheck>, val seconds: Int, val plan: List<String>, val ask: Boolean)

data class TrialCheck(val text: String, val met: Boolean?, val note: String)

/** “5 分钟”；0 为空。 */
fun lastText(seconds: Int): String? = if (seconds < 60) null else spanText(Duration.ofSeconds(seconds.toLong()))

private fun JSONObject.toPart() = RulePart(
    text("type").orEmpty(), text("service").orEmpty(), text("id").orEmpty(), text("name").orEmpty(), text("metric") ?: "offline", optInt("limit", 90), optInt("seconds"), text("state") ?: "stopped",
    optInt("days", 7), text("at") ?: "03:00", text("from") ?: "03:00", text("to") ?: "05:00", text("action") ?: "restart", text("level") ?: "ring", text("command") ?: "/start",
    objects("steps").map { RuleStep(it.text("text").orEmpty(), it.text("data").orEmpty()) },
)

private fun JSONObject.toRule() = Rule(
    getString("id"), text("name").orEmpty(), getJSONObject("when").toPart(), objects("also").map { it.toPart() }, objects("then").map { it.toPart() }, text("mode") == "auto", text("fail") != "go",
    optInt("limit", 1), optBoolean("on"), text("note").orEmpty(), optBoolean("lost"), text("summary").orEmpty(),
)

private fun JSONObject.toRun() = RuleRun(
    getString("id"), text("name").orEmpty(), text("reason").orEmpty(), text("state").orEmpty(), text("error").orEmpty(), Instant.ofEpochSecond(optLong("at")),
    objects("steps").map { RunStep(it.text("label").orEmpty(), it.text("state").orEmpty(), it.text("note").orEmpty()) }, text("script").orEmpty(), optLong("message").takeIf { it > 0 },
)

private fun JSONObject.toQuiet() = Quiet(optBoolean("on"), text("from") ?: "23:00", text("to") ?: "07:00")

private fun JSONObject.toRuleHome() = RuleHome(objects("items").map { it.toRule() }, objects("runs").map { it.toRun() }, getJSONObject("quiet").toQuiet())

suspend fun Api.rules(): RuleHome = call("GET", "/api/rules") { it.toRuleHome() }

suspend fun Api.ruleChoices(): RuleChoices = call("GET", "/api/rules/choices") { body ->
    RuleChoices(
        listOf(RulePart.NODE, RulePart.CONTAINER, RulePart.SITE, RulePart.CERT, RulePart.RENEW, RulePart.SCRIPT).associateWith { type ->
            body.objects("${type}s").map { one ->
                RuleTarget(one.text("service").orEmpty(), one.text("serviceName").orEmpty(), one.getString("id"), one.text("name").orEmpty(), one.text("note").orEmpty(), one.optJSONArray("allow").orEmpty().let { list -> (0 until list.length()).map(list::getString) })
            }
        },
        body.optJSONArray("failed").orEmpty().let { list -> (0 until list.length()).map(list::getString) },
    )
}

suspend fun Api.saveRule(rule: Rule): Rule = if (rule.id.isEmpty()) call("POST", "/api/rules", body = rule.toBody()) { it.toRule() } else call("PUT", "/api/rules/${segment(rule.id)}", body = rule.toBody()) { it.toRule() }

suspend fun Api.turnRule(id: String, on: Boolean): RuleHome = call("PATCH", "/api/rules/${segment(id)}", body = JSONObject().put("on", on)) { it.toRuleHome() }

suspend fun Api.deleteRule(id: String) = call("DELETE", "/api/rules/${segment(id)}") {}

suspend fun Api.tryRule(rule: Rule): Trial = call("POST", "/api/rules/try", body = rule.toBody()) { body ->
    Trial(
        body.optBoolean("met"), body.objects("checks").map { TrialCheck(it.text("text").orEmpty(), if (it.isNull("met")) null else it.optBoolean("met"), it.text("note").orEmpty()) }, body.optInt("seconds"),
        body.optJSONArray("plan").orEmpty().let { list -> (0 until list.length()).map(list::getString) }, body.optBoolean("ask"),
    )
}

suspend fun Api.saveQuiet(value: Quiet): Quiet = call("PUT", "/api/rules/quiet", body = JSONObject().put("on", value.on).put("from", value.from).put("to", value.to)) { it.toQuiet() }

/** [answer] 为 go（执行）、skip（不用）或 seen（已经去脚本里确认）。 */
suspend fun Api.answerRun(id: String, answer: String): RuleRun = call("POST", "/api/rules/runs/${segment(id)}/$answer") { it.toRun() }

suspend fun Api.ruleRun(id: String): RuleRun = call("GET", "/api/rules/runs/${segment(id)}") { it.toRun() }
