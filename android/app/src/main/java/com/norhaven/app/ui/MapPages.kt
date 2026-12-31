package com.norhaven.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.norhaven.app.AppModel
import com.norhaven.app.HubModel
import com.norhaven.app.Module
import com.norhaven.app.data.Node
import com.norhaven.app.data.NodeHistory
import com.norhaven.app.data.Places
import com.norhaven.app.data.spanText
import com.norhaven.app.data.speedText
import java.time.Duration
import java.time.Instant
import kotlin.math.roundToInt

/** 节点地图：各个节点在哪，从我这里过去有多慢。 */
@Composable
fun MapScreen(model: AppModel, list: LazyListState, top: Dp) {
    val hub = model.hub
    val services = hub.komari
    val nodes = hub.nodes
    val line = model.mapLine
    var picked by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { model.links.load() }
    PullList(model, list, top) {
        when {
            services == null -> item { hub.servicesError?.let { EmptyState("没能读取节点", it, "重试", hub::loadServices) } ?: Loading() }
            services.isEmpty() -> item { EmptyState("还没有接入 Komari", "接入后可以在地图上看每台服务器。", "去添加") { model.editService(HubModel.NEW, Module.KOMARI) } }
            nodes.isEmpty() -> item { EmptyState("Komari 里还没有节点") }
            else -> {
                val points = mapPoints(nodes, line)
                item(key = "summary") {
                    Headline(if (points.isEmpty()) "还不知道节点在哪" else "${regionsOf(nodes)} 个地区") {
                        val down = nodes.count { !it.online }
                        val known = nodes.filter { it.online }.mapNotNull { latencyOf(it, line) }
                        FactLine(*listOfNotNull(if (down > 0) "$down 个离线" to palette.danger else "全部在线" to palette.text3, if (known.isEmpty()) null else "平均 ${known.average().roundToInt()} ms" to palette.text3).toTypedArray())
                    }
                }
                item(key = "map") {
                    InCard {
                        Column(Modifier.padding(top = 20.dp, bottom = 12.dp), Arrangement.spacedBy(10.dp), Alignment.CenterHorizontally) {
                            WorldMap(points, Places.home(model.mapHome), picked = picked) { picked = it }
                            Legend(points.map { it.speed }.toSet())
                        }
                    }
                }
                val lines = nodes.flatMap { node -> node.pings.map { it.name } }.distinct()
                item(key = "lines") {
                    FilterBar("全部节点", listOf(FilterGroup("线路", listOf(FilterOption("", "平均延迟")) + lines.takeIf { it.size > 1 || line.isNotEmpty() }.orEmpty().map { FilterOption(it, it) }, line) { model.showLine(it) }), "平均延迟")
                }
                cardItems(nodes.sortedBy { it.online }, { it.key }, 36.dp) { node -> PlaceRow(node, line) { picked = node.key } }
                item(key = "home") {
                    Box(Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp)) {
                        val lost = nodes.size - points.size
                        Group(note = if (lost > 0) "有 $lost 台不知道在哪，在 Komari 里填上地区后才会出现在图上。" else null) {
                            ChooseRow("我在哪", Places.homes.map { it.name to it.name }, Places.home(model.mapHome).name, Glyph.Globe) { model.moveHome(it) }
                        }
                    }
                }
            }
        }
    }
    picked?.let { key -> nodes.firstOrNull { it.key == key } }?.let { node -> PlaceSheet(model, node, line) { picked = null } }
}

/** 有几个国家或地区；没有写的不算。 */
fun regionsOf(nodes: List<Node>) = nodes.mapNotNull { Places.country(it.region)?.name }.distinct().size

@Composable
private fun Legend(used: Set<Speed>) = Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
    Speed.entries.filter { it != Speed.UNKNOWN || it in used }.forEach { speed ->
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(12.dp).height(3.dp).clip(RoundedCornerShape(2.dp)).background(speedColor(speed)))
            Label(speed.label, Type.pill, color = palette.text3)
        }
    }
}

