package com.norhaven.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.norhaven.app.AppModel
import com.norhaven.app.RenewalFilter
import com.norhaven.app.RenewalSort
import com.norhaven.app.RenewletModel
import com.norhaven.app.Spot
import com.norhaven.app.data.INTERVALS
import com.norhaven.app.data.Renewal
import com.norhaven.app.data.RenewletHome
import com.norhaven.app.data.STATUSES
import com.norhaven.app.data.WINDOWS
import com.norhaven.app.data.day
import com.norhaven.app.data.dayText
import com.norhaven.app.data.labelOf
import com.norhaven.app.data.leftText
import com.norhaven.app.data.money
import com.norhaven.app.data.monthDates
import com.norhaven.app.data.nearText
import com.norhaven.app.data.nextBilling
import com.norhaven.app.data.objects
import com.norhaven.app.data.on
import com.norhaven.app.data.segment
import com.norhaven.app.data.text
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit
import org.json.JSONObject

/** Renewlet 的下级页面。 */
@Composable
fun RenewletPage(model: AppModel, spot: Spot) {
    val panel = model.panel
    val back = panel::back
    val id = spot.id.orEmpty()
    val home = panel.renewlet.home
    // 从提醒直接进来时主页还在读取。
    if (home == null) return PageFrame(panel.service?.name.orEmpty(), back) {
        item { panel.renewlet.error?.let { EmptyState("读取失败", it, "重试", panel::reload) } ?: Loading() }
    }
    when (spot.page) {
        "item" -> RenewalPage(model, home, id, back)
        "edit" -> RenewalForm(model, home, id, back)
        "lists" -> ListsPage(model, home, back)
        "settings" -> RenewletSettings(model, home, back)
        "channel" -> ChannelPage(model, id, back)
        "history" -> ReminderHistory(model, home, back)
        "tokens" -> TokensPage(model, back)
        "feeds" -> FeedsPage(model, back)
        "public" -> PublicPage(model, back)
    }
}

// ---------- 底栏页面 ----------

private const val MONTH = 30L

@Composable
fun RenewalsPage(root: Root) {
    val model = root.model
    val panel = model.panel
    val renewlet = panel.renewlet
    RootPage(root) {
        if (!state(renewlet.home != null, renewlet.error, panel)) return@RootPage
        val home = renewlet.home ?: return@RootPage
        if (!home.editable) block(8.dp) { ReadonlyCard(model, home) }
        if (home.items.isEmpty()) {
            item { EmptyState("还没有续费项目", if (home.editable) "点右下角的加号，添加域名、服务器或会员。" else null) }
            return@RootPage
        }
        // 搜索时只留结果。
        if (renewlet.keyword.isBlank()) {
            block(8.dp) { PayCard(home) }
            val coming = comingRenewals(home)
            if (coming.isNotEmpty()) block(18.dp) { SoonCards(home, coming) { panel.go("item", it.id) } }
        }
        item(key = "filter") { RenewalFilters(renewlet, home) }
        val shown = renewlet.shown
        cardItems(shown, { it.id }, 62.dp) { item -> RenewalLine(home, item) { panel.go("item", item.id) } }
        if (shown.isEmpty()) item { EmptyState("没有找到") }
    }
}

