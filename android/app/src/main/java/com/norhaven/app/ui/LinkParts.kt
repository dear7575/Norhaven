package com.norhaven.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.norhaven.app.AppModel
import com.norhaven.app.data.LinkItem
import com.norhaven.app.data.Links
import com.norhaven.app.data.Node
import com.norhaven.app.data.spaced
import kotlinx.coroutines.launch

private val LINK_KINDS = listOf("renew" to "续费", "site" to "站点", "watch" to "监测的网址", "docker" to "容器", "script" to "脚本")

private fun linkIcon(item: LinkItem) = when (item.kind) {
    "renew" -> Glyph.Pay
    "site" -> Glyph.Globe
    "watch" -> Glyph.Pulse
    "docker" -> Glyph.Box
    else -> Glyph.Code
}

@Composable
private fun stateColor(state: String): Color = when (state) {
    "bad" -> palette.danger
    "warn" -> palette.warning
    else -> palette.text2
}

/** 节点页里：它的续费、上面的站点和脚本。没有能关联的内容时不显示。 */
@Composable
fun NodeLinkGroup(model: AppModel, node: Node, onEdit: () -> Unit) {
    val links = model.links
    LaunchedEffect(node.key) { links.load() }
    val all = links.all ?: return
    if (all.items.isEmpty()) return
    val own = all.of(node.key)
    // 没有内容时连间距也不留，所以间距写在这里。
    Box(Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp)) { Group("关联", if (own.isEmpty()) "关联后，在这里能看到它什么时候续费、上面有哪些站点。" else null) {
        own.forEach { item ->
            SettingRow(item.name, linkIcon(item), note = item.note.ifEmpty { null }, value = item.value.ifEmpty { null }, valueColor = stateColor(item.state), go = Go.NEXT) { links.open(item) }
            Divider()
        }
        val waiting = all.items.count { it.suggested == node.key }
        SettingRow(if (own.isEmpty()) "添加关联" else "调整关联", Glyph.Link, value = if (waiting > 0) "找到 $waiting 个可能的" else null, valueColor = palette.control, go = Go.NEXT, onClick = onEdit)
    } }
}

/** 选择哪些内容和这个节点有关；猜到的先勾上，由用户确认。 */
@Composable
fun LinkSheet(model: AppModel, all: Links, node: Node, onDismiss: () -> Unit) = FormSheet("${node.name} 的关联", onDismiss) { busy ->
    val work = rememberCoroutineScope()
    // 说明反向代理装在哪台后，下面的站点会跟着变，重新勾选。
    var chosen by rememberSaveable(all) { mutableStateOf(all.items.filter { it.node == node.key || it.suggested == node.key }.map { it.id }.toSet()) }
    val names = model.hub.nodes.associate { it.key to it.name }
    val homes = all.homes.filter { home -> all.items.any { it.local && it.service == home.service } }
    if (homes.isNotEmpty()) Group(note = "有些站点转发到本机地址，要知道它装在哪台上才能对应。") {
        homes.forEachIndexed { index, home ->
            if (index > 0) Divider()
            ChooseRow(spaced(home.name, "装在哪台"), listOf("" to "不说明") + names.map { it.key to it.value }, home.node, Glyph.Globe) { picked -> work.launch { model.links.setHome(home.service, picked)?.let(model::show) } }
        }
    }
    LINK_KINDS.forEach { (kind, title) ->
        // 可能有关的在前，已经关联到别处的在后。
        val items = all.items.filter { it.kind == kind }.sortedBy { if (it.node == node.key) 0 else if (it.suggested == node.key) 1 else if (it.node.isEmpty()) 2 else 3 }
        if (items.isNotEmpty()) Group(title) {
            items.forEachIndexed { index, item ->
                if (index > 0) Divider(14.dp)
                val on = item.id in chosen
                val note = if (item.node == node.key) item.note.ifEmpty { null } else if (item.suggested == node.key) item.reason else names[item.node]?.let { spaced("现在关联的是", it) }
                SettingRow(item.name, note = note, feel = Feel.TICK, trailing = { if (on) Glyph(Glyph.Check, 17.dp, "已选择", palette.control) }) { chosen = if (on) chosen - item.id else chosen + item.id }
            }
        }
    }
    SubmitButton("保存", busy = busy, onDone = onDismiss) {
        val before = all.items.filter { it.node == node.key || it.suggested == node.key }.map { it.id }
        model.links.save(node, all.items.filter { it.id in chosen && it.node != node.key }.map { it.id }, before.filter { it !in chosen })
    }
}

/** 续费项目页里：到期后哪台服务器和多少站点会受影响。 */
@Composable
fun AffectedGroup(model: AppModel, service: String, item: String) {
    LaunchedEffect(item) { model.links.load() }
    val all = model.links.all ?: return
    val key = all.items.firstOrNull { it.kind == "renew" && it.service == service && it.target == item }?.node?.ifEmpty { null } ?: return
    val node = model.hub.nodes.firstOrNull { it.key == key } ?: return
    val sites = all.of(key).filter { it.kind == "site" }
    Box(Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp)) { Group("到期后会受影响") {
        SettingRow(node.name, note = if (node.online) "服务器" else "服务器 · 离线", leading = { NodeTile(node, 30.dp) }, go = Go.NEXT) {
            model.panel.backTo(0)
            model.hub.openNode = node
        }
        if (sites.isNotEmpty()) {
            Divider()
            SettingRow("${sites.size} 个站点", leading = { IconTile(Glyph.Globe, Hue.BLUE, 30.dp) }, note = sites.take(4).joinToString("、") { it.name } + if (sites.size > 4) " 等" else "")
        }
    } }
}
