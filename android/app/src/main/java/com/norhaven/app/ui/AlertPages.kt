package com.norhaven.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.norhaven.app.AlertModel
import com.norhaven.app.AppModel
import com.norhaven.app.data.AlertKind
import com.norhaven.app.data.AlertRule
import com.norhaven.app.data.Firing
import com.norhaven.app.data.Node
import com.norhaven.app.data.NodeAlerts
import com.norhaven.app.data.NoticeLevel
import com.norhaven.app.data.spanText
import com.norhaven.app.data.spaced
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.launch

private val AlertKind.icon: ImageVector
    get() = when (this) {
        AlertKind.OFFLINE -> Glyph.Server
        AlertKind.DISK -> Glyph.Database
        AlertKind.TRAFFIC -> Glyph.Chart
        AlertKind.RAM -> Glyph.Layers
        AlertKind.CPU -> Glyph.Tune
    }

/** 告警规则：全部节点共用的，或某个节点单独的。 */
@Composable
fun AlertsPage(model: AppModel, onBack: () -> Unit) {
    val alerts = model.alerts
    val service = alerts.service
    val node = alerts.node
    val setup = alerts.of(service)
    var editing by rememberSaveable { mutableStateOf<AlertKind?>(null) }
    val work = rememberCoroutineScope()
    LaunchedEffect(service) { alerts.load(service) }
    PageFrame("告警规则", onBack) {
        if (setup == null) {
            item { alerts.error?.let { EmptyState("读取失败", it, "重试") { work.launch { alerts.load(service) } } } ?: Loading() }
            return@PageFrame
        }
        val firing = model.hub.alerts.filter { it.service == service && (node == null || it.node == node.id) }
        if (firing.isNotEmpty()) block(14.dp) {
            Group("正在告警") {
                firing.forEachIndexed { index, one ->
                    if (index > 0) Divider(14.dp)
                    FiringRow(model, one, inside = node != null)
                }
            }
        }
        block(if (firing.isEmpty()) 14.dp else 20.dp) {
            val own = node?.let { setup.of(it.id).rules }.orEmpty()
            val rules = if (node == null) setup.rules else setup.rulesOf(node.id)
            Group(if (node == null) "什么时候提醒" else node.name, if (node == null) "节点页里可以给某一台单独设置。" else "没有单独设置的跟着其他节点一起变。") {
                AlertKind.entries.forEachIndexed { index, kind ->
                    if (index > 0) Divider()
                    val rule = rules[kind] ?: return@forEachIndexed
                    SettingRow(
                        kind.label, kind.icon, value = AlertModel.ruleText(kind, rule), valueColor = if (rule.on) palette.text2 else palette.text3,
                        note = if (kind in own) "单独设置" else null, noteColor = palette.control, go = Go.NEXT,
                    ) { editing = kind }
                }
            }
        }
        if (node == null) block { Group { SwitchRow("恢复后也通知", setup.recover, Glyph.Check) { on -> work.launch { alerts.recover(service, on)?.let(model::show) } } } }
        else if (setup.of(node.id).rules.isNotEmpty()) block { Group { SettingRow("和其他节点一样", Glyph.Sync, note = "去掉这台单独的设置") { work.launch { alerts.reset(service, node)?.let(model::show) } } } }
    }
    val kind = editing
    val rule = kind?.let { if (node == null) setup?.rules?.get(it) else setup?.rulesOf(node.id)?.get(it) }
    if (kind != null && rule != null) RuleSheet(kind, rule, node, { editing = null }) { alerts.change(service, node, kind, it) }
}

@Composable
private fun FiringRow(model: AppModel, one: Firing, inside: Boolean) {
    val node = model.hub.nodes.firstOrNull { it.serviceId == one.service && it.id == one.node }
    val last = spanText(Duration.ofSeconds(one.seconds))
    SettingRow(
        if (inside) one.kind.label else one.name, note = if (one.value == null) "离线 $last" else "${if (inside) "" else "${one.kind.label}，"}已持续 $last",
        value = one.value?.let { "$it%" }, valueColor = palette.danger, leading = if (node != null && !inside) ({ NodeTile(node, 30.dp) }) else null, go = if (node != null && !inside) Go.NEXT else null,
        onClick = if (node == null || inside) null else ({
            model.settings = null
            model.hub.openNode = node
        }),
    )
}