/** 最上面的一张：未来 30 天要付多少，每月平均多少，有没有超出预算。 */
@Composable
private fun PayCard(home: RenewletHome) = Card {
    val stats = home.stats.optJSONObject("total") ?: JSONObject()
    fun cost(name: String) = money(stats.optDouble(name, 0.0), home.currency)
    Column(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 16.dp, bottom = 12.dp), Arrangement.spacedBy(3.dp), Alignment.CenterHorizontally) {
        val due = dueText(home)
        val sums = dueSums(home)
        val next = home.items.filter { it.running && it.due?.isBefore(home.today) == false }.minByOrNull { it.due!! }
        Label("未来 30 天要付", Type.facts, color = palette.text3)
        Label(due ?: "不用付款", Type.hello.copy(fontSize = 30.sp, lineHeight = 38.sp).digits, Modifier.semantics { heading() })
        val note = when {
            due == null -> next?.let { "下一笔：${dayText(it.due, home.today)} ${it.cost}" }
            sums.size > 1 && home.due.opt("total") !is Number -> "暂时读不到汇率，没有换算"
            sums.size > 1 -> sums.joinToString(" ＋ ")
            else -> null
        }
        if (note != null) Label(note, Type.facts.digits, color = palette.text2)
        val monthly = stats.optDouble("monthly", 0.0)
        val budget = stats.optDouble("budget", 0.0)
        val over = budget > 0 && monthly > budget
        if (budget > 0) Box(Modifier.padding(top = 10.dp, bottom = 3.dp)) { ShareBar(monthly / budget, if (over) palette.danger else palette.switchOn, 5.dp) }
        if (monthly > 0) Label(
            "平均每月 ${cost("monthly")}" + if (over) "，超出预算 ${money(monthly - budget, home.currency)}" else if (budget > 0) "，预算 ${money(budget, home.currency)}" else "",
            Type.facts.digits, color = if (over) palette.danger else palette.text3,
        )
    }
    Divider(14.dp)
    fun count(filter: RenewalFilter) = home.items.count(filter::has)
    val trial = count(RenewalFilter.TRIAL)
    val expired = count(RenewalFilter.EXPIRED)
    val active = Figure("${count(RenewalFilter.ACTIVE)}", "使用中")
    if (trial + expired > 0) Figures(active, Figure("$trial", "试用中"), Figure("$expired", "已到期", color = palette.danger.takeIf { expired > 0 }), top = 11.dp)
    else Figures(active, Figure(cost("daily"), "平均每天"), Figure(cost("yearly"), "平均每年"), top = 11.dp)
}

/** 最近要付的三项，点开就能续费。 */
@Composable
private fun SoonCards(home: RenewletHome, coming: List<Renewal>, onOpen: (Renewal) -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Row(Modifier.padding(start = 4.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Label("快到期", Type.group, Modifier.weight(1f).semantics { heading() }, palette.text2)
        Label("30 天内 ${coming.size} 项", Type.facts.digits, color = palette.text3)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        coming.take(3).forEach { item ->
            val color = item.due?.let { dueColor(item, it, home.today) }
            Card(Modifier.weight(1f)) {
                Column(Modifier.fillMaxWidth().tap(role = null) { onOpen(item) }.padding(start = 6.dp, end = 6.dp, top = 12.dp, bottom = 11.dp), Arrangement.spacedBy(2.dp), Alignment.CenterHorizontally) {
                    RenewalTile(item, 34)
                    Label(item.name, Type.facts, Modifier.padding(top = 6.dp), palette.text2)
                    Label(item.cost, Type.row.digits)
                    Label(
                        nearText(item.due, home.today), Type.pill.digits,
                        Modifier.padding(top = 4.dp).clip(CircleShape).background(when (color) { palette.danger -> palette.dangerSoft; palette.warning -> palette.warningSoft; else -> palette.field }).padding(horizontal = 9.dp, vertical = 3.dp),
                        color ?: palette.text2,
                    )
                }
            }
        }
    }
}

@Composable
private fun RenewalFilters(renewlet: RenewletModel, home: RenewletHome) {
    val items = home.items
    val states = RenewalFilter.entries.map { FilterOption(it.name, it.label, items.count(it::has)) }.filter { it.count != 0 || it.id == renewlet.filter.name || it.id == RenewalFilter.ALL.name }
    val used = home.categories.map { (id, text) -> FilterOption(id, text, items.count { it.category == id }) }.filter { it.count != 0 || it.id == renewlet.category }
    FilterBar(
        "全部项目",
        listOf(
            FilterGroup("状态", states, renewlet.filter.name) { renewlet.filter = RenewalFilter.valueOf(it) },
            FilterGroup("分类", listOf(FilterOption("", "全部", items.size)) + used.takeIf { it.size > 1 }.orEmpty(), renewlet.category) { renewlet.category = it },
            FilterGroup("排序", RenewalSort.entries.map { FilterOption(it.name, it.label) }, renewlet.sort.name, sort = true) { renewlet.sort = RenewalSort.valueOf(it) },
        ),
        count = items.size, top = 14.dp,
    )
}

/** 首页的一项；下面的细条是这个周期还剩多少时间，过期后变成整条红色。 */
@Composable
private fun RenewalLine(home: RenewletHome, item: Renewal, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().tap(role = null, onClick = onClick).padding(horizontal = 14.dp, vertical = 11.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
) {
    val color = item.due?.let { dueColor(item, it, home.today) }
    RenewalTile(item, 36)
    Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Label(item.name, Type.row, Modifier.weight(1f))
            Label(item.cost, Type.row.digits)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Label(listOf(item.cycleText, item.way.removePrefix("需要")).distinct().joinToString(" · "), Type.facts, Modifier.weight(1f), palette.text3)
            Label(leftText(item.due, home.today), Type.facts.digits, color = color ?: palette.text3)
        }
        item.remaining(home.today)?.let { left -> Box(Modifier.padding(top = 5.dp)) { ShareBar(if (color == palette.danger) 1.0 else left, color ?: palette.switchOn) } }
    }
}

