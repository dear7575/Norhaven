package com.norhaven.app.widget

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Path
import android.net.Uri
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.DrawableRes
import androidx.core.graphics.createBitmap
import com.norhaven.app.AppIcon
import com.norhaven.app.MainActivity
import com.norhaven.app.Module
import com.norhaven.app.R
import com.norhaven.app.Shortcut
import com.norhaven.app.data.HubService
import com.norhaven.app.data.Store
import com.norhaven.app.data.byteText
import com.norhaven.app.data.dateText
import com.norhaven.app.data.nearText
import com.norhaven.app.data.prettyCode
import com.norhaven.app.data.shortTime
import com.norhaven.app.data.spanText
import com.norhaven.app.data.speedText
import com.norhaven.app.data.usageText
import com.norhaven.app.notify.CopyReceiver
import com.norhaven.app.notify.EXTRA_CODE
import com.norhaven.app.notify.EXTRA_KIND
import com.norhaven.app.notify.EXTRA_MAIL
import com.norhaven.app.notify.EXTRA_NOTICE
import com.norhaven.app.notify.EXTRA_SERVICE
import com.norhaven.app.ui.avatarLetter
import com.norhaven.app.ui.avatarTint
import com.norhaven.app.ui.widgetSign
import com.norhaven.app.ui.percent
import com.norhaven.app.ui.pingText
import com.norhaven.app.ui.pingTop
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import kotlin.math.roundToInt

