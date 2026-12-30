package com.norhaven.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.norhaven.app.data.AlertKind
import com.norhaven.app.data.AlertRule
import com.norhaven.app.data.AlertSetup
import com.norhaven.app.data.Node
import com.norhaven.app.data.alerts
import com.norhaven.app.data.pauseNode
import com.norhaven.app.data.saveAlerts
import com.norhaven.app.data.saveNodeAlerts
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

/** 各个 Komari 的告警规则，以及每个节点的暂停和提醒方式；由服务器检查和提醒。 */
class AlertModel(private val app: AppModel) {
    private var setups by mutableStateOf<Map<String, AlertSetup>>(emptyMap())
    var error by mutableStateOf<String?>(null)
        private set

    /** 告警规则页面看的是哪个 Komari；[node] 不为空时只看这个节点。 */
    var service by mutableStateOf("")
        private set
    var node by mutableStateOf<Node?>(null)
        private set

    fun of(service: String): AlertSetup? = setups[service]

    fun open(service: String, node: Node? = null) {
        this.service = service
        this.node = node
        app.openSettings(SettingsPage.ALERTS)
    }

    suspend fun load(service: String) {
        val api = app.api() ?: return
        try {
            setups = setups + (service to api.alerts(service))
            error = null
        } catch (failure: IOException) {
            error = app.failure(failure)
        }
    }

    /** 修改一条规则；[node] 为空时对全部节点有效。 */
    suspend fun change(service: String, node: Node?, kind: AlertKind, rule: AlertRule): String? {
        val setup = setups[service] ?: return "规则还没有读到"
        if (node == null) return keep(service) { it.saveAlerts(service, setup.rules + (kind to rule), setup.recover) }
        val own = setup.of(node.id)
        // 和模块一样的不单独记，以后跟着模块变。
        val rules = if (rule == setup.rules[kind]) own.rules - kind else own.rules + (kind to rule)
        return keep(service) { it.saveNodeAlerts(service, node.id, own.copy(rules = rules)) }
    }

    suspend fun recover(service: String, on: Boolean): String? {
        val setup = setups[service] ?: return "规则还没有读到"
        return keep(service) { it.saveAlerts(service, setup.rules, on) }
    }

    /** 不再单独设置，与其他节点一样。 */
    suspend fun reset(service: String, node: Node): String? {
        val own = setups[service]?.of(node.id) ?: return "规则还没有读到"
        return keep(service) { it.saveNodeAlerts(service, node.id, own.copy(rules = emptyMap())) }
    }

    suspend fun level(node: Node, level: String): String? {
        val own = setups[node.serviceId]?.of(node.id) ?: return "规则还没有读到"
        return keep(node.serviceId) { it.saveNodeAlerts(node.serviceId, node.id, own.copy(level = level)) }
    }

    suspend fun pause(node: Node, seconds: Long): String? = keep(node.serviceId, null) { it.pauseNode(node.serviceId, node.id, seconds) }

    private suspend fun keep(service: String, done: String? = "已保存", save: suspend (com.norhaven.app.data.Api) -> AlertSetup): String? = app.action { api ->
        setups = setups + (service to save(api))
        done?.let(app::show)
        app.hub.loadServices()
    }

    fun clear() {
        setups = emptyMap()
        error = null
        node = null
    }

    companion object {
        /** 到明天早上 8 点还有多少秒；凌晨时是当天早上。 */
        fun untilMorning(now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): Long {
            val local = now.atZone(zone)
            val morning = LocalTime.of(8, 0)
            val day = if (local.toLocalTime() < LocalTime.of(5, 0)) local.toLocalDate() else local.toLocalDate().plusDays(1)
            return Duration.between(local, day.atTime(morning).atZone(zone)).seconds
        }

        /** “超过 85%，持续 10 分钟”。 */
        fun ruleText(kind: AlertKind, rule: AlertRule): String {
            if (!rule.on) return "不提醒"
            val last = if (rule.seconds >= 60) "持续 ${rule.seconds / 60} 分钟" else null
            return if (kind == AlertKind.OFFLINE) last ?: "马上提醒" else listOfNotNull("超过 ${rule.limit}%", last).joinToString("，")
        }
    }
}