/** 一根细条，颜色由调用的地方决定。 */
@Composable
private fun ShareBar(share: Double, color: Color, height: Dp = 4.dp) = Box(Modifier.fillMaxWidth().height(height).clip(CircleShape).background(if (palette.dark) palette.track else palette.field)) {
    Box(Modifier.fillMaxWidth(share.coerceIn(0.02, 1.0).toFloat()).fillMaxHeight().clip(CircleShape).background(color))
}

/** 日历和统计都要先读到项目。 */
@Composable
private fun WithHome(root: Root, content: @Composable (RenewletHome) -> Unit) {
    val panel = root.model.panel
    val home = panel.renewlet.home
    if (home != null) content(home) else RootPage(root) { state(false, panel.renewlet.error, panel) }
}

@Composable
fun CalendarPage(root: Root) = WithHome(root) { RenewalCalendar(root, it) }

@Composable
fun SpendingPage(root: Root) = WithHome(root) { RenewalStats(root, it) }

@Composable
internal fun ReadonlyCard(model: AppModel, home: RenewletHome) = Card {
    Row(Modifier.padding(14.dp), Arrangement.spacedBy(12.dp)) {
        Glyph(Glyph.Alert, 20.dp, tint = palette.warning)
        Column(Modifier.weight(1f), Arrangement.spacedBy(3.dp)) {
            Label("暂时只能查看", Type.row)
            Label(home.note, Type.facts, color = palette.text2, lines = 4)
        }
    }
    if (home.readonly != "changed") {
        Divider(0.dp)
        Box(Modifier.fillMaxWidth(), Alignment.Center) {
            TextAction(if (home.readonly == "login") "重新登录" else "改用账号登录") {
                model.panel.service?.let { model.editService(it.id) }
            }
        }
    }
}

/** 未来 30 天要付多少；读得到汇率时换算成一种货币。 */
fun dueText(home: RenewletHome): String? {
    val sums = dueSums(home)
    val total = home.due.opt("total") as? Number
    return if (sums.isEmpty()) null else if (sums.size > 1 && total != null) "约 ${money(total.toDouble(), home.currency)}" else sums.joinToString(" ＋ ")
}

private fun dueSums(home: RenewletHome) = home.due.objects("sums").map { money(it.optDouble("amount"), it.text("currency").orEmpty()) }

/** 已经过期和未来 30 天内要付的，近的在前。 */
fun comingRenewals(home: RenewletHome): List<Renewal> =
    home.items.filter { it.due != null && (it.running || it.status == "expired") && ChronoUnit.DAYS.between(home.today, it.due) <= MONTH }.sortedBy { it.due }

@Composable
fun RenewalRow(home: RenewletHome, item: Renewal, date: LocalDate? = item.due, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().tap(role = null, onClick = onClick).padding(horizontal = 14.dp, vertical = 10.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
) {
    RenewalTile(item, 34)
    Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
        Label(item.name, Type.row)
        Label(item.way, Type.facts, color = palette.text3)
    }
    Column(Modifier.widthIn(max = 160.dp), Arrangement.spacedBy(2.dp), Alignment.End) {
        Label(item.cost, Type.row.digits)
        if (date != null) Label(nearText(date, home.today), Type.facts.digits, color = dueColor(item, date, home.today) ?: palette.text3)
    }
}

@Composable
private fun RenewalTile(item: Renewal, size: Int) = LetterTile(item.name.firstOrNull(Char::isLetterOrDigit)?.uppercase() ?: "#", item.name, size.dp)

/** 需要自己去续费的才变色。 */
@Composable
private fun dueColor(item: Renewal, date: LocalDate, today: LocalDate) = when {
    !item.running && item.status != "expired" -> null
    date.isBefore(today) -> palette.danger
    !item.automatic && ChronoUnit.DAYS.between(today, date) <= 3 -> palette.warning
    else -> null
}

