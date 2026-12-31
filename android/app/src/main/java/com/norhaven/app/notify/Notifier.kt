package com.norhaven.app.notify

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.norhaven.app.MainActivity
import com.norhaven.app.Transfer
import com.norhaven.app.TransferState
import com.norhaven.app.Module
import com.norhaven.app.AppIcon
import com.norhaven.app.R
import com.norhaven.app.data.About
import com.norhaven.app.data.Notice
import com.norhaven.app.data.NoticeMail
import com.norhaven.app.data.Store
import com.norhaven.app.data.isNight
import com.norhaven.app.data.prettyCode
import com.norhaven.app.data.splitMark
import java.time.Instant
import java.time.LocalTime

const val EXTRA_CODE = "code"
const val EXTRA_NOTICE = "notice"

/** 新邮件：在哪种、哪个服务里，以及它的编号。 */
const val EXTRA_KIND = "kind"
const val EXTRA_SERVICE = "service"
const val EXTRA_MAIL = "mail"

/** 从通知上点了脚本的哪个按钮；打开 App 后再执行。 */
const val EXTRA_BUTTON = "button"

/** 打开总览。 */
const val EXTRA_HOME = "home"

/** 打开网盘的传输页。 */
const val EXTRA_TRANSFERS = "transfers"

/** 复制到剪贴板；[secret] 为真时系统预览里不显示内容。 */
fun copyText(context: Context, text: String, secret: Boolean = false) {
    val clip = ClipData.newPlainText("Norhaven", text)
    if (secret) {
        clip.description.extras = PersistableBundle().apply {
            // 常量自安卓 13 提供，旧系统会忽略。
            @SuppressLint("InlinedApi")
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
}

object Notifier {
    const val KEEP_ALIVE_ID = 1
    private const val SIGNED_OUT_ID = 2
    const val TRANSFER_ID = 5
    const val TRANSFERRED_ID = 6
    private const val NOTICE_SUMMARY_ID = 4
    private const val NOTICE_TAG = "notice"
    private const val SAMPLE = Int.MAX_VALUE.toLong()
    private const val MAIL = "mail"
    private const val ALERT = "alert"
    private const val NOTICE = "notice"
    private const val QUIET = "notice-quiet"
    private const val KEEP_ALIVE = "keep-alive"
    private const val TRANSFER = "transfer"

    fun createChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(MAIL, "新邮件", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "收到新邮件和验证码时提醒"
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(ALERT, "告警", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "节点离线、服务连不上等需要尽快处理的情况"
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(NOTICE, "普通通知", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "脚本和其他软件发来的通知"
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(QUIET, "静音通知", NotificationManager.IMPORTANCE_LOW).apply {
                description = "设为静音的来源，以及夜间静音时收到的通知"
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(KEEP_ALIVE, "保持连接", NotificationManager.IMPORTANCE_MIN).apply {
                description = "系统要求后台连接时显示的常驻通知，可以在这里隐藏"
                setShowBadge(false)
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(TRANSFER, "上传和下载", NotificationManager.IMPORTANCE_LOW).apply {
                description = "网盘正在传的文件和进度"
                setShowBadge(false)
            }
        )
    }

    private fun transfers(context: Context) = NotificationCompat.Builder(context, TRANSFER)
        .setSmallIcon(icon(context))
        .setSilent(true)
        .setContentIntent(activity(context) { setData(Uri.parse("norhaven:transfers")).putExtra(EXTRA_TRANSFERS, true) })

    /** 正在传的文件；锁屏上不写文件名。 */
    fun transfer(context: Context, live: List<Transfer>): Notification {
        val now = live.lastOrNull { it.state != TransferState.WAITING } ?: live.lastOrNull()
        val title = if (now == null) "正在准备" else "正在${if (now.up) "上传" else "下载"}${if (live.size > 1) "，还有 ${live.size - 1} 个" else ""}"
        return transfers(context)
            .setContentTitle(title)
            .setContentText(now?.name)
            .setProgress(100, ((now?.share ?: 0.0) * 100).toInt(), now == null || now.share == 0.0)
            .setOngoing(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, if (live.size > 1) "全部取消" else "取消", PendingIntent.getService(context, 0, TransferService.cancelIntent(context), PendingIntent.FLAG_IMMUTABLE))
            .build()
    }

    @SuppressLint("MissingPermission")
    fun showTransfer(context: Context, live: List<Transfer>) {
        val manager = NotificationManagerCompat.from(context)
        if (live.isNotEmpty() && manager.areNotificationsEnabled()) manager.notify(TRANSFER_ID, transfer(context, live))
    }

    /** App 不在屏幕上时，传完说一声。 */
    @SuppressLint("MissingPermission")
    fun showTransferred(context: Context, items: List<Transfer>) {
        val manager = NotificationManagerCompat.from(context)
        if (items.isEmpty() || !manager.areNotificationsEnabled()) return
        val failed = items.count { it.state == TransferState.FAILED }
        manager.notify(TRANSFERRED_ID, transfers(context).setContentTitle(if (failed > 0) "$failed 个文件没有传成" else "${items.size} 个文件传好了").setAutoCancel(true).build())
    }

    fun keepAlive(context: Context, online: Boolean): Notification = NotificationCompat.Builder(context, KEEP_ALIVE)
        .setSmallIcon(icon(context))
        .setContentTitle(if (online) "正在等待新消息" else "正在连接服务器")
        .setContentIntent(open(context, null))
        .setOngoing(true)
        .setSilent(true)
        .setShowWhen(false)
        .setPriority(NotificationCompat.PRIORITY_MIN)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
        .build()

    /** 新邮件的提醒；提醒方式跟着它的来源，编号用通知的编号。 */
    fun mail(context: Context, from: Notice, codeOnLockScreen: Boolean, island: Boolean = canUseIsland(context)): Notification {
        val mail = Push.mailOf(from.id, from.title, from.body, from.mail?.code).copy(at = from.at)
        val title = mail.code?.let { "验证码 ${prettyCode(it)}" } ?: mail.sender
        val line = if (mail.code != null) "${mail.sender} · ${mail.subject}" else mail.subject
        val channel = channelOf(from)
        val builder = NotificationCompat.Builder(context, channel)
            .setSmallIcon(icon(context))
            .setColor(0xFFC2541F.toInt())
            .setContentTitle(title)
            .setContentText(line)
            .setStyle(NotificationCompat.BigTextStyle().bigText("$line\n发给 ${mail.recipient}"))
            .setWhen(mail.at?.toEpochMilli() ?: System.currentTimeMillis())
            .setShowWhen(true)
            .setPriority(if (channel == QUIET) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_HIGH)
            .setSilent(paused(context))
            .setCategory(NotificationCompat.CATEGORY_EMAIL)
            .setGroup(NOTICE)
            .setAutoCancel(true)
            .setSubText(from.source)
            .setContentIntent(openMail(context, from))
        if (codeOnLockScreen) {
            builder.setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        } else {
            builder.setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(
                NotificationCompat.Builder(context, channel)
                    .setSmallIcon(icon(context))
                    .setContentTitle(if (mail.code != null) "收到新验证码" else "收到新邮件")
                    .setContentText("解锁后查看")
                    .build()
            )
        }
        if (mail.code != null) {
            if (island && !paused(context)) {
                // 安卓 16 的实时通知：状态栏胶囊里直接显示验证码，各品牌的“岛”也使用这个接口。
                builder.setOngoing(true).setRequestPromotedOngoing(true)
                    .setShortCriticalText(if (codeOnLockScreen) prettyCode(mail.code) else "验证码")
            }
            val copy = Intent(context, CopyReceiver::class.java)
                .setData(Uri.parse("norhaven:copy/${from.id}"))
                .putExtra(EXTRA_CODE, mail.code)
                .putExtra(EXTRA_NOTICE, from.id)
            builder.addAction(
                NotificationCompat.Action.Builder(
                    0,
                    "复制验证码",
                    PendingIntent.getBroadcast(context, 0, copy, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE),
                ).setAuthenticationRequired(!codeOnLockScreen).build()
            )
        }
        return builder.build()
    }

    @SuppressLint("MissingPermission")
    fun showNotices(context: Context, notices: List<Notice>) {
        val manager = NotificationManagerCompat.from(context)
        if (notices.isEmpty() || !manager.areNotificationsEnabled()) return
        notices.forEach {
            manager.notify(NOTICE_TAG, it.id.toInt(), notice(context, it))
            if (it.mail?.code != null && canUseIsland(context)) IslandReceiver.schedule(context, it.id)
        }
        manager.notify(
            NOTICE_SUMMARY_ID,
            NotificationCompat.Builder(context, QUIET)
                .setSmallIcon(icon(context))
                .setContentTitle("新通知")
                .setGroup(NOTICE)
                .setGroupSummary(true)
                .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
                .setAutoCancel(true)
                .setContentIntent(open(context, null))
                .build()
        )
    }

    /** 静音的来源不响；夜间静音按手机当地时间判断，告警除外。 */
    fun channelOf(notice: Notice, hour: Int = LocalTime.now().hour) = when {
        notice.silent -> QUIET
        notice.alert -> ALERT
        notice.nightMute && isNight(hour) -> QUIET
        notice.mail != null -> MAIL
        else -> NOTICE
    }

    fun notice(context: Context, notice: Notice): Notification {
        if (!notice.mail?.id.isNullOrEmpty()) return mail(context, notice, Store(context).codeOnLockScreen)
        val channel = channelOf(notice)
        return NotificationCompat.Builder(context, channel)
            .setSmallIcon(icon(context))
            .setColor(if (notice.alert) 0xFFDC3F3A.toInt() else 0xFFC2541F.toInt())
            .setContentTitle(notice.title)
            .setContentText(notice.body.ifEmpty { notice.source })
            .setStyle(NotificationCompat.BigTextStyle().bigText(notice.body.ifEmpty { notice.source }))
            .run { expanded(context, notice)?.let { setStyle(NotificationCompat.DecoratedCustomViewStyle()).setCustomBigContentView(it) } ?: this }
            .setSubText(notice.source.takeIf { it != notice.title })
            .setWhen(notice.at?.toEpochMilli() ?: System.currentTimeMillis())
            .setShowWhen(true)
            .setPriority(if (channel == QUIET) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_HIGH)
            .setSilent(paused(context))
            .setGroup(NOTICE)
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(if (notice.mail != null) openMail(context, notice) else open(context, notice.id.takeIf { it != WATCH_ID }))
            .build()
    }

    /** 展开后的样子，两个按钮平分一整行；没有能做的事时返回空，用系统的样式。 */
    internal fun expanded(context: Context, notice: Notice): RemoteViews? {
        val known = "知道了" to NoticeReceiver.known(context, notice)
        val about = notice.about
        val buttons = when {
            notice.actions.isNotEmpty() -> notice.actions.mapIndexed { index, text -> splitMark(text).second.ifEmpty { text } to press(context, notice, index, text) }.let { if (it.size > 1) it else it + known }
            about?.type == About.NODE && notice.alert -> listOf(
                "1 小时内别提醒" to NoticeReceiver.mute(context, notice, about),
                if (about.incident == null) known else "查看" to openPlace(context, notice, Module.INCIDENT, about.service, "${about.incident}"),
            )
            about?.type == About.SITE && notice.alert -> listOf("查看网址" to openPlace(context, notice, "sites", about.service, about.id), known)
            about?.type == About.DOCKER && notice.alert -> listOf("查看" to openPlace(context, notice, "docker", about.service, about.id), known)
            about?.type == About.RULE && notice.alert -> listOf("去看看" to openPlace(context, notice, About.RULE, about.service, about.id), known)
            about?.type == About.BRIEF -> listOf(known, "打开总览" to openHome(context))
            else -> return null
        }
        return RemoteViews(context.packageName, R.layout.notice_big).apply {
            // 标题里的数字已经放在右边，不重复。
            val value = if (about?.type == About.NODE && notice.alert) VALUE.find(notice.title) else null
            setTextViewText(R.id.notice_title, if (value == null) notice.title else notice.title.removeRange(value.range).trim())
            setTextViewText(R.id.notice_value, value?.value.orEmpty().trim())
            setViewVisibility(R.id.notice_value, if (value == null) View.GONE else View.VISIBLE)
            setTextViewText(R.id.notice_body, notice.body)
            setViewVisibility(R.id.notice_body, if (notice.body.isBlank()) View.GONE else View.VISIBLE)
            listOf(R.id.notice_first, R.id.notice_second).zip(buttons).forEach { (id, button) ->
                setTextViewText(id, button.first)
                setOnClickPendingIntent(id, button.second)
            }
        }
    }

    /** 从下拉栏暂停了提醒：照样进通知栏，只是不响、不弹出。 */
    private fun paused(context: Context) = Store(context).pausedUntil() != null

    private val VALUE = Regex(" ?\\d+%$")

    /** 通知栏图标，与选用的桌面图标是同一款。 */
    private fun icon(context: Context) = AppIcon.of(Store(context).icon).logo.notify

    /** 手机支持并允许在状态栏胶囊（岛）上显示。 */
    fun canUseIsland(context: Context) = Store(context).island && islandAllowed(context)

    fun islandAllowed(context: Context) =
        Build.VERSION.SDK_INT >= 36 && NotificationManagerCompat.from(context).canPostPromotedNotifications()

    /** 验证码过了有效时间，从岛上撤下，保留为普通通知。 */
    fun leaveIsland(context: Context, id: Long) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val shown = manager.activeNotifications.firstOrNull { it.tag == NOTICE_TAG && it.id == id.toInt() }?.notification ?: return
        shown.flags = (shown.flags and Notification.FLAG_ONGOING_EVENT.inv()) or Notification.FLAG_ONLY_ALERT_ONCE
        shown.extras.remove(NotificationCompat.EXTRA_REQUEST_PROMOTED_ONGOING)
        manager.notify(NOTICE_TAG, id.toInt(), shown)
    }

    /** 显示一条示例验证码，用来查看通知和岛的效果。 */
    fun showSample(context: Context) = showNotices(context, listOf(
        Notice(
            id = SAMPLE, sourceId = null, source = "示例", kind = "", title = "验证码 640271 · Norhaven", body = "这是一条示例验证码\n发给 你的邮箱", alert = false, unread = true,
            at = Instant.now(), mail = NoticeMail("sample", "", "640271"),
        )
    ))

    @SuppressLint("MissingPermission")
    fun showSignedOut(context: Context) {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return
        manager.notify(
            SIGNED_OUT_ID,
            NotificationCompat.Builder(context, MAIL)
                .setSmallIcon(icon(context))
                .setContentTitle("需要重新登录")
                .setContentText("登录已失效，重新登录后才能继续收到通知")
                .setAutoCancel(true)
                .setContentIntent(open(context, null))
                .build()
        )
    }

    fun noticesAllowed(context: Context, notice: Notice): Boolean {
        val manager = NotificationManagerCompat.from(context)
        return manager.areNotificationsEnabled() && manager.getNotificationChannel(channelOf(notice))?.importance != NotificationManager.IMPORTANCE_NONE
    }

    /** 还留在通知栏里的通知编号。 */
    fun activeNotices(context: Context): Set<Long> =
        context.getSystemService(NotificationManager::class.java).activeNotifications.filter { it.tag == NOTICE_TAG }.mapTo(HashSet()) { it.id.toLong() }

    fun cancelNotice(context: Context, id: Long) {
        NotificationManagerCompat.from(context).cancel(NOTICE_TAG, id.toInt())
        if (activeNotices(context).none { it != id }) NotificationManagerCompat.from(context).cancel(NOTICE_SUMMARY_ID)
    }

    fun cancelNotices(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.activeNotifications.filter { it.tag == NOTICE_TAG }.forEach { manager.cancel(NOTICE_TAG, it.id) }
        manager.cancel(NOTICE_SUMMARY_ID)
    }

    fun cancelAll(context: Context) = NotificationManagerCompat.from(context).cancelAll()

    private fun openMail(context: Context, notice: Notice): PendingIntent =
        if (notice.id == SAMPLE) open(context, null) else openPlace(context, notice, notice.kind, notice.mail?.serviceId, notice.mail?.id)

    /** 打开服务里的一项；[id] 是它的编号。 */
    private fun openPlace(context: Context, notice: Notice, kind: String, service: String?, id: String?) = activity(context) {
        setData(Uri.parse("norhaven:mail/${notice.id}")).putExtra(EXTRA_KIND, kind).putExtra(EXTRA_SERVICE, service).putExtra(EXTRA_MAIL, id)
    }

    /** 脚本的按钮不在通知栏里直接执行，打开 App 后再确认。 */
    private fun press(context: Context, notice: Notice, index: Int, text: String) = activity(context) {
        setData(Uri.parse("norhaven:press/${notice.id}/$index")).putExtra(EXTRA_NOTICE, notice.id).putExtra(EXTRA_BUTTON, text)
    }

    private fun openHome(context: Context) = activity(context) { setData(Uri.parse("norhaven:home")).putExtra(EXTRA_HOME, true) }

    private fun open(context: Context, noticeId: Long?) = activity(context) { if (noticeId != null) setData(Uri.parse("norhaven:notice/$noticeId")).putExtra(EXTRA_NOTICE, noticeId) }

    private fun activity(context: Context, fill: Intent.() -> Unit): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).apply(fill)
        return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }
}
