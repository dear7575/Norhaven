package com.norhaven.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.norhaven.app.AppModel
import com.norhaven.app.HubModel
import com.norhaven.app.SettingsPage
import com.norhaven.app.data.About
import com.norhaven.app.data.Notice
import com.norhaven.app.data.NoticeLevel
import com.norhaven.app.data.NoticeSource
import com.norhaven.app.data.dayLabel
import com.norhaven.app.data.fullTime
import com.norhaven.app.data.layout

@Composable
fun NoticeScreen(model: AppModel, list: LazyListState, top: Dp) {
    val hub = model.hub
    val state = hub.notices
    val days = remember(state.items) { state.items.groupBy { dayLabel(it.at) } }
    OnListEnd(list, state.round) { hub.moreNotices() }
    PullList(model, list, top) {
        if (state.error != null) item { EmptyState("没能读取通知", state.error, "重试") { hub.loadNotices(reset = state.items.isEmpty()) } }
        days.entries.forEachIndexed { index, (day, notices) ->
            item(key = day) { SectionBar(day, top = if (index == 0) 10.dp else 18.dp) }
            cardItems(notices, { it.id }) { NoticeRow(model, it) }
        }
        when {
            state.items.isEmpty() && state.loading -> item(key = "first") { Loading() }
            state.loading || state.hasMore -> tail(state.tailError, hub::retryNotices)
            state.items.isEmpty() && state.error == null -> item {
                when {
                    hub.keyword.isNotBlank() -> EmptyState("没有找到相关通知", "换个关键词试试。")
                    hub.filter.unread -> EmptyState("没有未读通知")
                    hub.filter.alert -> EmptyState("没有告警")
                    else -> EmptyState("还没有通知", "脚本和其他软件可以像发给 TG 机器人一样，把通知发到这里。", "添加脚本") { model.openSettings(SettingsPage.ADD) }
                }
            }
        }
    }
}

/** 固定在顶栏下方的筛选。 */
@Composable
fun NoticeFilters(hub: HubModel) {
    val filter = hub.filter
    val sources = hub.sources.orEmpty()
    FilterBar(
        if (hub.unread > 0) "${hub.unread} 条未读" else "没有未读",
        listOf(
            FilterGroup("类型", listOf(FilterOption("", "全部"), FilterOption("alert", "告警")), if (filter.alert) "alert" else "") { hub.choose(hub.filter.copy(alert = it.isNotEmpty())) },
            FilterGroup("来源", listOf(FilterOption("", "全部来源")) + sources.map { FilterOption(it.id, it.name) }, filter.sourceId.orEmpty()) { hub.choose(hub.filter.copy(sourceId = it.ifEmpty { null })) },
        ),
        if (sources.isEmpty()) "全部" else "全部来源",
        quick = QuickFilter("未读", null, filter.unread) { hub.choose(filter.copy(unread = it)) },
    )
}

/** 一条通知的全文；脚本带了按钮时可以直接处理。 */
@Composable
fun NoticeSheet(model: AppModel, notice: Notice, onDismiss: () -> Unit) = Sheet("通知", onDismiss) {
    val layout = remember(notice) { notice.page?.layout(root = false, inside = true) }
    Card(radius = 16.dp, padding = PaddingValues(16.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            NoticeTile(model, notice)
            Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
                Label(notice.title, Type.row, color = if (notice.alert) palette.danger else palette.text, lines = 4)
                Label("${notice.source} · ${fullTime(notice.at)}", Type.facts.digits, color = palette.text3)
            }
        }
        if (layout == null && notice.body.isNotBlank()) SelectionContainer(Modifier.padding(top = 14.dp)) {
            Text(notice.body, Modifier.fillMaxWidth().heightIn(max = 380.dp).verticalScroll(rememberScrollState()), palette.text, style = Type.body)
        }
    }
    if (layout != null) {
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) { NoticeContent(model, layout) }
        NoticeActions(model, layout) { button ->
            onDismiss()
            model.menu.open(notice, button)
        }
    }
    notice.about?.let(model::opener)?.let { open ->
        AppButton(when (notice.about.type) {
            About.NODE -> if (notice.about.incident != null) "看经过" else "看节点"
            About.SITE -> "看网址"
            About.SCRIPT -> "打开菜单"
            About.RULE -> "去看看"
            else -> if ('/' in notice.about.id) "看容器" else "看机器"
        }, Modifier.fillMaxWidth(), ButtonKind.SOLID) {
            onDismiss()
            open()
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        AppButton("复制内容", Modifier.weight(1f), ButtonKind.SUBTLE, Glyph.Copy, feel = Feel.DONE) {
            model.copy(listOf(notice.title, notice.body).filter { it.isNotBlank() }.joinToString("\n"), "已复制")
        }
        AppButton("删除", Modifier.weight(1f), ButtonKind.DANGER, Glyph.Trash, feel = Feel.HEAVY) {
            onDismiss()
            model.hub.remove(notice)
        }
    }
}

/** 选择某个来源的提醒方式。 */
@Composable
fun LevelSheet(model: AppModel, source: NoticeSource, onDismiss: () -> Unit) = Sheet("提醒方式", onDismiss) {
    Label(source.name, Type.facts, Modifier.fillMaxWidth(), palette.text3, align = TextAlign.Center)
    Card(radius = 16.dp) {
        NoticeLevel.entries.forEachIndexed { index, level ->
            if (index > 0) Divider(47.dp)
            ChoiceRow(level.label, level.note, levelIcon(level), level == source.level) {
                if (level != source.level) model.hub.setLevel(source, level)
                onDismiss()
            }
        }
    }
    Card(radius = 16.dp) {
        SwitchRow("夜间静音", source.nightMute, Glyph.Moon, "晚上 11 点到早上 8 点不响，告警除外", source.level == NoticeLevel.RING) { model.hub.change(source.copy(nightMute = it)) }
        Divider()
        SwitchRow("同时转发到 TG", source.telegram, Glyph.Send) { model.hub.change(source.copy(telegram = it)) }
    }
}

fun levelIcon(level: NoticeLevel) = when (level) {
    NoticeLevel.RING -> Glyph.Bell
    NoticeLevel.SILENT -> Glyph.Moon
    NoticeLevel.LIST -> Glyph.Layers
}
