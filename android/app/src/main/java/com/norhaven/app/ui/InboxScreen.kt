package com.norhaven.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.norhaven.app.AppModel
import com.norhaven.app.Filter
import com.norhaven.app.FilterKind
import com.norhaven.app.MailModel
import com.norhaven.app.SettingsPage
import com.norhaven.app.data.DayCount
import com.norhaven.app.data.Mail
import com.norhaven.app.data.dayLabel
import com.norhaven.app.data.prettyCode
import com.norhaven.app.data.shortTime
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter

/** 邮件的首页：未读和今天的情况、最近七天、新验证码，下面是邮件列表。 */
@Composable
fun InboxScreen(model: AppModel, list: LazyListState, top: Dp) {
    val mail = model.mail
    val state = mail.inbox
    val days = remember(state.items) { state.items.groupBy { dayLabel(it.at) } }
    LaunchedEffect(Unit) { if (mail.days.isEmpty()) mail.loadDays() }
    OnListEnd(list, state.round) { mail.moreInbox() }
    // 新验证码会悬浮在底栏上面，多留一截，最后一行才不会被盖住。
    PullList(model, list, top, if (mail.home.codes.isEmpty()) 0.dp else 60.dp) {
        // 搜索时只留结果；只看一个邮箱时，不显示全部邮箱的统计。
        if (mail.keyword.isBlank()) {
            item(key = "head") { InboxHead(model) }
            if (mail.scope == null) {
                if (mail.days.size > 1) item(key = "days") { InCard { WeekCard(mail.days) { model.openSettings(SettingsPage.STATS) } } }
                if (mail.home.codes.isNotEmpty()) item(key = "codes") { InCard { CodesCard(model, mail.home.codes) } }
            }
        }
        // 一封邮件都没有时，没有可以筛选的。
        if (state.items.isNotEmpty() || mail.home.recent.isNotEmpty() || mail.filter != MailModel.ALL || mail.scope != null || mail.keyword.isNotBlank()) item(key = "chips") { InboxFilters(mail) }
        if (state.error != null) item { EmptyState("没能读取邮件", state.error, "重试") { mail.loadInbox(reset = state.items.isEmpty()) } }
        days.entries.forEachIndexed { index, (day, mails) ->
            // 最上面一般就是今天的，不用再写一遍。
            if (index > 0 || day != "今天") item(key = day) { SectionBar(day, top = if (index == 0) 6.dp else 18.dp) }
            cardItems(mails, { it.id }) { MailRow(it, { mail.remove(it) }, onCopy = copyAction(model, it)) { mail.open(it.id) } }
        }
        when {
            // 首次加载和底部翻页分开标识，否则加载完后列表会跟着“加载中”一起跳到底部。
            state.items.isEmpty() && state.loading -> item(key = "first") { Loading() }
            state.loading || state.hasMore -> tail(state.tailError, mail::retryInbox)
            state.items.isEmpty() && state.error == null -> item {
                when {
                    mail.keyword.isNotBlank() -> EmptyState("没有找到相关邮件", "换个关键词试试。")
                    mail.filter.kind == FilterKind.UNREAD -> EmptyState("没有未读邮件")
                    mail.filter.kind == FilterKind.CODE -> EmptyState("最近没有验证码", "这里只查看最近 ${MailModel.CODE_SCAN} 封邮件。")
                    else -> EmptyState("还没有邮件", "收到新邮件后会显示在这里。")
                }
            }
        }
    }
}

/** 页面上单独的一张卡片，左右和下面留出一样的间距。 */
@Composable
fun InCard(content: @Composable () -> Unit) = Box(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) { Card { content() } }

@Composable
private fun InboxHead(model: AppModel) {
    val mail = model.mail
    val count = if (mail.scope == null) mail.home.unreadTotal else mail.scopeUnread
    Headline(if (!mail.home.loaded) "邮件" else if (count > 0) "$count 封未读" else "没有未读") {
        val lost = mail.server.connections.orEmpty().count { !it.online && !it.disconnected }
        val boxes = mail.mailboxes.count { it.status == "active" }
        val today = mail.days.lastOrNull()?.let { if (it.count > 0) "今天收到 ${it.count} 封" else "今天还没有收到邮件" }
        val facts = listOfNotNull(
            mail.scope?.email?.let { it to palette.text2 },
            today?.takeIf { mail.scope == null }?.let { it to palette.text2 },
            if (lost > 0) "$lost 个账号需要重新绑定" to palette.danger else if (boxes > 0 && mail.scope == null) "$boxes 个邮箱正常收信" to palette.text3 else null,
        )
        if (facts.isNotEmpty()) FactLine(*facts.toTypedArray())
    }
}

private val WEEKDAYS = "一二三四五六日"

