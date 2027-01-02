package com.norhaven.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.norhaven.app.AppModel
import com.norhaven.app.data.Affected
import com.norhaven.app.data.Incident
import com.norhaven.app.data.incident
import com.norhaven.app.data.spaced
import com.norhaven.app.data.spanText
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val clock = DateTimeFormatter.ofPattern("HH:mm")

private fun Instant.clock() = atZone(ZoneId.systemDefault()).format(clock)

private val KINDS = listOf(Triple("site", "个网址", "打不开"), Triple("script", "个脚本", "没有连上"), Triple("docker", "台机器的容器", "连不上"))

/** 机器和节点常常同名，写明是上面的容器。 */
internal val Affected.title get() = if (kind == "docker") "$name 的容器" else name

private fun verb(item: Affected) = KINDS.firstOrNull { it.first == item.kind }?.third ?: "出了问题"

/** “3 个网址、1 个脚本”。 */
internal fun countText(items: List<Affected>) = KINDS.mapNotNull { (kind, unit, _) -> items.count { it.kind == kind }.takeIf { it > 0 }?.let { "$it $unit" } }.joinToString("、")

/** 一次离线的经过：受影响的有哪些、什么时候通知的、恢复了没有。 */
@Composable
fun IncidentPage(model: AppModel, id: Long, onBack: () -> Unit) {
    val work = rememberCoroutineScope()
    val load = rememberLoad(id) { model.api()?.incident(id) }
    LaunchedEffect(id) {
        while (true) {
            delay(20_000)
            load.again()
        }
    }
    val name = load.data?.name.orEmpty()
    PageFrame(if (name.isEmpty()) "离线" else "$name 离线", onBack) {
        loaded(load) { found ->
            val one = found ?: return@loaded
            block(14.dp) { StateCard(one) }
            val node = model.hub.nodes.firstOrNull { it.key == "${one.service}/${one.node}" }
            if (node != null) block(12.dp) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    AppButton("看节点", Modifier.weight(1f), ButtonKind.SOLID, Glyph.Server) {
                        model.hub.openNode = node
                        model.hub.openIncident = null
                    }
                    if (one.ended == null) AppButton("1 小时别提醒", Modifier.weight(1f), ButtonKind.PLAIN, Glyph.BellOff) { work.launch { model.show(model.alerts.pause(node, 3600) ?: "1 小时内不再提醒") } }
                }
            }
            if (one.items.isNotEmpty()) block {
                Group("受影响的") {
                    one.items.forEachIndexed { index, item ->
                        if (index > 0) Divider(60.dp)
                        AffectedRow(model, item)
                    }
                }
            }
            block { Group("经过") { Timeline(moments(one)) } }
        }
    }
}

@Composable
private fun StateCard(one: Incident) = Card(padding = PaddingValues(14.dp)) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        val over = one.ended != null
        IconTile(Glyph.Server, if (over) Hue.GREEN else Hue.RED, 50.dp, if (over) palette.good else palette.danger)
        Column(Modifier.weight(1f), Arrangement.spacedBy(3.dp)) {
            Label("${if (over) "离线了" else "离线"} ${spanText(Duration.ofSeconds(one.seconds))}", Type.row.copy(fontSize = 17.sp).digits, color = if (over) palette.text else palette.danger)
            Label("最后在线 ${one.started.clock()}${one.ended?.let { "，${it.clock()} 恢复" }.orEmpty()}", Type.facts.digits, color = palette.text3)
            if (one.items.isNotEmpty()) Label("影响 ${countText(one.items)}", Type.facts, color = palette.text3)
        }
    }
}

@Composable
private fun AffectedRow(model: AppModel, item: Affected) {
    val (icon, hue) = when (item.kind) {
        "script" -> model.hub.source(item.about?.id)?.face ?: (Glyph.Code to Hue.GRAY)
        "docker" -> model.hub.source("svc-${item.about?.service}")?.look.or(Glyph.Box to Hue.TEAL)
        else -> model.hub.source("svc-${item.about?.service}")?.look.or(Glyph.Globe to Hue.PURPLE)
    }
    val note = if (item.ended != null) "已恢复，断了 ${spanText(Duration.between(item.started, item.ended))}" else "${verb(item)} ${spanText(Duration.between(item.started, Instant.now()))}"
    val open = item.about?.let { about -> model.opener(about) }
    CardRow(item.title, note, { IconTile(icon, hue, 34.dp, if (item.ended != null) palette.good else palette.danger) }, onClick = open) { if (open != null) Glyph(Glyph.Forward, 16.dp, tint = palette.faint) }
}

private fun moments(one: Incident): List<Moment> {
    val (before, after) = one.items.partition { it.started <= one.told }
    fun told(items: List<Affected>, note: String) = items.groupBy { it.started.clock() to it.kind }.map { (_, group) ->
        val first = group.first()
        first.started to Moment(if (note.isEmpty()) Mark.BAD else Mark.PLAIN, if (group.size == 1) spaced(first.title, verb(first)) else "${countText(group)}${verb(first)}", note.ifEmpty { "先等节点的结果，没有单独提醒" }, first.started.clock())
    }
    val back = one.items.filter { it.ended != null }.groupBy { it.ended!!.clock() }.map { (_, group) -> group.first().ended!! to Moment(Mark.GOOD, if (group.size == 1) spaced(group[0].title, "恢复") else "${countText(group)}恢复", "", group.first().ended!!.clock()) }
    val middle = told(before, "") + told(after, "并进来，没有再响") + (one.told to Moment(Mark.BAD, "确认离线", "通知了你 1 次", one.told.clock())) + back + listOfNotNull(one.ended?.let { it to Moment(Mark.GOOD, "${one.name} 恢复在线", "", it.clock()) })
    return listOf(Moment(Mark.PLAIN, "最后一次上报", "", one.started.clock())) + middle.sortedBy { it.first }.map { it.second } +
        listOfNotNull(if (one.ended == null) Moment(Mark.OPEN, "还没恢复", "恢复后只再通知 1 次", "现在") else null)
}