// ---------- 详情 ----------

@Composable
private fun RenewalPage(model: AppModel, home: RenewletHome, id: String, onBack: () -> Unit) {
    val panel = model.panel
    val item = panel.renewlet.item(id)
    val openUrl = rememberOpenUrl(model)
    var renewing by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var feed by remember { mutableStateOf(false) }
    PageFrame(item?.name ?: "续费项目", onBack, action = if (item != null && home.editable) ({ RoundButton(Glyph.Edit, "编辑") { panel.go("edit", id) } }) else null) {
        if (item == null) {
            item { EmptyState("这个项目已被删除") }
            return@PageFrame
        }
        val today = home.today
        block(14.dp) {
            Card {
                Row(Modifier.padding(14.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                    RenewalTile(item, 50)
                    Column(Modifier.weight(1f), Arrangement.spacedBy(3.dp)) {
                        val due = item.due
                        val stopped = item.status == "paused" || item.status == "cancelled"
                        Label(
                            when {
                                due == null || stopped -> labelOf(STATUSES, item.status)
                                due.isBefore(today) -> "已过期 ${ChronoUnit.DAYS.between(due, today)} 天"
                                else -> ChronoUnit.DAYS.between(today, due).let { if (it > 2) "$it 天后" else nearText(due, today) } + if (item.automatic) "续费" else "到期"
                            },
                            Type.row.copy(fontSize = 17.sp),
                        )
                        Label(listOfNotNull(due?.let { dayText(it, today) }, item.way.takeIf { !stopped }).joinToString(" · "), Type.facts.digits, color = due?.let { dueColor(item, it, today) } ?: palette.text3)
                    }
                }
            }
        }
        val renewable = home.editable && item.renewTo != null
        val site = panel.isWeb(item.website)
        if (renewable || site) block(12.dp) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (renewable) AppButton("已续费", Modifier.weight(1.6f), ButtonKind.SOLID, Glyph.Check) { renewing = true }
                if (site) AppButton("打开官网", Modifier.weight(1f), ButtonKind.PLAIN, Glyph.Outside) { openUrl(item.website) }
            }
        }
        block(12.dp) {
            val raw = item.raw
            Facts(null, listOfNotNull(
                Fact("价格", item.priceText),
                item.sharing?.let { Fact("自己付", "${money(raw.optDouble("share"), item.currency)}，和 ${it.objects("members").size} 人分摊") },
                raw.text("balance")?.toDoubleOrNull()?.let { Fact("账户余额", money(it, raw.text("balanceCurrency") ?: item.currency)) },
                item.payment.ifEmpty { null }?.let { Fact("付款方式", labelOf(home.payments, it)) },
                day(raw.text("startDate"))?.let { Fact(if (item.once) "购买时间" else "开始时间", dayText(it, today)) },
                day(raw.text("trialEndDate"))?.takeIf { item.status == "trial" }?.let { Fact("试用结束", dayText(it, today)) },
                Fact("分类", labelOf(home.categories, item.category)),
                item.tags.ifEmpty { null }?.let { Fact("标签", it.joinToString("、")) },
            ))
        }
        if (!item.buyout) block {
            Facts("提醒", listOfNotNull(
                Fact("提前提醒", home.reminderText(item.raw.optInt("reminderDays", -1))),
                Fact("重复提醒", if (item.raw.on("repeatReminderEnabled")) "${labelOf(WINDOWS, item.raw.text("repeatReminderWindow"))}，${labelOf(INTERVALS, item.raw.text("repeatReminderInterval"))}" else "关"),
                if (home.editable) Fact("日历订阅", "") { feed = true } else null,
            ))
        }
        item.sharing?.let { sharing ->
            block {
                Facts("一起分摊的人", sharing.objects("members").map { member ->
                    Fact(member.text("name").orEmpty(), if (sharing.text("splitMode") == "custom") money(member.text("customAmount")?.toDoubleOrNull() ?: 0.0, member.text("currency") ?: item.currency) else "平摊")
                })
            }
        }
        panel.service?.id?.let { service -> item { AffectedGroup(model, service, id) } }
        if (item.notes.isNotBlank()) block { Group("备注", padding = CardPadding) { SelectionContainer { Label(item.notes, Type.body, lines = 200) } } }
        if (home.editable) block { AppButton("删除", Modifier.fillMaxWidth(), ButtonKind.DANGER, Glyph.Trash, feel = Feel.HEAVY) { deleting = true } }
    }
    if (item == null) return
    if (renewing) RenewSheet(model, home, item) { renewing = false }
    if (feed) FeedSheet(model, item.name, "subscriptions/${segment(id)}/calendar-feed") { feed = false }
    if (deleting) ConfirmDialog("删除${item.name}？", "会从 Renewlet 里一起删除，不能恢复。如果只是不再续费，可以在编辑里改成“已取消”，记录会保留。", "删除", { deleting = false }) {
        panel.send("DELETE", "subscriptions/${segment(id)}", done = "已删除${item.name}").also { if (it == null) onBack() }
    }
}