@Composable
private fun RuleSheet(kind: AlertKind, rule: AlertRule, node: Node?, onDismiss: () -> Unit, onSave: suspend (AlertRule) -> String?) = FormSheet(kind.label, onDismiss) { busy ->
    var on by rememberSaveable { mutableStateOf(rule.on) }
    var limit by rememberSaveable { mutableStateOf("${rule.limit}") }
    var seconds by rememberSaveable { mutableStateOf("${rule.seconds}") }
    Form(node?.let { spaced("只影响", it.name) + "。" }) { SwitchRow("提醒", on) { on = it } }
    if (on) {
        if (kind != AlertKind.OFFLINE) FieldGroup("超过多少") { Segments(listOf(80, 85, 90, 95).map { "$it" to "$it%" }, limit) { limit = it } }
        // 流量和硬盘变化慢，不需要等。
        if (kind != AlertKind.DISK && kind != AlertKind.TRAFFIC) FieldGroup("持续多久") {
            Segments(listOf(0 to "马上", (if (kind == AlertKind.OFFLINE) 120 to "2 分钟" else null), 300 to "5 分钟", 600 to "10 分钟", 1800 to "30 分钟").mapNotNull { one -> one?.let { "${it.first}" to it.second } }, seconds) { seconds = it }
        }
    }
    SubmitButton("保存", busy = busy, onDone = onDismiss) { onSave(AlertRule(on, limit.toInt(), seconds.toInt())) }
}

private val hour = DateTimeFormatter.ofPattern("HH:mm")

/** “到 08:00”“到明天 08:00”。 */
private fun pausedText(paused: Long): String {
    if (paused < 0) return "到恢复为止"
    val until = Instant.ofEpochSecond(paused).atZone(ZoneId.systemDefault())
    return if (until.toLocalDate() == LocalDate.now()) "到 ${until.format(hour)}" else "到明天 ${until.format(hour)}"
}

private fun NodeAlerts.pausedNow() = paused < 0 || paused > Instant.now().epochSecond

/** 节点页里的告警：单独的规则、暂停和提醒方式。 */
@Composable
fun NodeAlertGroup(model: AppModel, node: Node) {
    val alerts = model.alerts
    val work = rememberCoroutineScope()
    var choosing by rememberSaveable(node.key) { mutableStateOf("") }
    LaunchedEffect(node.key) { alerts.load(node.serviceId) }
    val setup = alerts.of(node.serviceId)
    val own = setup?.of(node.id)
    val firing = model.hub.alerts.filter { it.service == node.serviceId && it.node == node.id }
    run {
        Group("告警") {
            firing.filter { it.value != null }.forEach {
                FiringRow(model, it, inside = true)
                Divider(14.dp)
            }
            SettingRow("规则", Glyph.Alert, value = own?.let { if (it.rules.isEmpty()) "和其他节点一样" else "单独设置 ${it.rules.size} 项" }, go = Go.NEXT) { alerts.open(node.serviceId, node) }
            Divider()
            val paused = own?.pausedNow() == true
            SettingRow("暂停提醒", Glyph.BellOff, value = own?.let { if (paused) pausedText(it.paused) else "没有暂停" }, valueColor = if (paused) palette.warning else palette.text2, go = Go.NEXT) { choosing = "pause" }
            Divider()
            val usual = model.hub.source("svc-${node.serviceId}")?.level
            SettingRow("提醒方式", Glyph.Bell, value = own?.let { if (it.level.isEmpty()) usual?.label else NoticeLevel.of(it.level).label }, go = Go.NEXT) { choosing = "level" }
        }
    }
    fun act(run: suspend () -> String?) {
        choosing = ""
        work.launch { run()?.let(model::show) }
    }
    if (choosing == "pause" && own != null) {
        val paused = own.pausedNow()
        val options = listOfNotNull(
            Choice("3600", "1 小时", null), Choice("28800", "8 小时", null), Choice("morning", "到明天早上 8 点", null),
            if (firing.isNotEmpty()) Choice("-1", "这次恢复前", "恢复后自动继续提醒") else null,
        )
        ChoiceSheet("暂停提醒", if (paused) "现在就恢复提醒" else null, options, "", { choosing = "" }) { picked ->
            act {
                alerts.pause(node, if (picked == "morning") AlertModel.untilMorning() else picked?.toLong() ?: 0).also { if (it == null) model.show(if (picked == null) "已恢复提醒" else spaced("已暂停提醒", node.name)) }
            }
        }
    }
    if (choosing == "level" && own != null) {
        ChoiceSheet("提醒方式", "和其他节点一样", NoticeLevel.entries.map { Choice(it.value, it.label, it.note) }, own.level.ifEmpty { null }, { choosing = "" }) { picked -> act { alerts.level(node, picked.orEmpty()) } }
    }
}
