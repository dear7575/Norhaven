package com.norhaven.app.widget

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Path
import android.net.Uri
import android.os.Build
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.core.graphics.createBitmap
import com.norhaven.app.AppIcon
import com.norhaven.app.MainActivity
import com.norhaven.app.R
import com.norhaven.app.Shortcut
import com.norhaven.app.data.HubService
import com.norhaven.app.data.Store
import com.norhaven.app.data.nearText
import com.norhaven.app.data.prettyCode
import com.norhaven.app.data.shortTime
import com.norhaven.app.data.spanText
import com.norhaven.app.data.speedText
import com.norhaven.app.notify.CopyReceiver
import com.norhaven.app.notify.EXTRA_CODE
import com.norhaven.app.notify.EXTRA_KIND
import com.norhaven.app.notify.EXTRA_MAIL
import com.norhaven.app.notify.EXTRA_SERVICE
import com.norhaven.app.ui.avatarLetter
import com.norhaven.app.ui.avatarTint
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** 按 [snapshot] 画各个组件；[hidden] 时邮件和续费只写数量。 */
class WidgetViews(
    private val context: Context, private val snapshot: Snapshot?, private val signedIn: Boolean, private val ignored: Set<String>,
    private val hidden: Boolean, private val busy: Boolean = false, private val now: Instant = Instant.now(), private val today: LocalDate = LocalDate.now(),
) {
    fun of(kind: WidgetKind, short: Boolean): RemoteViews {
        val shot = snapshot
        val message = when {
            !signedIn -> "登录 Norhaven 后显示"
            shot == null -> "正在读取"
            shot.at == null -> shot.problem ?: "正在读取"
            kind == WidgetKind.MAIL && shot.mail == null -> missing("邮件", kind in shot.stale)
            kind == WidgetKind.SERVERS && shot.nodes == null -> missing("服务器", kind in shot.stale)
            kind == WidgetKind.RENEW && shot.renew == null -> missing("续费", kind in shot.stale)
            else -> null
        }
        if (message != null || shot == null) return RemoteViews(context.packageName, R.layout.widget_wait).apply {
            setTextViewText(R.id.wait, message)
            setOnClickPendingIntent(android.R.id.background, open())
        }
        return RemoteViews(context.packageName, if (short) kind.short else kind.full).apply {
            when (kind) {
                WidgetKind.BOARD -> board(shot, if (short) 1 else 2)
                WidgetKind.MAIL -> mail(shot, shot.mail!!, if (short) 1 else 2)
                WidgetKind.SERVERS -> servers(shot, shot.nodes!!, short)
                WidgetKind.RENEW -> renew(shot, shot.renew!!, short)
            }
        }
    }

    private fun missing(name: String, failed: Boolean) = if (failed) "暂时读不到$name" else "还没有添加${name}模块"

    private fun RemoteViews.board(shot: Snapshot, rows: Int) {
        setOnClickPendingIntent(android.R.id.background, open())
        setOnClickPendingIntent(R.id.sync, Widgets.refreshIntent(context))
        setImageViewBitmap(R.id.logo, logo())
        val updated = shortTime(shot.at, shot.at!!.plusSeconds(3600))
        setTextViewText(R.id.state, if (busy) "正在刷新" else if (shot.problem != null) "" else updated)
        val pending = shot.pending.filter { it.key !in ignored }
        val lines = when {
            shot.problem != null -> listOf(Line(shot.problem, "上次更新 $updated", R.drawable.widget_dot_warn)) + pending.map(::line)
            pending.isEmpty() -> listOf(Line("没有需要处理的事", "", R.drawable.widget_dot_good))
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
            setImageViewResource(dot, line.dot)
        }
        val figures = listOfNotNull(
            shot.mail?.let { Figure("${it.unread}", "", "未读邮件") },
            Figure("${shot.notices}", "", "新通知"),
            shot.nodes?.let { Figure("${it.online}", "/ ${it.total}", "服务器在线", it.online < it.total) },
            shot.renew?.let { part -> dueFigure(part.due).let { Figure(it.first, it.second, "下次续费") } },
        )
        FIGURES.forEachIndexed { index, (box, value, unit, label) ->
            val figure = figures.getOrNull(index)
            show(box, figure != null)
            if (figure == null) return@forEachIndexed
            setTextViewText(value, figure.value)
            color(value, if (figure.bad) R.color.widget_bad else R.color.widget_text)
            setTextViewText(unit, figure.unit)
            show(unit, figure.unit.isNotEmpty())
            setTextViewText(label, figure.label)
        }
    }

    private fun line(item: PendingLine) = Line(
        item.title, item.since?.let { spanText(Duration.between(it, now)) } ?: item.note, if (item.bad) R.drawable.widget_dot_bad else R.drawable.widget_dot_warn,
    )

    /** 例如“12”和“天后”，近的写成“后天”。 */
    private fun dueFigure(due: LocalDate?): Pair<String, String> {
        val left = ChronoUnit.DAYS.between(today, due ?: return "没有" to "")
        return if (left < 0) "${-left}" to "天前到期" else if (left <= 2) nearText(due, today) to "" else "$left" to "天后"
    }

    private fun RemoteViews.mail(shot: Snapshot, part: MailPart, rows: Int) {
        setOnClickPendingIntent(android.R.id.background, openMail(part.service, ""))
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
            if (index == 1) show(R.id.line, mail != null)
            if (mail == null) return@forEachIndexed
            val (light, dark) = avatarTint(mail.sender)
            setTextViewText(row.letter, avatarLetter(mail.sender))
            color(row.letter, "setTextColor", light.second, dark.second)
            color(row.circle, "setColorFilter", light.first, dark.first)
            setTextViewText(row.sender, mail.sender)
            setTextViewText(row.subject, mail.subject)
            val code = mail.code?.takeIf { mail in fresh }
            show(row.code, code != null)
            show(row.time, code == null)
            show(row.unread, code == null && mail.unread)
            if (code != null) {
                setTextViewText(row.code, "复制 ${prettyCode(code)}")
                setContentDescription(row.code, "复制验证码 $code")
                setOnClickPendingIntent(row.code, copy(mail.id, code))
            } else setTextViewText(row.time, shortTime(mail.at, now))
            setOnClickPendingIntent(row.box, openMail(part.service, "${mail.id}"))
        }
    }

    private fun RemoteViews.servers(shot: Snapshot, part: NodePart, short: Boolean) {
        setOnClickPendingIntent(android.R.id.background, activity(Shortcut.SERVERS.intent(context).setData(Uri.parse("norhaven:widget/servers"))))
        setImageViewResource(R.id.icon, R.drawable.widget_server)
        setTextViewText(R.id.title, "服务器")
        setTextViewText(R.id.state, trouble(shot, WidgetKind.SERVERS).orEmpty())
        setTextViewText(R.id.big, "${part.online}")
        setTextViewText(R.id.unit, "/ ${part.total} 在线")
        val off = part.offline
        setTextViewText(R.id.info, if (off.isEmpty()) "全部在线" else if (off.size == 1) "${off[0]} 离线" else "${off[0]} 等 ${off.size} 台离线")
        color(R.id.info, if (off.isEmpty()) R.color.widget_text else R.color.widget_bad)
        if (!short) setTextViewText(R.id.sub, "↑ ${speedText(part.up.toDouble())}  ↓ ${speedText(part.down.toDouble())}")
    }

    private fun RemoteViews.renew(shot: Snapshot, part: RenewPart, short: Boolean) {
        setOnClickPendingIntent(android.R.id.background, activity(service("renewlet", part.service, "").setData(Uri.parse("norhaven:widget/renew"))))
        setImageViewResource(R.id.icon, R.drawable.widget_renew)
        setTextViewText(R.id.title, "续费")
        setTextViewText(R.id.state, trouble(shot, WidgetKind.RENEW).orEmpty())
        color(R.id.info, R.color.widget_text)
        val (big, unit) = if (hidden) "${part.count}" to "笔" else dueFigure(part.due)
        setTextViewText(R.id.big, big)
        setTextViewText(R.id.unit, unit)
        show(R.id.unit, unit.isNotEmpty())
        setTextViewText(R.id.info, if (hidden) "30 天内要付" else if (part.due == null) "没有要续费的" else "${part.name} · ${part.cost}")
        if (!short) setTextViewText(R.id.sub, if (hidden) "" else part.sum?.let { "30 天内要付 $it" } ?: "30 天内不用付款")
    }

    /** 右上角的提示：显示的是以前的内容时写明。 */
    private fun trouble(shot: Snapshot, kind: WidgetKind): String? = if (shot.problem != null) "连不上" else if (kind in shot.stale) "没有更新" else null

    // ---------- 点按 ----------

    private fun open() = activity(Intent(context, MainActivity::class.java).setData(Uri.parse("norhaven:widget/app")))

    private fun service(kind: String, id: String, mail: String) =
        Intent(context, MainActivity::class.java).putExtra(EXTRA_KIND, kind).putExtra(EXTRA_SERVICE, id).putExtra(EXTRA_MAIL, mail)

    private fun openMail(service: String, mail: String) = activity(service(HubService.MAIL, service, mail).setData(Uri.parse("norhaven:widget/mail/$mail")))

    private fun activity(intent: Intent) =
        PendingIntent.getActivity(context, 0, intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun copy(mail: Long, code: String) = PendingIntent.getBroadcast(
        context, 0, Intent(context, CopyReceiver::class.java).setData(Uri.parse("norhaven:widget/copy/$mail")).putExtra(EXTRA_CODE, code),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    // ---------- 外观 ----------

    private fun RemoteViews.show(id: Int, on: Boolean) = setViewVisibility(id, if (on) View.VISIBLE else View.GONE)

    /** 安卓 12 起由桌面按深浅选颜色，切换时不用等下次更新。 */
    private fun RemoteViews.color(id: Int, @ColorRes color: Int) {
        if (Build.VERSION.SDK_INT >= 31) setColor(id, "setTextColor", color) else setTextColor(id, context.getColor(color))
    }

    private fun RemoteViews.color(id: Int, method: String, light: Int, dark: Int) {
        val night = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        if (Build.VERSION.SDK_INT >= 31) setColorInt(id, method, light, dark) else setInt(id, method, if (night) dark else light)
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

    private class Line(val title: String, val note: String, @param:DrawableRes val dot: Int)
    private class Figure(val value: String, val unit: String, val label: String, val bad: Boolean = false)
    private class MailRow(val box: Int, val circle: Int, val letter: Int, val sender: Int, val subject: Int, val code: Int, val time: Int, val unread: Int)

    private companion object {
        val FIGURES = listOf(
            listOf(R.id.figure1, R.id.value1, R.id.unit1, R.id.label1), listOf(R.id.figure2, R.id.value2, R.id.unit2, R.id.label2),
            listOf(R.id.figure3, R.id.value3, R.id.unit3, R.id.label3), listOf(R.id.figure4, R.id.value4, R.id.unit4, R.id.label4),
        )
        val MAILS = listOf(
            MailRow(R.id.mail1, R.id.circle1, R.id.letter1, R.id.sender1, R.id.subject1, R.id.code1, R.id.time1, R.id.unread1),
            MailRow(R.id.mail2, R.id.circle2, R.id.letter2, R.id.sender2, R.id.subject2, R.id.code2, R.id.time2, R.id.unread2),
        )
    }
}
