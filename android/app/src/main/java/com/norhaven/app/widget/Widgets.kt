package com.norhaven.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.SizeF
import android.widget.RemoteViews
import androidx.annotation.DrawableRes
import androidx.annotation.LayoutRes
import com.norhaven.app.R
import com.norhaven.app.data.Api
import com.norhaven.app.data.Store
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/** 桌面组件；高度不到 [tall] 时改用 [short] 布局，少显示一行。 */
enum class WidgetKind(
    val label: String, val note: String, val size: String, @param:DrawableRes val icon: Int, val provider: Class<out Widget>,
    @param:LayoutRes val full: Int, @param:LayoutRes val short: Int, val tall: Float, val width: Float,
) {
    BOARD("总览", "要处理的事和四个数字", "4×2", 0, BoardWidget::class.java, R.layout.widget_board, R.layout.widget_board_short, 158f, 250f),
    MAIL("邮件", "验证码和最近的邮件", "4×2", R.drawable.widget_mail, MailWidget::class.java, R.layout.widget_mail, R.layout.widget_mail_short, 142f, 250f),
    SERVERS("服务器", "在线数和离线的节点", "2×2", R.drawable.widget_server, ServerWidget::class.java, R.layout.widget_small, R.layout.widget_small_short, 134f, 110f),
    RENEW("续费", "最近一笔和 30 天合计", "2×2", R.drawable.widget_renew, RenewWidget::class.java, R.layout.widget_small, R.layout.widget_small_short, 134f, 110f),
}

/** 读取内容并画到桌面上。桌面上没有组件时什么都不做。 */
object Widgets {
    const val REFRESH = "com.norhaven.app.WIDGET_REFRESH"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private val wanted = AtomicInteger()
    private var done = 0

    private fun ids(context: Context, kind: WidgetKind): IntArray =
        AppWidgetManager.getInstance(context)?.getAppWidgetIds(ComponentName(context, kind.provider)) ?: IntArray(0)

    fun placed(context: Context): Set<WidgetKind> = WidgetKind.entries.filterTo(HashSet()) { ids(context, it).isNotEmpty() }

    /** 在后台读取并重画。 */
    fun refresh(context: Context): Job = context.applicationContext.let { app -> scope.launch { update(app) } }

    /** 只用已有内容重画，例如改了设置。 */
    fun redraw(context: Context): Job = context.applicationContext.let { app -> scope.launch { draw(app) } }

    /** 同时来的几次请求只读一次，但开始读以后才来的会再读一次。 */
    suspend fun update(context: Context) {
        val mine = wanted.incrementAndGet()
        lock.withLock {
            if (done >= mine) return
            done = wanted.get()
            val kinds = placed(context).ifEmpty { return }
            val store = Store(context)
            val session = store.session()
            if (session != null) {
                val next = Snapshot.read(Api(session), store.widgets?.let(Snapshot::of), kinds)
                // 读取期间退出登录或换了服务器时，不能再存下来。
                if (store.session() == session) store.widgets = next.save()
            }
            draw(context)
        }
    }

    fun draw(context: Context, busy: Boolean = false) {
        val placed = placed(context).ifEmpty { return }
        val manager = AppWidgetManager.getInstance(context)
        val store = Store(context)
        val signedIn = store.session() != null
        val views = WidgetViews(context, if (signedIn) store.widgets?.let(Snapshot::of) else null, signedIn, store.ignored, store.widgetPrivate, busy)
        // 字放大后每行更高，要更高才放得下两行。
        val scale = context.resources.configuration.fontScale.coerceAtLeast(1f)
        for (kind in placed) ids(context, kind).forEach { id ->
            manager.updateAppWidget(
                id,
                if (Build.VERSION.SDK_INT >= 31) RemoteViews(mapOf(SizeF(kind.width * 0.7f, 60f) to views.of(kind, true), SizeF(kind.width * 0.7f, kind.tall * scale) to views.of(kind, false)))
                else views.of(kind, manager.getAppWidgetOptions(id).getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0) < kind.tall * scale),
            )
        }
    }

    fun canAdd(context: Context) = AppWidgetManager.getInstance(context)?.isRequestPinAppWidgetSupported == true

    /** 请桌面添加一个，由桌面弹窗确认；桌面拒绝时返回假。 */
    fun add(context: Context, kind: WidgetKind): Boolean =
        runCatching { AppWidgetManager.getInstance(context).requestPinAppWidget(ComponentName(context, kind.provider), null, null) }.getOrDefault(false)

    fun refreshIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context, 0, Intent(context, BoardWidget::class.java).setAction(REFRESH), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** 系统给广播的时间有限，超时就留着原来的内容。 */
    internal fun load(context: Context, finish: () -> Unit) {
        val app = context.applicationContext
        scope.launch {
            try {
                // 太慢时也要去掉“正在刷新”。
                withTimeoutOrNull(25_000) { update(app) } ?: draw(app)
            } finally {
                finish()
            }
        }
    }
}

sealed class Widget : AppWidgetProvider() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Widgets.REFRESH) return super.onReceive(context, intent)
        Widgets.draw(context, busy = true)
        load(context)
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        Widgets.draw(context)
        load(context)
    }

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: android.os.Bundle) {
        // 安卓 12 起由系统按大小挑选布局。
        if (Build.VERSION.SDK_INT < 31) Widgets.draw(context)
    }

    private fun load(context: Context) {
        val pending: PendingResult? = goAsync()
        Widgets.load(context) { pending?.finish() }
    }
}

class BoardWidget : Widget()
class MailWidget : Widget()
class ServerWidget : Widget()
class RenewWidget : Widget()
