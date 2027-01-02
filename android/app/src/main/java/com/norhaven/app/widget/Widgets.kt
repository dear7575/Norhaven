package com.norhaven.app.widget

import com.norhaven.app.Pictures
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.util.SizeF
import android.widget.RemoteViews
import androidx.annotation.DrawableRes
import androidx.annotation.LayoutRes
import com.norhaven.app.R
import com.norhaven.app.data.Api
import com.norhaven.app.data.HubService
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

/**
 * 桌面组件。高度每过 [steps] 里的一档就多显示一些，最矮时用 [short] 布局；[spread] 的拉宽后写得更全；
 * [choose] 的可以选显示哪个节点、订阅或按钮。
 */
enum class WidgetKind(
    val label: String, val note: String, val size: String, @param:DrawableRes val icon: Int, val provider: Class<out Widget>,
    @param:LayoutRes val full: Int, @param:LayoutRes val short: Int, val steps: List<Float>, val width: Float, val spread: Boolean = false, val choose: Boolean = false,
) {
    BOARD("总览", "要处理的事和四个数字", "4×2", 0, BoardWidget::class.java, R.layout.widget_board, R.layout.widget_board_short, listOf(158f), 250f),
    NOTICES("通知", "最近的通知", "2×2，可拉大", R.drawable.widget_notice, NoticeWidget::class.java, R.layout.widget_list, R.layout.widget_list_short, listOf(148f, 226f, 304f), 110f, spread = true),
    MAIL("邮件", "验证码和最近的邮件", "4×2", R.drawable.widget_mail, MailWidget::class.java, R.layout.widget_mail, R.layout.widget_mail_short, listOf(142f), 250f),
    PIT("Mailpit", "临时邮箱的新邮件", "2×2，可拉大", R.drawable.widget_pit, PitWidget::class.java, R.layout.widget_list, R.layout.widget_list_short, listOf(148f, 226f, 304f), 110f, spread = true),
    CODE("验证码", "最新的一个，点一下复制", "2×1", R.drawable.widget_code, CodeWidget::class.java, R.layout.widget_code_card, R.layout.widget_code_card, listOf(66f), 110f),
    TREND("节点走势", "延迟的变化", "2×2，可拉大", R.drawable.widget_trend, TrendWidget::class.java, R.layout.widget_list, R.layout.widget_list_short, listOf(148f, 226f, 264f), 110f, spread = true, choose = true),
    NODE("单个节点", "处理器、内存和硬盘", "2×2", R.drawable.widget_server, NodeWidget::class.java, R.layout.widget_node, R.layout.widget_node_short, listOf(142f), 110f, choose = true),
    SERVERS("服务器", "在线数和离线的节点", "2×2", R.drawable.widget_server, ServerWidget::class.java, R.layout.widget_small, R.layout.widget_small_short, listOf(134f), 110f),
    SITES("站点", "在用的站点和证书", "2×2", R.drawable.widget_site, SiteWidget::class.java, R.layout.widget_sites, R.layout.widget_sites_short, listOf(142f), 110f),
    FLOW("流量", "一条订阅还剩多少", "2×2", R.drawable.widget_flow, FlowWidget::class.java, R.layout.widget_flow, R.layout.widget_flow_short, listOf(142f), 110f, choose = true),
    RENEW("续费", "最近一笔和 30 天合计", "2×2", R.drawable.widget_renew, RenewWidget::class.java, R.layout.widget_small, R.layout.widget_small_short, listOf(134f), 110f),
    ACTIONS("快捷操作", "一排常用按钮", "4×1", R.drawable.widget_copy, ActionWidget::class.java, R.layout.widget_actions, R.layout.widget_actions, listOf(70f), 250f, choose = true),
    ;

    /** 需要添加了哪些模块中的一个，为空时总是有。 */
    val needs: List<String>
        get() = when (this) {
            BOARD, NOTICES, ACTIONS -> emptyList()
            MAIL -> listOf(HubService.MAIL)
            PIT -> listOf("mailpit")
            CODE -> listOf(HubService.MAIL, "mailpit")
            TREND, NODE, SERVERS -> listOf("komari")
            SITES -> listOf("npm")
            FLOW -> listOf("substore")
            RENEW -> listOf("renewlet")
        }

    /** 桌面没有说多大时按这个画背景。 */
    val usual get() = SizeF(if (width > 200f) 330f else 160f, if (this == CODE || this == ACTIONS) 76f else 160f)

    /** 可以选几个。 */
    val most get() = if (this == TREND) WidgetViews.USUAL_NODES else if (this == ACTIONS) QuickAction.MOST else 1
}

/** 读取内容并画到桌面上。桌面上没有组件时什么都不做。 */
object Widgets {
    const val REFRESH = "com.norhaven.app.WIDGET_REFRESH"

    /** 到这么宽就算四格。 */
    private const val WIDE = 240f
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private val wanted = AtomicInteger()
    private var done = 0

    fun ids(context: Context, kind: WidgetKind): IntArray =
        AppWidgetManager.getInstance(context)?.getAppWidgetIds(ComponentName(context, kind.provider)) ?: IntArray(0)