/** 按 [snapshot] 画各个组件；[hidden] 时邮件、通知、验证码和续费只写数量。 */
class WidgetViews(
    private val context: Context, private val snapshot: Snapshot?, private val signedIn: Boolean, private val ignored: Set<String>,
    private val hidden: Boolean, skin: Skin = Skin(), private val busy: Boolean = false, private val now: Instant = Instant.now(), private val today: LocalDate = LocalDate.now(),
) {
    private val paint = Paint(context, skin)

    /** [level] 是高度够第几档，越高显示得越多；[wide] 表示有四格宽；[picks] 是这个组件里选了什么；[size] 是在桌面上的大小。 */
    fun of(kind: WidgetKind, level: Int = 1, wide: Boolean = false, picks: List<Pick> = emptyList(), size: SizeF = kind.usual): RemoteViews {
        val shot = snapshot
        val message = when {
            !signedIn -> "登录 Norhaven 后显示"
            shot == null -> "正在读取"
            shot.at == null -> shot.problem ?: "正在读取"
            else -> lacking(kind, shot)
        }
        if (message != null || shot == null) return views(R.layout.widget_wait, size).apply {
            setTextViewText(R.id.wait, message)
            setOnClickPendingIntent(android.R.id.background, open())
        }
        val nodes = if (kind == WidgetKind.TREND) shot.nodes!!.chosen(picks, LINE_ROWS[level]) else emptyList()
        val single = nodes.size == 1
        val layout = if (single) if (level == 0) R.layout.widget_trend_short else R.layout.widget_trend else if (level == 0) kind.short else kind.full
        return views(layout, size).apply {
            when (kind) {
                WidgetKind.BOARD -> board(shot, if (level == 0) 1 else 2)
                WidgetKind.MAIL -> mail(shot, shot.mail!!, if (level == 0) 1 else 2)
                WidgetKind.SERVERS -> servers(shot, shot.nodes!!, level == 0)
                WidgetKind.RENEW -> renew(shot, shot.renew!!, level == 0)
                WidgetKind.NOTICES -> notices(shot, level, wide)
                WidgetKind.PIT -> pit(shot, shot.pit!!, level, wide)
                WidgetKind.CODE -> code(shot, level == 0)
                WidgetKind.TREND -> if (single) trend(shot, nodes[0].first, nodes[0].second, wide) else trends(shot, nodes.take(LINE_ROWS[level]), LINE_ROWS[level], wide)
                WidgetKind.NODE -> node(shot, shot.nodes!!.chosen(picks, 1).first().first)
                WidgetKind.FLOW -> flow(shot, shot.flows!!.let { all -> all.firstOrNull { it.key == picks.firstOrNull()?.key } ?: all.minBy { it.left.toDouble() / it.total.coerceAtLeast(1) } })
                WidgetKind.SITES -> sites(shot, shot.sites!!)
                WidgetKind.ACTIONS -> actions(shot, picks, level == 0)
            }
        }
    }

    private fun views(layout: Int, size: SizeF) = RemoteViews(context.packageName, layout).also { paint.cover(it, size) }

    /** 没有内容可显示时的说明。 */
    private fun lacking(kind: WidgetKind, shot: Snapshot): String? = when (kind) {
        WidgetKind.MAIL -> if (shot.mail == null) missing("邮件", kind in shot.stale) else null
        WidgetKind.SERVERS, WidgetKind.TREND, WidgetKind.NODE -> if (shot.nodes == null) missing("服务器", WidgetKind.SERVERS in shot.stale) else if (kind != WidgetKind.SERVERS && shot.nodes.list.isEmpty()) "还没有节点" else null
        WidgetKind.RENEW -> if (shot.renew == null) missing("续费", kind in shot.stale) else null
        WidgetKind.PIT -> if (shot.pit == null) missing(" Mailpit ", kind in shot.stale) else null
        WidgetKind.CODE -> if (shot.mail == null && shot.pit == null) missing("邮件", WidgetKind.MAIL in shot.stale || WidgetKind.PIT in shot.stale) else null
        WidgetKind.FLOW -> if (shot.flows == null) missing("订阅", kind in shot.stale) else if (shot.flows.isEmpty()) "没有流量信息" else null
        WidgetKind.SITES -> if (shot.sites == null) missing("站点", kind in shot.stale) else null
        WidgetKind.BOARD, WidgetKind.NOTICES, WidgetKind.ACTIONS -> null
    }

    private fun missing(name: String, failed: Boolean) = if (failed) "暂时读不到$name".trimEnd() else "还没有添加${name}模块"

    private fun RemoteViews.board(shot: Snapshot, rows: Int) {
        setOnClickPendingIntent(android.R.id.background, open())
        setOnClickPendingIntent(R.id.sync, Widgets.refreshIntent(context))
        setImageViewBitmap(R.id.logo, logo())
        val updated = shortTime(shot.at, shot.at!!.plusSeconds(3600))
        setTextViewText(R.id.state, if (busy) "正在刷新" else if (shot.problem != null) "" else updated)
        val pending = shot.pending.filter { it.key !in ignored }
        val lines = when {
            shot.problem != null -> listOf(Line(shot.problem, "上次更新 $updated", Tone.WARN)) + pending.map(::line)
            pending.isEmpty() -> listOf(Line("没有需要处理的事", "", Tone.GOOD))
            else -> pending.map(::line)
        }
        listOf(Triple(R.id.issue1, R.id.note1, R.id.dot1), Triple(R.id.issue2, R.id.note2, R.id.dot2)).take(rows).forEachIndexed { index, (title, note, dot) ->
            val line = lines.getOrNull(index)
            if (index == 1) show(R.id.row2, line != null)
            if (line == null) return@forEachIndexed
            // 放不下的写明还有几项；断线时更要紧的是什么时候更新的。
            val more = if (index == rows - 1 && (index > 0 || shot.problem == null)) lines.size - rows else 0
            setTextViewText(title, line.title)
            setTextViewText(note, if (more > 0) "还有 $more 项" else line.note)
            paint.tone(this, dot, line.tone, "setColorFilter")
        }
        val figures = listOfNotNull(
            shot.unread?.let { Figure("$it", "", "未读邮件") },
            Figure("${shot.notices}", "", "新通知"),
            shot.nodes?.let { Figure("${it.online}", "/ ${it.total}", "服务器在线", it.online < it.total) },
            shot.renew?.let { part -> dueFigure(part.due).let { Figure(it.first, it.second, "下次续费") } },
        )
        FIGURES.forEachIndexed { index, (box, value, unit, label) ->
            val figure = figures.getOrNull(index)
            show(box, figure != null)
            if (figure == null) return@forEachIndexed
            setTextViewText(value, figure.value)
            tone(value, if (figure.bad) Tone.BAD else Tone.TEXT)
            setTextViewText(unit, figure.unit)
            show(unit, figure.unit.isNotEmpty())
            setTextViewText(label, figure.label)
        }
    }

    private fun line(item: PendingLine) = Line(
        item.title, item.since?.let { spanText(Duration.between(it, now)) } ?: item.note, if (item.bad) Tone.BAD else Tone.WARN,
    )

    /** 例如“12”和“天后”，近的写成“后天”。 */
    private fun dueFigure(due: LocalDate?): Pair<String, String> {
        val left = ChronoUnit.DAYS.between(today, due ?: return "没有" to "")
        return if (left < 0) "${-left}" to "天前到期" else if (left <= 2) nearText(due, today) to "" else "$left" to "天后"
    }

    private fun RemoteViews.mail(shot: Snapshot, part: MailPart, rows: Int) {
        setOnClickPendingIntent(android.R.id.background, openMail(HubService.MAIL, part.service, ""))
        icon(null, Tone.CONTROL)
        val lines = part.shown(now)
        val count = hidden || lines.isEmpty()
        show(R.id.count, count)
        show(R.id.list, !count)
        setTextViewText(R.id.state, trouble(shot, WidgetKind.MAIL) ?: if (count) "" else if (part.unread > 0) "${part.unread} 封未读" else "没有未读")
        if (count) {
            val codes = part.codes(now).size
            setTextViewText(R.id.big, "${part.unread}")
            setTextViewText(R.id.hint, if (codes > 0) "$codes 个新验证码" else if (lines.isEmpty()) "还没有收到邮件" else "没有新验证码")
            return
        }
        val fresh = part.codes(now).toSet()
        MAILS.take(rows).forEachIndexed { index, row ->
            val mail = lines.getOrNull(index)
            show(row.box, mail != null)
            if (index == 1) show(R.id.line2, mail != null)
            if (mail == null) return@forEachIndexed
            val (light, dark) = avatarTint(mail.sender)
            setTextViewText(row.letter, avatarLetter(mail.sender))
            paint.pair(this, row.letter, "setTextColor", light.second, dark.second)
            paint.pair(this, row.circle, "setColorFilter", light.first, dark.first)
            setTextViewText(row.sender, mail.sender)
            setTextViewText(row.subject, mail.subject)
            val code = mail.code?.takeIf { mail in fresh }
            show(row.code, code != null)
            show(row.time, code == null)
            show(row.unread, code == null && mail.unread)
            if (code != null) {
                setTextViewText(row.code, "复制 ${prettyCode(code)}")
                setContentDescription(row.code, "复制验证码 $code")
                setOnClickPendingIntent(row.code, copy(mail, code))
            } else setTextViewText(row.time, clock(mail.at))
            setOnClickPendingIntent(row.box, openMail(HubService.MAIL, part.service, mail.id))
        }
    }

    private fun RemoteViews.servers(shot: Snapshot, part: NodePart, short: Boolean) {
        setOnClickPendingIntent(android.R.id.background, activity(Shortcut.SERVERS.intent(context).setData(Uri.parse("norhaven:widget/servers"))))
        head(R.drawable.widget_server, Tone.GOOD, "服务器", trouble(shot, WidgetKind.SERVERS).orEmpty())
        setTextViewText(R.id.big, "${part.online}")
        setTextViewText(R.id.unit, "/ ${part.total} 在线")
        val off = part.offline
        setTextViewText(R.id.info, if (off.isEmpty()) "全部在线" else if (off.size == 1) "${off[0]} 离线" else "${off[0]} 等 ${off.size} 台离线")
        tone(R.id.info, if (off.isEmpty()) Tone.TEXT else Tone.BAD)
        if (!short) setTextViewText(R.id.sub, speeds(part.up, part.down))
    }

    private fun RemoteViews.renew(shot: Snapshot, part: RenewPart, short: Boolean) {
        setOnClickPendingIntent(android.R.id.background, activity(service("renewlet", part.service, "").setData(Uri.parse("norhaven:widget/renew"))))
        head(R.drawable.widget_renew, Tone.WARN, "续费", trouble(shot, WidgetKind.RENEW).orEmpty())
        val (big, unit) = if (hidden) "${part.count}" to "笔" else dueFigure(part.due)
        setTextViewText(R.id.big, big)
        setTextViewText(R.id.unit, unit)
        show(R.id.unit, unit.isNotEmpty())
        setTextViewText(R.id.info, if (hidden) "30 天内要付" else if (part.due == null) "没有要续费的" else "${part.name} · ${part.cost}")
        if (!short) setTextViewText(R.id.sub, if (hidden) "" else part.sum?.let { "30 天内要付 $it" } ?: "30 天内不用付款")
    }

    // ---------- 通知和 Mailpit ----------

    private fun RemoteViews.notices(shot: Snapshot, level: Int, wide: Boolean) {
        setOnClickPendingIntent(android.R.id.background, activity(Shortcut.NOTICES.intent(context).setData(Uri.parse("norhaven:widget/notices"))))
        val count = shot.notices
        head(R.drawable.widget_notice, Tone.CONTROL, "通知", trouble(shot, WidgetKind.NOTICES) ?: if (hidden) "" else if (count > 0) "$count 条新的" else "")
        if (total(hidden || shot.recent.isEmpty(), count, "条新的", if (!hidden) "还没有通知" else if (count == 0) "没有新的" else "点开再看")) return
        val shown = shot.recent.take(entries(level))
        fill(shown.map { notice ->
            entry(notice.title, notice.note, clock(notice.at), notice.unread, wide).apply {
                if (notice.alert && notice.unread) tone(R.id.name, Tone.BAD)
                setOnClickPendingIntent(R.id.entry, activity(Intent(context, MainActivity::class.java).setData(Uri.parse("norhaven:widget/notice/${notice.id}")).putExtra(EXTRA_NOTICE, notice.id)))
            }
        }, entries(level))
    }

    private fun RemoteViews.pit(shot: Snapshot, part: MailPart, level: Int, wide: Boolean) {
        setOnClickPendingIntent(android.R.id.background, openMail("mailpit", part.service, ""))
        val lines = part.shown(now)
        head(R.drawable.widget_pit, Tone.WARN, "Mailpit", trouble(shot, WidgetKind.PIT) ?: if (hidden || lines.isEmpty()) "" else if (part.unread > 0) "${part.unread} ${if (wide) "封未读" else "未读"}" else "没有未读")
        val codes = part.codes(now).size
        if (total(hidden || lines.isEmpty(), part.unread, "封未读", if (codes > 0) "$codes 个新验证码" else if (lines.isEmpty()) "还没有收到邮件" else "没有新验证码")) return
        val fresh = part.codes(now).toSet()
        fill(lines.take(entries(level)).map { mail ->
            entry(mail.sender, if (wide && mail.to.isNotEmpty()) "${mail.subject} · ${mail.to}" else mail.subject, clock(mail.at), mail.unread, wide, mail.takeIf { it in fresh }).apply { setOnClickPendingIntent(R.id.entry, openMail("mailpit", mail.service, mail.id)) }
        }, entries(level))
    }

    /** 不列内容，只写一个数；返回是否这样显示。 */
    private fun RemoteViews.total(on: Boolean, count: Int, unit: String, hint: String): Boolean {
        show(R.id.count, on)
        show(R.id.list, !on)
        if (!on) return false
        show(R.id.count_line, hidden)
        setTextViewText(R.id.big, "$count")
        setTextViewText(R.id.unit, unit)
        setTextViewText(R.id.hint, hint)
        return true
    }

    private fun entry(name: String, note: String, time: String, unread: Boolean, wide: Boolean, code: MailLine? = null) = RemoteViews(context.packageName, R.layout.widget_entry).apply {
        setTextViewText(R.id.name, name)
        setTextViewText(R.id.note, note)
        setTextViewText(R.id.time, time)
        tone(R.id.name, Tone.TEXT)
        tone(R.id.note, Tone.SOFT)
        tone(R.id.time, Tone.SOFT)
        tone(R.id.unread, Tone.CONTROL, "setColorFilter")
        show(R.id.note, note.isNotEmpty())
        show(R.id.time, code == null)
        show(R.id.unread, code == null && unread)
        show(R.id.pill, code != null)
        val text = code?.code ?: return@apply
        paint.pill(this, R.id.pill)
        setTextViewText(R.id.pill, if (wide) "复制 ${prettyCode(text)}" else prettyCode(text))
        setContentDescription(R.id.pill, "复制验证码 $text")
        setOnClickPendingIntent(R.id.pill, copy(code, text))
    }

    /** 桌面会在原来的内容上接着加，先清空；不够 [rows] 行时用空行占住下面。 */
    private fun RemoteViews.fill(entries: List<RemoteViews>, rows: Int) {
        removeAllViews(R.id.list)
        entries.forEach { addView(R.id.list, it) }
        repeat(rows - entries.size) { addView(R.id.list, RemoteViews(context.packageName, R.layout.widget_blank)) }
    }

    /** 最矮时字又放大了，只放得下一条。 */
    private fun entries(level: Int) = if (level == 0 && context.resources.configuration.fontScale > 1.1f) 1 else ENTRY_ROWS[level]

    // ---------- 验证码和快捷操作 ----------

    private fun RemoteViews.code(shot: Snapshot, low: Boolean) {
        show(R.id.from, !low)
        show(R.id.hint, !low || hidden)
        show(R.id.title, !low || !hidden)
        val codes = shot.codes(now)
        val mail = codes.firstOrNull()
        val shown = mail?.code != null && !hidden
        show(R.id.found, shown)
        show(R.id.count, !shown)
        icon(R.drawable.widget_code, Tone.CODE)
        val from = mail ?: listOfNotNull(shot.mail, shot.pit).first().let { part -> MailLine("", "", "", false, null, null, part.service) }
        setOnClickPendingIntent(android.R.id.background, if (shown) copy(mail, mail.code) else openMail(if (from.service == shot.mail?.service) HubService.MAIL else "mailpit", from.service, from.id))
        setTextViewText(R.id.hint, if (codes.isNotEmpty()) "${codes.size} 个新的，点开看" else shot.problem ?: "最近一小时没有")
        if (!shown) return setContentDescription(android.R.id.background, null)
        setTextViewText(R.id.big, prettyCode(mail.code))
        setTextViewText(R.id.note, "${mail.sender} · ${clock(mail.at)}")
        setContentDescription(android.R.id.background, "复制验证码 ${mail.code}，来自${mail.sender}")
    }

    private fun RemoteViews.actions(shot: Snapshot, picks: List<Pick>, low: Boolean) {
        setOnClickPendingIntent(android.R.id.background, open())
        val chosen = picks.filter { pick -> pick.key.startsWith(QuickAction.SCRIPT) || QuickAction.entries.firstOrNull { it.name == pick.key }?.usable(shot.added.keys) == true }.ifEmpty { QuickAction.usual(shot.added.keys) }
        BUTTONS.forEachIndexed { index, (box, sign, text) ->
            val pick = chosen.getOrNull(index)
            show(box, pick != null)
            if (pick == null) return@forEachIndexed
            val action = QuickAction.entries.firstOrNull { it.name == pick.key }
            setTextViewText(text, action?.label ?: pick.name)
            show(text, !low)
            setContentDescription(box, action?.label ?: pick.name)
            // 脚本用它自己的图标和颜色，还没读到时和别的按钮一样。
            val look = if (action == null) shot.looks[pick.key.removePrefix(QuickAction.SCRIPT)] else null
            val own = widgetSign(context, look)
            if (own == null) {
                setImageViewResource(sign, action?.icon ?: R.drawable.widget_script)
                tone(sign, Tone.CONTROL, "setColorFilter")
            } else {
                setImageViewBitmap(sign, own.image)
                // 表情和图片用它本来的颜色；桌面会接着原来的改，透明的滤色等于没有。
                paint.pair(this, sign, "setColorFilter", own.ink?.first ?: 0, own.ink?.second ?: 0)
            }
            setOnClickPendingIntent(box, activity(intent(action, pick, shot).setData(Uri.parse("norhaven:widget/action/${pick.key}"))))
        }
    }

    private fun intent(action: QuickAction?, pick: Pick, shot: Snapshot): Intent {
        fun module(kind: String) = service(kind, shot.added[kind].orEmpty(), "")
        return when (action) {
            null -> service(Module.SCRIPT, pick.key.removePrefix(QuickAction.SCRIPT), pick.name)
            QuickAction.CODE -> Shortcut.CODE.intent(context)
            QuickAction.UNREAD -> Shortcut.UNREAD.intent(context)
            QuickAction.WRITE -> service(HubService.MAIL, shot.added[HubService.MAIL].orEmpty(), WRITE)
            QuickAction.SERVERS -> Shortcut.SERVERS.intent(context)
            QuickAction.NOTICES -> Shortcut.NOTICES.intent(context)
            QuickAction.PIT -> module("mailpit")
            QuickAction.SITES -> module("npm")
            QuickAction.FLOW -> module("substore")
            QuickAction.RENEW -> module("renewlet")
        }
    }

    // ---------- 节点 ----------

    private fun RemoteViews.trends(shot: Snapshot, nodes: List<Pair<NodeState, LineState?>>, rows: Int, wide: Boolean) {
        setOnClickPendingIntent(android.R.id.background, activity(Shortcut.SERVERS.intent(context).setData(Uri.parse("norhaven:widget/servers"))))
        head(R.drawable.widget_trend, Tone.GOOD, "节点", trouble(shot, WidgetKind.TREND) ?: "1 小时")
        total(false, 0, "", "")
        fill(nodes.map { (node, line) ->
            RemoteViews(context.packageName, R.layout.widget_line).apply {
                setTextViewText(R.id.name, node.name)
                tone(R.id.name, if (node.online) Tone.TEXT else Tone.BAD)
                setTextViewText(R.id.value, delay(node, line))
                tone(R.id.value, delayTone(node, line, Tone.SOFT))
                graph(node, line, if (wide) 320 else 146, 14)
                setOnClickPendingIntent(R.id.entry, openNode(node))
            }
        }, rows)
    }

    private fun RemoteViews.trend(shot: Snapshot, node: NodeState, line: LineState?, wide: Boolean) {
        setOnClickPendingIntent(android.R.id.background, openNode(node))
        head(R.drawable.widget_trend, Tone.GOOD, node.name, trouble(shot, WidgetKind.TREND) ?: "1 小时")
        val text = delay(node, line)
        setTextViewText(R.id.big, text.removeSuffix(" ms"))
        tone(R.id.big, delayTone(node, line, Tone.TEXT))
        setTextViewText(R.id.unit, listOfNotNull("ms".takeIf { text.endsWith("ms") }, line?.name?.takeIf { it.isNotEmpty() }).joinToString(" · "))
        graph(node, line, if (wide) 320 else 146, 40)
        setTextViewText(R.id.sub, speeds(node.up, node.down))
    }

    private fun delay(node: NodeState, line: LineState?) = if (!node.online) "离线" else if (line == null) "没有监测" else pingText(line.latest)

    private fun delayTone(node: NodeState, line: LineState?, usual: Tone) = if (!node.online) Tone.BAD else if (line != null && line.latest == null) Tone.WARN else usual

    /** 蓝色和橙色分成两张图，颜色由桌面按深浅上；[width] 和 [height] 是大致的尺寸，图片会拉伸到实际大小。 */
    private fun RemoteViews.graph(node: NodeState, line: LineState?, width: Int, height: Int) {
        val (bars, cut) = drawn.getOrPut(listOf(node.key, line?.id, width, height)) { bars(line, width, height) }
        setImageViewBitmap(R.id.bars, bars)
        tone(R.id.bars, Tone.CONTROL, "setColorFilter")
        show(R.id.cut, cut != null)
        if (cut != null) setImageViewBitmap(R.id.cut, cut)
        tone(R.id.cut, Tone.AMBER, "setColorFilter")
        val known = line?.values.orEmpty().filterNotNull()
        setContentDescription(R.id.graph, if (known.isEmpty()) "最近 1 小时没有数据" else "最近 1 小时最低 ${known.min().roundToInt()}，最高 ${known.max().roundToInt()} 毫秒")
    }

    /** 每 5 分钟一根，最右边是现在；有不通的画在第二张图上。 */
    private fun bars(line: LineState?, width: Int, height: Int): Pair<Bitmap, Bitmap?> {
        val density = context.resources.displayMetrics.density.coerceAtMost(2f)
        val size = (width * density).toInt() to (height * density).toInt()
        val values = line?.values.orEmpty()
        val lost = line?.lost.orEmpty()
        val count = maxOf(values.size, 12)
        val gap = 2 * density
        val wide = (size.first - gap * (count - 1)) / count
        val top = pingTop(values)
        val bars = createBitmap(size.first, size.second)
        val cut = if (lost.any { it > 0 }) createBitmap(size.first, size.second) else null
        val brush = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        repeat(count) { index ->
            val value = values.getOrNull(index)
            val broken = (lost.getOrNull(index) ?: 0.0) > 0
            val tall = if (value != null) (value / top * size.second).toFloat().coerceAtLeast(2 * density) else if (broken) size.second.toFloat() else 1.5f * density
            brush.alpha = if (broken || index == count - 1 && value != null) 255 else if (value == null) 70 else 150
            val left = index * (wide + gap)
            Canvas(if (broken) cut!! else bars).drawRoundRect(left, size.second - tall, left + wide, size.second.toFloat(), density, density, brush)
        }
        return bars to cut
    }

    private fun RemoteViews.node(shot: Snapshot, node: NodeState) {
        setOnClickPendingIntent(android.R.id.background, openNode(node))
        head(R.drawable.widget_server, if (node.online) Tone.GOOD else Tone.BAD, node.name, trouble(shot, WidgetKind.SERVERS) ?: if (node.online) "${node.days} 天" else "离线")
        if (!node.online) tone(R.id.state, Tone.BAD)
        listOf(node.cpu?.div(100), node.ram, node.disk).forEachIndexed { index, share ->
            val (text, meter) = METERS[index]
            setTextViewText(text, if (node.online) percent(share) else "—")
            meter(meter, share.takeIf { node.online } ?: 0.0)
        }
    }

    // ---------- 流量和站点 ----------

    private fun RemoteViews.meter(id: Int, share: Double) {
        setInt(id, "setImageLevel", (share.coerceIn(0.0, 1.0) * 10_000).toInt())
        tone(id, if (share >= 0.95) Tone.BAD else if (share >= 0.85) Tone.AMBER else Tone.CONTROL, "setColorFilter")
    }

    private fun RemoteViews.flow(shot: Snapshot, flow: FlowLine) {
        setOnClickPendingIntent(android.R.id.background, activity(service("substore", flow.key.substringBefore('/'), "").setData(Uri.parse("norhaven:widget/flow/${flow.key}"))))
        head(R.drawable.widget_flow, Tone.CONTROL, flow.name, trouble(shot, WidgetKind.FLOW).orEmpty())
        val left = byteText(flow.left.toDouble())
        val share = flow.used.toDouble() / flow.total.coerceAtLeast(1)
        setTextViewText(R.id.big, left.substringBefore(' '))
        tone(R.id.big, if (share >= 0.95) Tone.BAD else Tone.TEXT)
        setTextViewText(R.id.unit, "${left.substringAfter(' ')} 剩余")
        meter(R.id.meter1, share)
        setTextViewText(R.id.info, "已用 ${usageText(flow.used, flow.total)}")
        val reset = flow.reset?.takeIf { !it.isBefore(today) }
        setTextViewText(R.id.sub, if (reset != null) "${nearText(reset, today)}重置" else flow.expires?.let { "${dateText(it, now)}到期" }.orEmpty())
    }

    private fun RemoteViews.sites(shot: Snapshot, part: SitePart) {
        setOnClickPendingIntent(android.R.id.background, activity(service("npm", part.service, "").setData(Uri.parse("norhaven:widget/sites"))))
        head(R.drawable.widget_site, Tone.CONTROL, "站点", trouble(shot, WidgetKind.SITES).orEmpty())
        setTextViewText(R.id.big, "${part.running}")
        setTextViewText(R.id.unit, "个在用")
        val broken = part.broken
        setTextViewText(R.id.issue1, broken.firstOrNull() ?: "配置都正常")
        setTextViewText(R.id.note1, if (broken.size > 1) "等 ${broken.size} 个出错" else if (broken.isNotEmpty()) "出错" else "")
        tone(R.id.dot1, if (broken.isEmpty()) Tone.GOOD else Tone.BAD, "setColorFilter")
        val cert = part.certs.firstOrNull()
        val days = cert?.expires?.let { Math.floorDiv(Duration.between(now, it).seconds, 86_400L) }
        val near = days != null && days < Snapshot.CERT_DAYS
        show(R.id.row2, cert != null)
        setTextViewText(R.id.issue2, if (near) cert.title else "证书都有效")
        setTextViewText(R.id.note2, if (days == null || !near) "" else if (days < 0) "证书过期" else "证书剩 $days 天")
        tone(R.id.dot2, if (days == null || !near) Tone.GOOD else if (days <= 3) Tone.BAD else Tone.WARN, "setColorFilter")
    }

    private fun speeds(up: Long, down: Long) = "↑ ${speedText(up.toDouble())}  ↓ ${speedText(down.toDouble())}"

    /** 组件不会每分钟更新，写“3 分钟前”很快就不对了，今天的写几点几分。 */
    private fun clock(at: Instant?): String {
        val day = (at ?: return "").atZone(ZoneId.systemDefault())
        return when (day.toLocalDate()) {
            today -> day.format(DateTimeFormatter.ofPattern("HH:mm"))
            today.minusDays(1) -> "昨天"
            else -> shortTime(at, now)
        }
    }

    /** 右上角的提示：显示的是以前的内容时写明。 */
    private fun trouble(shot: Snapshot, kind: WidgetKind): String? = if (shot.problem != null) "连不上" else if (kind in shot.stale) "没有更新" else null

    // ---------- 点按 ----------

    private fun open() = activity(Intent(context, MainActivity::class.java).setData(Uri.parse("norhaven:widget/app")))

    private fun service(kind: String, id: String, mail: String) =
        Intent(context, MainActivity::class.java).putExtra(EXTRA_KIND, kind).putExtra(EXTRA_SERVICE, id).putExtra(EXTRA_MAIL, mail)

    private fun openMail(kind: String, service: String, mail: String) = activity(service(kind, service, mail).setData(Uri.parse("norhaven:widget/mail/$service/$mail")))

    private fun openNode(node: NodeState) = activity(service(Module.KOMARI, node.key.substringBefore('/'), node.key).setData(Uri.parse("norhaven:widget/node/${node.key}")))

    private fun activity(intent: Intent) =
        PendingIntent.getActivity(context, 0, intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun copy(mail: MailLine, code: String) = PendingIntent.getBroadcast(
        context, 0, Intent(context, CopyReceiver::class.java).setData(Uri.parse("norhaven:widget/copy/${mail.service}/${mail.id}")).putExtra(EXTRA_CODE, code),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    // ---------- 外观 ----------

    private fun RemoteViews.show(id: Int, on: Boolean) = setViewVisibility(id, if (on) View.VISIBLE else View.GONE)

    private fun RemoteViews.tone(id: Int, tone: Tone, method: String = "setTextColor") = paint.tone(this, id, tone, method)

    private fun RemoteViews.icon(@DrawableRes icon: Int?, tone: Tone) {
        if (icon != null) setImageViewResource(R.id.icon, icon)
        tone(R.id.icon, tone, "setColorFilter")
    }

    private fun RemoteViews.head(@DrawableRes icon: Int, tone: Tone, title: String, state: String) {
        icon(icon, tone)
        setTextViewText(R.id.title, title)
        setTextViewText(R.id.state, state)
    }

    /** 当前选用的图标，裁成圆角。 */
    private fun logo(): Bitmap {
        val size = (20 * context.resources.displayMetrics.density).toInt()
        val icon = AppIcon.of(Store(context).icon)
        return createBitmap(size, size).also { bitmap ->
            val canvas = Canvas(bitmap)
            canvas.clipPath(Path().apply { addRoundRect(0f, 0f, size.toFloat(), size.toFloat(), size * 0.23f, size * 0.23f, Path.Direction.CW) })
            // 图形四周留有被系统裁掉的边，只画中间部分。
            listOf(icon.tile, icon.mark).forEach { id -> context.getDrawable(id)?.apply { setBounds(-size / 4, -size / 4, size + size / 4, size + size / 4) }?.draw(canvas) }
        }
    }

    private class Line(val title: String, val note: String, val tone: Tone)
    private class Figure(val value: String, val unit: String, val label: String, val bad: Boolean = false)
    private class MailRow(val box: Int, val circle: Int, val letter: Int, val sender: Int, val subject: Int, val code: Int, val time: Int, val unread: Int)

    /** 同一根柱状图在几种大小里共用一张图片，免得内容太大桌面收不下。 */
    private val drawn = HashMap<List<Any?>, Pair<Bitmap, Bitmap?>>()

    companion object {
        /** 没有选过节点时，“节点走势”最多显示几个。 */
        const val USUAL_NODES = 6

        /** 打开“写邮件”时，代替邮件编号。 */
        const val WRITE = "write"
        private val ENTRY_ROWS = listOf(2, 3, 5, 7)
        private val LINE_ROWS = listOf(2, 3, 5, 6)
        private val METERS = listOf(R.id.share1 to R.id.meter1, R.id.share2 to R.id.meter2, R.id.share3 to R.id.meter3)
        private val BUTTONS = listOf(
            Triple(R.id.button1, R.id.sign1, R.id.act1), Triple(R.id.button2, R.id.sign2, R.id.act2), Triple(R.id.button3, R.id.sign3, R.id.act3),
            Triple(R.id.button4, R.id.sign4, R.id.act4), Triple(R.id.button5, R.id.sign5, R.id.act5),
        )
        private val FIGURES = listOf(
            listOf(R.id.figure1, R.id.value1, R.id.unit1, R.id.label1), listOf(R.id.figure2, R.id.value2, R.id.unit2, R.id.label2),
            listOf(R.id.figure3, R.id.value3, R.id.unit3, R.id.label3), listOf(R.id.figure4, R.id.value4, R.id.unit4, R.id.label4),
        )
        private val MAILS = listOf(
            MailRow(R.id.mail1, R.id.circle1, R.id.letter1, R.id.sender1, R.id.subject1, R.id.code1, R.id.time1, R.id.unread1),
            MailRow(R.id.mail2, R.id.circle2, R.id.letter2, R.id.sender2, R.id.subject2, R.id.code2, R.id.time2, R.id.unread2),
        )
    }
}