/** 确认续费后的日期；过期后可以改成从今天重新算。 */
@Composable
private fun RenewSheet(model: AppModel, home: RenewletHome, item: Renewal, onDismiss: () -> Unit) = FormSheet("${item.name} 已续费？", onDismiss) { busy ->
    val old = item.due ?: return@FormSheet
    var price by rememberSaveable { mutableStateOf(item.raw.text("price").orEmpty()) }
    var restart by rememberSaveable { mutableStateOf(false) }
    val raw = item.raw
    val fresh = nextBilling(home.today, item.cycle, raw.optInt("customDays"), raw.text("customCycleUnit").orEmpty(), home.today)
    val next = (if (restart) fresh else item.renewTo) ?: return@FormSheet
    Label("会更新 Renewlet 里的下次续费日期。", Type.body, Modifier.padding(horizontal = 6.dp), palette.text2, lines = 2)
    Card(radius = 16.dp) {
        Row(Modifier.padding(horizontal = 18.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            listOf("原来" to old, "改为" to next).forEachIndexed { index, (title, date) ->
                if (index > 0) Glyph(Glyph.Forward, 20.dp, tint = palette.text3)
                Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp), if (index == 0) Alignment.Start else Alignment.End) {
                    Label(title, Type.facts, color = palette.text3)
                    Label(dayText(date, home.today), Type.row.copy(fontSize = 17.sp).digits)
                }
            }
        }
    }
    if (old.isBefore(home.today)) Card(radius = 16.dp) { SwitchRow("从今天重新算", restart, note = "中断过一段时间，今天才重新开通时打开") { restart = it } }
    FieldGroup("这次的价格（${item.currency}）") { Field(price, { price = it.take(14) }, "价格", keyboard = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Decimal)) }
    SubmitButton("确认", enabled = price.toBigDecimalOrNull()?.let { it.signum() >= 0 } == true, busy = busy, onDone = onDismiss) {
        val body = JSONObject().put("expectedNextBillingDate", raw.getString("nextBillingDate")).put("expectedUpdatedAt", raw.text("updatedAt")).put("mode", if (restart) "restart" else "continue")
            .put("price", price.trim()).put("currency", item.currency).put("nextBillingDate", next.toString()).put("autoCalculateNextBillingDate", raw.on("autoCalculateNextBillingDate"))
        if (restart) body.put("startDate", home.today.toString())
        model.panel.send("POST", "subscriptions/${segment(item.id)}/renew", body, "下次续费：${dayText(next, home.today)}")
    }
}

// ---------- 日历 ----------

@Composable
private fun RenewalCalendar(root: Root, home: RenewletHome) {
    val model = root.model
    val first = YearMonth.from(home.today)
    var offset by rememberSaveable { mutableIntStateOf(0) }
    var picked by rememberSaveable { mutableStateOf<LocalDate?>(null) }
    val month = first.plusMonths(offset.toLong())
    val dates = remember(home, month) { monthDates(home.items, month) }
    RootPage(root) {
        block(14.dp) {
            Card {
                Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    MonthButton(Glyph.Back, "上个月", offset > 0) { offset--; picked = null }
                    Label("${month.year} 年 ${month.monthValue} 月", Type.row.digits, Modifier.weight(1f), align = TextAlign.Center)
                    MonthButton(Glyph.Forward, "下个月", offset < 11) { offset++; picked = null }
                }
                Row(Modifier.padding(horizontal = 8.dp)) { "一二三四五六日".forEach { Label("$it", Type.tag, Modifier.weight(1f), palette.text3, align = TextAlign.Center) } }
                val lead = month.atDay(1).dayOfWeek.value - 1
                Column(Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
                    for (week in 0 until (lead + month.lengthOfMonth() + 6) / 7) Row {
                        for (column in 0 until 7) {
                            val number = week * 7 + column - lead + 1
                            if (number !in 1..month.lengthOfMonth()) Box(Modifier.weight(1f)) else {
                                val date = month.atDay(number)
                                DayCell(date, dates[date].orEmpty().size, date == home.today, date == picked, Modifier.weight(1f)) { picked = if (picked == date) null else date }
                            }
                        }
                    }
                }
            }
        }
        val shown = dates.toSortedMap().filterKeys { picked == null || it == picked }
        if (shown.isEmpty()) item { EmptyState(if (picked == null) "这个月没有要付的" else "这一天没有要付的") }
        shown.forEach { (date, items) ->
            block(18.dp) {
                Group(dayText(date, home.today)) {
                    items.forEachIndexed { index, item ->
                        if (index > 0) Divider(60.dp)
                        RenewalRow(home, item, null) { model.panel.go("item", item.id) }
                    }
                }
            }
        }
    }
}

