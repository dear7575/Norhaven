package com.norhaven.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.norhaven.app.AppModel
import com.norhaven.app.Hit
import com.norhaven.app.Module
import com.norhaven.app.SearchGroup
import com.norhaven.app.data.StoreKind
import com.norhaven.app.data.shortTime
import com.norhaven.app.data.placeText
import com.norhaven.app.data.spaced
import java.time.Duration
import java.time.Instant

/** 每个模块先显示几条，其余的点开再看。 */
private const val FEW = 4

/** 总览里的搜索结果，按模块分成几张卡片；[onMore] 去模块里接着搜。 */
@Composable
fun SearchResults(model: AppModel, top: Dp, onMore: (Module) -> Unit) {
    val search = model.search
    val word = search.keyword.trim()
    // 换了词就收起来，从头看。
    var opened by remember(word) { mutableStateOf(emptySet<String>()) }
    val list = rememberLazyListState()
    LaunchedEffect(word) { list.requestScrollToItem(0) }
    LazyColumn(Modifier.fillMaxSize().imePadding(), list, PaddingValues(top = top + 10.dp, bottom = dockSpace(false))) {
        items(search.groups, { it.module.key }) { group -> InCard { ResultCard(model, group, group.module.key in opened, { opened = opened + group.module.key }, onMore) } }
        val names = (model.modules.filter { it.enabled }.map { it.name } + Module.notices.name).joinToString("、")
        when {
            word.isEmpty() -> item(key = "hint") { EmptyState("搜索全部模块", names) }
            search.busy -> item(key = "busy") { Box(Modifier.fillMaxWidth().padding(14.dp), Alignment.Center) { Label("正在搜索", Type.facts, color = palette.text3) } }
            search.groups.isEmpty() -> item(key = "none") { EmptyState("没有找到", "已经搜过：$names") }
        }
    }
}

@Composable
private fun ResultCard(model: AppModel, group: SearchGroup, open: Boolean, onOpen: () -> Unit, onMore: (Module) -> Unit) {
    val hits = group.hits
    val home = group.module.key == Module.HOME
    if (home) CardHead("模块", tile = { ModuleTile(group.module, 28.dp) })
    else CardHead(group.module.name, if (group.error != null) "" else "${hits.size}${if (group.more) "+" else ""} 项", tile = { ModuleTile(group.module, 28.dp) })
    if (group.error != null) {
        Divider(14.dp)
        CardRow("没有搜到这里", group.error) { AppButton("重试", compact = true, description = spaced("重试", group.module.name)) { model.search.retry() } }
        return
    }
    hits.take(if (open) hits.size else FEW).forEach { hit ->
        Divider(14.dp)
        HitRow(model, hit)
    }
    if (!open && hits.size > FEW) {
        Divider(14.dp)
        SettingRow("再显示 ${hits.size - FEW} 项", onClick = onOpen)
    } else if (group.more) {
        Divider(14.dp)
        SettingRow("在${spaced("", group.module.name)}里看全部", go = Go.NEXT) { onMore(group.module) }
    }
}

@Composable
private fun HitRow(model: AppModel, hit: Hit) {
    when (hit) {
        is Hit.Entrance -> CardRow(hit.module.name, if (hit.module.source != null) "脚本" else "", { ModuleTile(hit.module, 34.dp) }, onClick = { model.enter(hit.module) })
        is Hit.Letter -> {
            // 过了一小时的验证码多半已经失效，不再给复制按钮。
            val fresh = hit.code.takeIf { hit.at?.isAfter(Instant.now() - Duration.ofHours(1)) == true }
            MailCardRow(model, hit.sender, hit.subject, hit.at, hit.unread, fresh) {
                if (hit.service.isMail) hit.id.toLongOrNull()?.let(model.mail::open) else model.enter(hit.service, "message/${hit.id}")
            }
        }
        is Hit.News -> hit.notice.let { notice ->
            FactRow(
                notice.title, listOf(notice.source.takeIf { it != notice.title }.orEmpty(), notice.body.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("，")).filter { it.isNotEmpty() }.joinToString(" · "),
                shortTime(notice.at), unread = notice.unread, lead = { NoticeTile(model, notice, 34.dp) }, modifier = Modifier.tap(role = null) { model.hub.open(notice) }.padding(horizontal = 14.dp, vertical = 9.dp),
            )
        }
        is Hit.Machine -> hit.node.let { node ->
            CardRow(node.name, if (node.online) listOf(node.group, node.os).filter { it.isNotEmpty() }.joinToString(" · ") else lastSeen(node), { NodeTile(node, 34.dp) }, if (node.online) palette.text else palette.danger, { model.hub.openNode = node })
        }
        is Hit.Web -> CardRow(hit.site.title, hit.site.target, { IconTile(siteIcon(hit.site.kind), Hue.PURPLE, 34.dp) }, onClick = { model.enter(hit.service, hit.site.key) })
        is Hit.Paper -> CardRow(hit.cert.title, "证书 · ${leftText(hit.cert)}", { IconTile(Glyph.Lock, Hue.PURPLE, 34.dp) }, onClick = { model.enter(hit.service, "certificates/${hit.cert.id}") })
        is Hit.Stored -> hit.item.let { item ->
            CardRow(item.title, item.kind.label.takeIf { item.kind != StoreKind.SUB } ?: if (item.isLocal) "自己的节点" else "远程订阅", { IconTile(storeIcon(item.kind), Hue.TEAL, 34.dp) }, onClick = { model.enter(hit.service, "${item.kind.one}/${item.name}") })
        }
        is Hit.Held -> DriveRow(hit.item, placeText(hit.item.parent)) {
            val place = if (hit.item.folder) hit.item.path else hit.item.parent
            model.enter(hit.service, if (place == "/") "" else "list/$place")
            if (!hit.item.folder) model.panel.drive.opened = hit.item
        }
        is Hit.Contained -> CardRow(hit.box.name, if (hit.box.trouble.isEmpty()) hit.box.hostName else troubleNote(hit.box), { BoxTile(hit.box) }, onClick = { model.enter(hit.service, "hosts/${hit.box.key}") })
        is Hit.Watched -> MonitorLine(hit.site) { model.enter(hit.service, "sites/${hit.site.id}") }
        is Hit.Bill -> RenewalRow(hit.home, hit.item) { model.enter(hit.service, "item/${hit.item.id}") }
    }
}
