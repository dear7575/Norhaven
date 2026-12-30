package com.norhaven.app.data

import org.json.JSONObject

/** 可以设置告警的一项；[metric] 是服务器上的名称。 */
enum class AlertKind(val metric: String, val label: String) {
    OFFLINE("offline", "离线"), DISK("disk", "硬盘"), TRAFFIC("traffic", "本月流量"), RAM("ram", "内存"), CPU("cpu", "CPU"),
    ;

    companion object {
        fun of(metric: String?) = entries.firstOrNull { it.metric == metric }
    }
}

/** 一条规则：超过 [limit]% 并持续 [seconds] 秒才提醒；离线没有百分比。 */
data class AlertRule(val on: Boolean, val limit: Int, val seconds: Int)

/** 正在发生的一条告警，[seconds] 是已经持续了多久；离线时没有 [value]。 */
data class Firing(val service: String, val node: String, val name: String, val kind: AlertKind, val value: Int?, val seconds: Long) {
    val title get() = if (value == null) "$name 离线" else "$name ${kind.label} $value%"
}

/** 一个节点单独的设置：[rules] 只有和模块不同的，[level] 为空时跟随模块；[paused] 为 0 没有暂停，-1 是到恢复为止，其余是到什么时候。 */
data class NodeAlerts(val rules: Map<AlertKind, AlertRule> = emptyMap(), val level: String = "", val paused: Long = 0)

/** 一个 Komari 的告警设置。 */
data class AlertSetup(val rules: Map<AlertKind, AlertRule>, val recover: Boolean, val nodes: Map<String, NodeAlerts>) {
    fun of(node: String) = nodes[node] ?: NodeAlerts()

    /** 这个节点实际用的规则。 */
    fun rulesOf(node: String) = rules + of(node).rules
}

private fun JSONObject.toRules(): Map<AlertKind, AlertRule> = keys().asSequence().mapNotNull { name ->
    AlertKind.of(name)?.let { kind -> getJSONObject(name).let { kind to AlertRule(it.optBoolean("on"), it.optInt("limit"), it.optInt("seconds")) } }
}.toMap()

private fun Map<AlertKind, AlertRule>.toBody() = JSONObject().also { body -> forEach { (kind, rule) -> body.put(kind.metric, JSONObject().put("on", rule.on).put("limit", rule.limit).put("seconds", rule.seconds)) } }

private fun JSONObject.toAlertSetup() = AlertSetup(
    getJSONObject("rules").toRules(), optBoolean("recover", true),
    objects("nodes").associate { it.getString("node") to NodeAlerts(it.optJSONObject("rules")?.toRules().orEmpty(), it.text("level").orEmpty(), it.optLong("paused")) },
)

internal fun JSONObject.toFiring() = AlertKind.of(text("metric"))?.let { Firing(getString("service"), getString("node"), text("name").orEmpty(), it, if (isNull("value")) null else optInt("value"), optLong("seconds")) }

private fun base(service: String) = "/api/hub/services/${segment(service)}"

suspend fun Api.alerts(service: String): AlertSetup = call("GET", "${base(service)}/alerts") { it.toAlertSetup() }

suspend fun Api.saveAlerts(service: String, rules: Map<AlertKind, AlertRule>, recover: Boolean): AlertSetup =
    call("PUT", "${base(service)}/alerts", body = JSONObject().put("rules", rules.toBody()).put("recover", recover)) { it.toAlertSetup() }

suspend fun Api.saveNodeAlerts(service: String, node: String, value: NodeAlerts): AlertSetup =
    call("PUT", "${base(service)}/nodes/${segment(node)}/alerts", body = JSONObject().put("rules", value.rules.toBody()).put("level", value.level)) { it.toAlertSetup() }

/** 暂停提醒 [seconds] 秒；0 为恢复提醒，-1 为到这次恢复前。 */
suspend fun Api.pauseNode(service: String, node: String, seconds: Long): AlertSetup =
    call("POST", "${base(service)}/nodes/${segment(node)}/pause", body = JSONObject().put("seconds", seconds)) { it.toAlertSetup() }