    fun placed(context: Context): Set<WidgetKind> = WidgetKind.entries.filterTo(HashSet()) { ids(context, it).isNotEmpty() }

    /** 在后台读取并重画。 */
    fun refresh(context: Context): Job = context.applicationContext.let { app -> scope.launch { update(app) } }

    /** 只用已有内容重画，例如改了设置。 */
    fun redraw(context: Context): Job = context.applicationContext.let { app -> scope.launch { draw(app) } }

    /** 改了一个组件里选的内容；新选的节点要重新读取走势。 */
    fun choose(context: Context, id: Int, picks: List<Pick>): Job {
        Store(context).pickWidget(id, Pick.save(picks))
        return refresh(context)
    }

    fun picks(context: Context, id: Int): List<Pick> = Pick.of(Store(context).widgetPick(id))

    /** 桌面上的 [id] 是哪一种，不是自己的或已经移走时为空。 */
    fun kindOf(context: Context, id: Int): WidgetKind? = WidgetKind.entries.firstOrNull { id in ids(context, it) }

    /** 同时来的几次请求只读一次，但开始读以后才来的会再读一次；[extra] 是下拉栏按钮要的，不在桌面上也读。 */
    suspend fun update(context: Context, extra: Set<WidgetKind> = emptySet()) {
        val mine = wanted.incrementAndGet()
        lock.withLock {
            val placed = placed(context)
            if (done >= mine && placed.containsAll(extra)) return
            done = wanted.get()
            val kinds = (placed + extra).ifEmpty { return }
            val store = Store(context)
            val session = store.session()
            if (session != null) {
                val api = Api(session)
                val next = Snapshot.read(api, store.widgets?.let(Snapshot::of), kinds, ids(context, WidgetKind.TREND).map { picks(context, it) }) { Pictures.sync(context, api, it) }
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
        val views = WidgetViews(context, if (signedIn) store.widgets?.let(Snapshot::of) else null, signedIn, store.ignored, store.widgetPrivate, Skin.of(store.widgetSkin), busy)
        // 字放大后每行更高，要更高才放得下两行。
        val scale = context.resources.configuration.fontScale.coerceAtLeast(1f)
        for (kind in placed) ids(context, kind).forEach { id ->
            val picks = if (kind.choose) picks(context, id) else emptyList()
            val real = sizeOf(context, manager, id) ?: kind.usual
            val made = if (Build.VERSION.SDK_INT >= 31) RemoteViews(buildMap {
                for (level in 0..kind.steps.size) for (wide in if (kind.spread) listOf(false, true) else listOf(false)) {
                    put(SizeF(if (wide) WIDE else kind.width * 0.7f, if (level == 0) 40f else kind.steps[level - 1] * scale), views.of(kind, level, wide, picks, real))
                }
            }) else manager.getAppWidgetOptions(id).let { size ->
                val height = size.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0)
                views.of(kind, kind.steps.count { height >= it * scale }, kind.spread && size.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0) >= WIDE, picks, real)
            }
            manager.updateAppWidget(id, made)
        }
    }

    /** 组件 [id] 现在的大小，桌面没有说时为空。竖屏时窄而高，横屏时宽而矮。 */
    private fun sizeOf(context: Context, manager: AppWidgetManager, id: Int): SizeF? = manager.getAppWidgetOptions(id).let { size ->
        val wide = context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val width = size.getInt(if (wide) AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH else AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0)
        val height = size.getInt(if (wide) AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT else AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0)
        if (width > 0 && height > 0) SizeF(width.toFloat(), height.toFloat()) else null
    }

    internal val askLauncher = { manager: AppWidgetManager, name: ComponentName, done: PendingIntent -> manager.requestPinAppWidget(name, null, done) }

    /** 向桌面发出请求，测试时换成没有反应的桌面。 */
    internal var ask = askLauncher

    fun canAdd(context: Context) = AppWidgetManager.getInstance(context)?.isRequestPinAppWidgetSupported == true

    /** 请桌面添加一个，由桌面弹窗确认；桌面拒绝时返回假。有的桌面返回真却什么都不做，要看 [ids] 有没有变多。 */
    fun add(context: Context, kind: WidgetKind): Boolean =
        runCatching { ask(AppWidgetManager.getInstance(context), ComponentName(context, kind.provider), refreshIntent(context)) }.getOrDefault(false)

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
        // 玻璃的边按大小画，拉大拉小后要重画。
        val pending: PendingResult? = goAsync()
        Widgets.redraw(context).invokeOnCompletion { pending?.finish() }
    }

    override fun onDeleted(context: Context, ids: IntArray) = Store(context).let { store -> ids.forEach { store.pickWidget(it, null) } }

    private fun load(context: Context) {
        val pending: PendingResult? = goAsync()
        Widgets.load(context) { pending?.finish() }
    }
}

class BoardWidget : Widget()
class MailWidget : Widget()
class ServerWidget : Widget()
class RenewWidget : Widget()
class NoticeWidget : Widget()
class PitWidget : Widget()
class CodeWidget : Widget()
class TrendWidget : Widget()
class NodeWidget : Widget()
class SiteWidget : Widget()
class FlowWidget : Widget()
class ActionWidget : Widget()
