package com.norhaven.app.tile

import android.app.PendingIntent
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.annotation.DrawableRes
import com.norhaven.app.MainActivity
import com.norhaven.app.R
import com.norhaven.app.Shortcut
import com.norhaven.app.data.HubService
import com.norhaven.app.data.Store
import com.norhaven.app.notify.EXTRA_KIND
import com.norhaven.app.notify.EXTRA_MAIL
import com.norhaven.app.notify.EXTRA_SERVICE
import com.norhaven.app.notify.copyText
import com.norhaven.app.data.prettyCode
import com.norhaven.app.widget.Snapshot
import com.norhaven.app.widget.WidgetKind
import com.norhaven.app.widget.WidgetViews
import com.norhaven.app.widget.Widgets
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch

/** 按钮第二行写什么，以及是否亮着。 */
data class TileText(val note: String, val state: Int = Tile.STATE_INACTIVE)

/** 下拉栏的按钮；[needs] 是要添加了哪些模块中的一个，[reads] 是要读组件的哪一部分。 */
enum class TileKind(val label: String, val note: String, @param:DrawableRes val icon: Int, val service: Class<out NorhavenTile>, val needs: List<String>, val reads: WidgetKind? = null) {
    CODE("验证码", "显示最新的一个，点一下复制", R.drawable.widget_code, CodeTile::class.java, listOf(HubService.MAIL, "mailpit"), WidgetKind.CODE),
    SERVERS("服务器", "有几个离线，点开看节点", R.drawable.widget_server, ServerTile::class.java, listOf("komari"), WidgetKind.SERVERS),
    WRITE("写邮件", "直接打开写邮件", R.drawable.widget_write, WriteTile::class.java, listOf(HubService.MAIL)),
    PAUSE("暂停提醒", "这台手机一小时内不响", R.drawable.widget_notice, PauseTile::class.java, emptyList());

    fun usable(kinds: Set<String>) = needs.isEmpty() || needs.any { it in kinds }

    /** 锁着屏时不写内容。 */
    fun text(store: Store, locked: Boolean, now: Instant = Instant.now()): TileText {
        if (store.session() == null) return TileText("没有登录", Tile.STATE_UNAVAILABLE)
        if (this == PAUSE) return store.pausedUntil(now)?.let { TileText("到 ${CLOCK.format(it.atZone(ZoneId.systemDefault()))}", Tile.STATE_ACTIVE) } ?: TileText("点一下停 1 小时")
        if (!usable(store.kinds)) return TileText("没有添加", Tile.STATE_UNAVAILABLE)
        if (this == WRITE) return TileText("")
        if (locked) return TileText("解锁后显示")
        val shot = store.widgets?.let(Snapshot::of) ?: return TileText("正在读取")
        if (this == CODE) {
            val code = shot.codes(now).firstOrNull()?.code ?: return TileText("没有新的")
            return TileText(if (store.widgetPrivate) "有新的" else prettyCode(code), Tile.STATE_ACTIVE)
        }
        val nodes = shot.nodes ?: return TileText("正在读取")
        val off = nodes.total - nodes.online
        return if (off > 0) TileText("$off 个离线", Tile.STATE_ACTIVE) else TileText("${nodes.online} 个在线")
    }

    /** 请系统把按钮放进下拉栏，由系统弹窗确认；[done] 的参数表示已经在里面了。只有安卓 13 以上可以。 */
    fun add(context: Context, done: (Boolean) -> Unit) {
        if (!canAdd) return done(false)
        runCatching {
            context.getSystemService(StatusBarManager::class.java).requestAddTileService(ComponentName(context, service), label, Icon.createWithResource(context, icon), context.mainExecutor) {
                done(it == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED || it == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED)
            }
        }.onFailure { done(false) }
    }

    companion object {
        val canAdd get() = Build.VERSION.SDK_INT >= 33
        private val CLOCK = DateTimeFormatter.ofPattern("HH:mm")
    }
}

/** 下拉栏的一个按钮：拉下来时先显示已有的内容，再去服务器读新的。 */
abstract class NorhavenTile(private val kind: TileKind) : TileService() {
    private val work = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    protected val store by lazy { Store(this) }

    override fun onStartListening() {
        draw()
        val part = kind.reads ?: return
        if (store.session() == null || !kind.usable(store.kinds)) return
        work.launch {
            Widgets.update(applicationContext, setOf(part))
            draw()
        }
    }

    override fun onStopListening() = work.coroutineContext.cancelChildren()

    override fun onClick() {
        if (isLocked) unlockAndRun(::press) else press()
    }

    abstract fun press()

    protected fun draw() {
        val tile = qsTile ?: return
        val text = kind.text(store, isLocked)
        tile.label = kind.label
        tile.subtitle = text.note
        tile.state = text.state
        tile.contentDescription = listOf(kind.label, text.note).filter { it.isNotEmpty() }.joinToString("，")
        tile.updateTile()
    }

    protected fun say(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    /** 打开 App 并收起下拉栏。 */
    protected fun launch(intent: Intent) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        else @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated") startActivityAndCollapse(intent)
    }
}

class CodeTile : NorhavenTile(TileKind.CODE) {
    override fun press() {
        val code = store.widgets?.let(Snapshot::of)?.codes(Instant.now())?.firstOrNull()?.code ?: return say("没有新的验证码")
        copyText(this, code, secret = true)
        say("已复制 $code")
        draw()
    }
}

class ServerTile : NorhavenTile(TileKind.SERVERS) {
    override fun press() = launch(Shortcut.SERVERS.intent(this))
}

class WriteTile : NorhavenTile(TileKind.WRITE) {
    override fun press() = launch(
        Intent(this, MainActivity::class.java).setData(Uri.parse("norhaven:tile/write"))
            .putExtra(EXTRA_KIND, HubService.MAIL).putExtra(EXTRA_SERVICE, store.mailService).putExtra(EXTRA_MAIL, WidgetViews.WRITE),
    )
}

class PauseTile : NorhavenTile(TileKind.PAUSE) {
    override fun press() {
        store.pause(store.pausedUntil() == null)
        draw()
    }
}