@Composable
private fun MonthButton(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String, enabled: Boolean, onClick: () -> Unit) =
    Box(Modifier.size(44.dp).clip(CircleShape).tap(enabled = enabled, onClick = onClick), Alignment.Center) { Glyph(icon, 18.dp, text, if (enabled) palette.icon else palette.track) }

@Composable
private fun DayCell(date: LocalDate, count: Int, today: Boolean, picked: Boolean, modifier: Modifier, onClick: () -> Unit) = Column(
    modifier.height(46.dp).clip(RoundedCornerShape(11.dp)).background(if (picked) palette.primary else androidx.compose.ui.graphics.Color.Transparent).tap(feel = Feel.TICK, onClick = onClick)
        .semantics(mergeDescendants = true) { selected = picked; contentDescription = "${date.monthValue} 月 ${date.dayOfMonth} 日" + if (count > 0) "，$count 项要付" else "" },
    Arrangement.spacedBy(4.dp, Alignment.CenterVertically), Alignment.CenterHorizontally,
) {
    Label("${date.dayOfMonth}", Type.value.digits, color = if (today) palette.control else if (count > 0) palette.text else palette.text3)
    Row(Modifier.height(5.dp), Arrangement.spacedBy(2.dp)) { repeat(minOf(count, 3)) { Dot(palette.switchOn, 5.dp) } }
}

// ---------- 统计 ----------