/** 最近七天每天收到几封；点标题看完整的统计。 */
@Composable
fun WeekCard(days: List<DayCount>, onOpen: () -> Unit) {
    CardHead("最近 7 天", "共 ${days.sumOf { it.count }} 封", onClick = onOpen)
    val peak = days.maxOf { it.count }.coerceAtLeast(1)
    val colors = palette
    fun name(index: Int) = if (index == days.lastIndex) "今天" else "${WEEKDAYS[days[index].date.dayOfWeek.value - 1]}"
    Row(
        Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, bottom = 11.dp).clearAndSetSemantics { contentDescription = days.indices.joinToString("，") { "${if (it == days.lastIndex) "今天" else "周${name(it)}"} ${days[it].count} 封" } },
        verticalAlignment = Alignment.Bottom,
    ) {
        days.forEachIndexed { index, day ->
            val today = index == days.lastIndex
            Column(Modifier.weight(1f), Arrangement.spacedBy(4.dp), Alignment.CenterHorizontally) {
                if (today) Label("${day.count}", Type.pill.copy(fontWeight = FontWeight.SemiBold).digits)
                // 一封都没有时留一条细线，看得出这天有统计。
                Box(Modifier.width(18.dp).height(maxOf(3.dp, 36.dp * (day.count.toFloat() / peak))).clip(RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp)).background(if (today) colors.switchOn else colors.track))
                Label(name(index), if (today) Type.pill.copy(fontWeight = FontWeight.SemiBold) else Type.pill.copy(fontWeight = FontWeight.Normal), color = if (today) colors.text else colors.text3)
            }
        }
    }
}

/** 新验证码：点整行打开邮件，右侧按钮直接复制。 */
@Composable
private fun CodesCard(model: AppModel, codes: List<Mail>) {
    CardHead("新验证码", "${codes.size}")
    codes.forEach { mail ->
        Divider(14.dp)
        CardRow(prettyCode(mail.code.orEmpty()), "${mail.sender} · ${shortTime(mail.at)}", { Avatar(mail.sender, 34.dp) }, onClick = { model.mail.open(mail.id) }) {
            AppButton("复制", compact = true, feel = Feel.DONE, description = "复制验证码 ${mail.code}") { model.copy(mail.code.orEmpty(), "已复制 ${mail.code}", secret = true) }
        }
    }
}

@Composable
private fun InboxFilters(mail: MailModel) {
    val filters = mail.filters.filter { it.kind != FilterKind.UNREAD }
    fun id(filter: Filter) = filter.connectionId ?: filter.kind.name
    val unread = mail.filter.kind == FilterKind.UNREAD
    FilterBar(
        "收件箱",
        listOf(
            FilterGroup("内容", filters.map { FilterOption(id(it), it.label) }, id(if (unread) MailModel.ALL else mail.filter)) { picked -> mail.chooseFilter(filters.first { id(it) == picked }) },
            FilterGroup("邮箱", listOf(FilterOption("", "全部邮箱")) + mail.mailboxes.map { FilterOption(it.key, it.email) }, mail.scope?.key.orEmpty()) { picked -> mail.chooseScope(mail.mailboxes.firstOrNull { it.key == picked }) },
        ),
        "全部邮箱",
        quick = QuickFilter("未读", mail.scopeUnread.takeIf { it > 0 }, unread) { mail.chooseFilter(if (it) MailModel.UNREAD else MailModel.ALL) },
    )
}

/** 有验证码的邮件可以右滑复制。 */
fun copyAction(model: AppModel, mail: Mail): (() -> Unit)? = mail.code?.let { code -> { model.copy(code, "已复制 $code", secret = true) } }

/** 可下拉刷新的列表，内容从顶栏下方开始；触发刷新时轻震一下。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PullList(model: AppModel, list: LazyListState, top: Dp, extra: Dp = 0.dp, content: LazyListScope.() -> Unit) {
    val vibrate = rememberFeel()
    val pull = rememberPullToRefreshState()
    PullToRefreshBox(
        model.refreshing,
        {
            vibrate(Feel.TAP)
            model.pull()
        },
        Modifier.fillMaxSize(), pull,
        indicator = {
            PullToRefreshDefaults.Indicator(pull, model.refreshing, Modifier.align(Alignment.TopCenter).padding(top = top), containerColor = palette.raised, color = palette.text2)
        },
    ) { LazyColumn(Modifier.fillMaxSize(), list, PaddingValues(top = top, bottom = dockSpace(model.dockTabs.size > 1) + extra), content = content) }
}

/** 列表最下面：正在读取更早的内容，没有读到时可以重试。 */
fun LazyListScope.tail(error: String?, onRetry: () -> Unit) = item(key = "more") {
    if (error == null) return@item Loading()
    Column(Modifier.fillMaxWidth().padding(horizontal = 40.dp, vertical = 18.dp), Arrangement.spacedBy(8.dp), Alignment.CenterHorizontally) {
        Label(error, Type.facts, color = palette.text3, lines = 3, align = TextAlign.Center)
        AppButton("重试", compact = true, onClick = onRetry)
    }
}

/** 快滑到底时加载下一页。[round] 是读过几次：读完后仍然在底部时，即使列表没有变长也要接着读。 */
@Composable
fun OnListEnd(list: LazyListState, round: Int, onEnd: () -> Unit) {
    val latest by rememberUpdatedState(onEnd)
    LaunchedEffect(list, round) {
        snapshotFlow { list.layoutInfo.let { info -> info.totalItemsCount to (info.visibleItemsInfo.lastOrNull()?.index ?: 0) } }
            .distinctUntilChanged()
            .filter { (total, last) -> total > 0 && last >= total - 8 }
            .collect { latest() }
    }
}