@Composable
private fun PlaceRow(node: Node, line: String, onClick: () -> Unit) = Row(Modifier.fillMaxWidth().tap(role = null, onClick = onClick).padding(horizontal = 14.dp, vertical = 11.dp), Arrangement.spacedBy(13.dp), Alignment.CenterVertically) {
    Dot(speedColor(speedOf(node, line)))
    Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
        Label(node.name, Type.row, color = if (node.online) palette.text else palette.danger)
        val away = node.lastSeen?.let { "离线 ${spanText(Duration.between(it, Instant.now()))}" } ?: "离线"
        Label(listOfNotNull(Places.country(node.region)?.name, if (node.online) "↓ ${speedText((node.netIn ?: 0).toDouble())}" else away).joinToString("，"), Type.facts.digits, color = palette.text3)
    }
    Label(if (!node.online) "离线" else latencyOf(node, line)?.let { "$it ms" } ?: "—", Type.value.digits, color = if (node.online) palette.text2 else palette.danger)
    Glyph(Glyph.Forward, 16.dp, tint = palette.faint)
}

/** 点一台机器：现在的延迟、近 24 小时的变化，和上面跑着什么。 */
@Composable
private fun PlaceSheet(model: AppModel, node: Node, line: String, onDismiss: () -> Unit) = Sheet(node.name, onDismiss) {
    val load = rememberLoad(node.key) { model.hub.history(node, 24) }
    val now = node.pings.firstOrNull { it.name == line }
    Card(radius = 16.dp) {
        if (node.online) Figures(
            Figure(latencyOf(node, line)?.toString() ?: "—", line.ifEmpty { "平均延迟" }, if (latencyOf(node, line) == null) "" else "ms"),
            Figure((if (now != null) now.loss else node.loss)?.roundToInt()?.toString() ?: "—", "丢包", "%"),
            Figure(node.cpu?.roundToInt()?.toString() ?: "—", "处理器", "%"),
        ) else SettingRow("离线", Glyph.Alert, note = lastSeen(node), tint = palette.danger)
    }
    val hours = load.data?.let { hoursOf(it, line) }
    if (load.data == null || hours?.any { it != null } == true || load.error != null) Group("近 24 小时延迟", padding = PaddingValues(14.dp)) {
        when {
            hours != null -> HourBars(hours)
            load.error != null -> Label(load.error.orEmpty(), Type.facts, color = palette.danger, lines = 3)
            else -> Box(Modifier.fillMaxWidth().height(96.dp), Alignment.Center) { Loading() }
        }
    }
    val own = model.links.all?.of(node.key).orEmpty()
    val sites = own.filter { it.kind == "site" || it.kind == "watch" }
    val renew = own.firstOrNull { it.kind == "renew" }
    if (sites.isNotEmpty() || renew != null) Card(radius = 16.dp) {
        if (sites.isNotEmpty()) SettingRow("跑在上面的站点", Glyph.Globe, value = "${sites.size} 个", go = Go.NEXT) {
            onDismiss()
            if (sites.size == 1) model.links.open(sites[0]) else model.hub.openNode = node
        }
        if (sites.isNotEmpty() && renew != null) Divider()
        if (renew != null) SettingRow("续费", Glyph.Calendar, value = renew.value.ifEmpty { renew.note }, valueColor = if (renew.state == "ok") palette.text2 else palette.warning, go = Go.NEXT) {
            onDismiss()
            model.links.open(renew)
        }
    }
    AppButton("看节点", Modifier.fillMaxWidth(), ButtonKind.SOLID) {
        onDismiss()
        model.hub.openNode = node
    }
}

/** 按小时平均；没有数据的那小时为空。 */
internal fun hoursOf(history: NodeHistory, line: String): List<Double?> {
    val points = if (line.isEmpty()) history.ping else history.pings.firstOrNull { it.name == line }?.points.orEmpty()
    val step = (Duration.between(history.start, history.end).toMillis() / HOURS).coerceAtLeast(1)
    val groups = points.groupBy { (at, _) -> (Duration.between(history.start, at).toMillis() / step).toInt().coerceIn(0, HOURS - 1) }
    return List(HOURS) { hour -> groups[hour]?.map { it.second }?.average() }
}

@Composable
private fun HourBars(hours: List<Double?>) = Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    val known = hours.filterNotNull()
    val summary = "平均 ${known.average().roundToInt()} ms，最高 ${known.max().roundToInt()} ms"
    Label(summary, Type.facts.digits, color = palette.text3)
    Row(Modifier.fillMaxWidth().height(64.dp).semantics { contentDescription = summary }, Arrangement.spacedBy(3.dp), Alignment.Bottom) {
        hours.forEach { value ->
            Box(Modifier.weight(1f).fillMaxHeight(if (value == null) 0.03f else (value / known.max()).toFloat().coerceIn(0.04f, 1f)).clip(RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp)).background(if (value == null) palette.track else palette.switchOn))
        }
    }
}

private const val HOURS = 24