@Composable
private fun RenewalStats(root: Root, home: RenewletHome) {
    val model = root.model
    val shared = home.items.any { it.sharing != null }
    var scope by rememberSaveable { mutableStateOf("total") }
    var kind by rememberSaveable { mutableStateOf("cash") }
    var picked by rememberSaveable { mutableIntStateOf(0) }
    val stats = home.stats.optJSONObject(scope) ?: JSONObject()
    fun cost(name: String) = money(stats.optDouble(name, 0.0), home.currency)
    RootPage(root) {
        if (shared) block(14.dp) { Segments(listOf("total" to "全部价格", "personal" to "只算自己的"), scope) { scope = it } }
        block(14.dp) {
            Card {
                Column(Modifier.padding(14.dp), Arrangement.spacedBy(3.dp)) {
                    Label("平均每月", Type.facts, color = palette.text3)
                    Label(cost("monthly"), Type.hello.copy(fontSize = 26.sp, lineHeight = 32.sp).digits)
                    val budget = stats.optDouble("budget", 0.0)
                    if (budget > 0) {
                        val share = stats.optDouble("monthly", 0.0) / budget
                        Column(Modifier.padding(top = 6.dp), Arrangement.spacedBy(6.dp)) {
                            UsageBar(share, 5.dp)
                            Label("每月预算 ${money(budget, home.currency)}，" + if (share > 1) "超出 ${money(stats.optDouble("monthly") - budget, home.currency)}" else "用了 ${percent(share)}", Type.facts.digits, color = if (share > 1) palette.danger else palette.text3)
                        }
                    }
                }
                Divider(14.dp)
                SettingRow("平均每年", value = cost("yearly"), valueColor = palette.text)
                Divider(14.dp)
                SettingRow("平均每天", value = cost("daily"), valueColor = palette.text)
                stats.optJSONObject("top")?.let { top ->
                    Divider(14.dp)
                    SettingRow("最贵的一项", value = "${top.text("name")} ${money(top.optDouble("amount"), home.currency)}", valueColor = palette.text, go = Go.NEXT) { model.panel.go("item", top.getString("id")) }
                }
                if (stats.optDouble("saved", 0.0) > 0) {
                    Divider(14.dp)
                    SettingRow("停掉后每月省下", value = cost("saved"), valueColor = palette.good)
                }
            }
        }
        if (stats.optInt("skipped") > 0) block(8.dp) { Label("有 ${stats.optInt("skipped")} 项暂时没有汇率，没有算在里面。", Type.facts, Modifier.padding(horizontal = 6.dp), palette.warning, lines = 2) }
        val trend = stats.objects("trend")
        if (trend.isNotEmpty()) block {
            Group("以后 12 个月", if (kind == "cash") "按实际付款的月份计算。" else "年付、季付等平摊到每个月。", CardPadding) {
                Segments(listOf("cash" to "实际付款", "spread" to "平摊"), kind) { kind = it }
                val month = trend[picked.coerceIn(trend.indices)]
                Row(Modifier.padding(top = 14.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Label(monthText(month.text("month")), Type.facts.digits, Modifier.weight(1f), palette.text3)
                    Label(money(month.optDouble(kind, 0.0), home.currency), Type.row.digits)
                }
                MonthBars(trend.map { monthText(it.text("month")) to it.optDouble(kind, 0.0) }, picked, home.currency) { picked = it }
                if (kind == "cash") month.objects("items").take(8).forEach { entry ->
                    Row(Modifier.padding(top = 10.dp), Arrangement.spacedBy(8.dp)) {
                        Label(entry.text("name").orEmpty() + if (entry.optInt("count") > 1) " × ${entry.optInt("count")}" else "", Type.facts, Modifier.weight(1f), palette.text2)
                        Label(money(entry.optDouble("amount"), home.currency), Type.facts.digits)
                    }
                }
            }
        }
        listOf("按分类" to ("categories" to home.categories), "按付款方式" to ("payments" to home.payments)).forEach { (title, source) ->
            val rows = stats.objects(source.first)
            if (rows.isNotEmpty()) block {
                Group(title, "每月平均花费。") {
                    val all = rows.sumOf { it.optDouble("amount") }
                    rows.forEachIndexed { index, row ->
                        if (index > 0) Divider(14.dp)
                        val share = row.optDouble("amount") / all
                        Column(Modifier.padding(horizontal = 14.dp, vertical = 11.dp), Arrangement.spacedBy(7.dp)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Label(labelOf(source.second, row.text("value")).ifEmpty { "没有填写" }, Type.row, Modifier.weight(1f))
                                Label(percent(share), Type.facts.digits, color = palette.text3)
                                Label(money(row.optDouble("amount"), home.currency), Type.value.digits, color = palette.text)
                            }
                            ShareBar(share, palette.switchOn)
                        }
                    }
                }
            }
        }
    }
}

private fun monthText(month: String?): String = month?.split('-')?.takeIf { it.size == 2 }?.let { "${it[0]} 年 ${it[1].toInt()} 月" }.orEmpty()

/** 每个月一根柱子，点按查看当月；选中的颜色更深。 */
@Composable
private fun MonthBars(months: List<Pair<String, Double>>, picked: Int, currency: String, onPick: (Int) -> Unit) {
    val top = months.maxOf { it.second }.coerceAtLeast(1.0)
    Row(Modifier.fillMaxWidth()) {
        months.forEachIndexed { index, (month, amount) ->
            val on = index == picked
            Column(
                Modifier.weight(1f).tap(feel = Feel.TICK, shade = false) { onPick(index) }.semantics(mergeDescendants = true) { selected = on; contentDescription = "$month ${money(amount, currency)}" },
                Arrangement.spacedBy(5.dp), Alignment.CenterHorizontally,
            ) {
                Box(Modifier.height(96.dp).fillMaxWidth().padding(horizontal = 4.dp), Alignment.BottomCenter) {
                    Box(Modifier.fillMaxWidth().height((96 * amount / top).coerceAtLeast(2.0).dp).clip(RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp)).background(if (amount <= 0) palette.track else if (on) palette.switchOn else palette.switchOn.copy(alpha = 0.38f)))
                }
                Label(month.substringAfter("年 ").removeSuffix(" 月"), Type.tag.digits, color = if (on) palette.text else palette.text3)
            }
        }
    }
}
