package com.norhaven.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.norhaven.app.AppModel
import com.norhaven.app.HubModel
import com.norhaven.app.SettingsPage
import com.norhaven.app.data.About
import com.norhaven.app.data.Notice
import com.norhaven.app.data.NoticeLevel
import com.norhaven.app.data.NoticeSource
import com.norhaven.app.data.dayLabel
import com.norhaven.app.data.fullTime
import com.norhaven.app.data.NoticeText
import com.norhaven.app.data.Tone
import com.norhaven.app.data.copyable
import com.norhaven.app.data.layout
import com.norhaven.app.data.prettyCode
import com.norhaven.app.data.spaced
import com.norhaven.app.data.splitLinks
import com.norhaven.app.data.splitMark
import com.norhaven.app.data.toneOf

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
    val plain = notice.text
    Card(radius = 16.dp, padding = PaddingValues(16.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            NoticeTile(model, notice)
            Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
                Label(notice.headline, Type.row, color = if (notice.alert) palette.danger else palette.text, lines = 4)
                Label("${notice.source} · ${fullTime(notice.at)}", Type.facts.digits, color = palette.text3)
            }
        }
        if (layout == null && plain.simple && notice.body.isNotBlank()) LinkedText(model, notice.body, Modifier.padding(top = 14.dp).heightIn(max = 380.dp).verticalScroll(rememberScrollState()))
    }
    plain.code?.let { NoticeCode(model, it) }
    if (layout == null && !plain.simple) Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) { PlainContent(model, plain) }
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

/** 短信里的验证码，点一下就复制。 */
@Composable
private fun NoticeCode(model: AppModel, code: String) = Card(radius = 16.dp) {
    Row(
        Modifier.fillMaxWidth().tap(feel = Feel.DONE, label = "复制验证码") { model.copy(code, "已复制 $code", secret = true) }.padding(start = 16.dp, end = 12.dp, top = 11.dp, bottom = 11.dp),
        Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
    ) {
        Label("验证码", Type.body, color = palette.text3)
        Label(prettyCode(code), Type.hello.copy(fontSize = 25.sp, lineHeight = 32.sp).digits, Modifier.weight(1f), palette.accent)
        Label("复制", Type.buttonSmall, Modifier.clip(RoundedCornerShape(10.dp)).background(palette.accentSoft).padding(horizontal = 14.dp, vertical = 8.dp), palette.accent)
    }
}

/** 排好的文字通知：开头一句、各段卡片，末尾是 SIM 卡和设备。 */
@Composable
private fun PlainContent(model: AppModel, text: NoticeText) = Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
    text.lead?.let { LeadText(it) }
    text.parts.forEach { part ->
        if (part.facts.isEmpty()) Label(part.title.orEmpty(), Type.body, Modifier.padding(horizontal = 6.dp), lines = 4)
        else Group(part.title) {
            part.facts.forEachIndexed { index, fact ->
                if (index > 0) Divider(14.dp)
                if (fact.name == null) LinkedText(model, fact.text, Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) else FactLine(model, fact.name, fact.text)
            }
        }
    }
    text.foot?.let { Label(it, Type.facts, Modifier.padding(horizontal = 6.dp), palette.text3, lines = 3) }
}

/** 左边名称、右边内容；内容太长时放到下一行。网址能打开，编号和号码能单独复制。 */
@Composable
private fun FactLine(model: AppModel, name: String, text: String) {
    val (mark, words) = splitMark(text)
    val value = words.ifEmpty { text }
    val tone = if (words.isEmpty()) null else toneOf(mark)
    val color = when (tone) { Tone.BAD -> palette.danger; Tone.WARN -> palette.warning; else -> palette.text }
    val linked = splitLinks(value).any { it.second != null }
    val long = value.length > LONG_FACT || linked
    Row(Modifier.fillMaxWidth().heightIn(min = 46.dp).padding(start = 14.dp, end = if (copyable(value) && !linked) 3.dp else 14.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(vertical = 11.dp), Arrangement.spacedBy(3.dp)) {
            if (long) {
                Label(name, Type.facts, color = palette.text3)
                if (linked) LinkedText(model, value) else SelectionContainer { Text(value, color = color, style = Type.body) }
            } else Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Label(name, Type.body, color = palette.text3)
                Row(Modifier.weight(1f), Arrangement.spacedBy(6.dp, Alignment.End), Alignment.CenterVertically) {
                    when (tone) { Tone.GOOD -> palette.good; Tone.BAD -> palette.danger; Tone.WARN -> palette.warning; Tone.IDLE -> palette.faint; null -> null }?.let { Dot(it) }
                    SelectionContainer { Text(value, color = color, textAlign = TextAlign.End, style = Type.body.digits) }
                }
            }
        }
        if (copyable(value) && !linked) Box(Modifier.size(40.dp).clip(CircleShape).tap(feel = Feel.DONE) { model.copy(value, "已复制") }, Alignment.Center) { Glyph(Glyph.Copy, 16.dp, spaced("复制", name), palette.text3) }
    }
}

private const val LONG_FACT = 24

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
