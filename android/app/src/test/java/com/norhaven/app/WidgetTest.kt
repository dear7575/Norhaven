package com.norhaven.app

import android.app.Application
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import com.norhaven.app.data.Session
import com.norhaven.app.data.Store
import com.norhaven.app.notify.CopyReceiver
import com.norhaven.app.notify.EXTRA_KIND
import com.norhaven.app.notify.EXTRA_SERVICE
import com.norhaven.app.widget.MailLine
import com.norhaven.app.widget.MailPart
import com.norhaven.app.widget.NodePart
import com.norhaven.app.widget.PendingLine
import com.norhaven.app.widget.RenewPart
import com.norhaven.app.widget.Snapshot
import com.norhaven.app.widget.WidgetKind
import com.norhaven.app.widget.WidgetViews
import com.norhaven.app.widget.Widgets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.json.JSONObject
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

/** 桌面组件：读取、显示、点按和截图。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
class WidgetTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val manager get() = AppWidgetManager.getInstance(app)
    private val store get() = Store(app)
    private val fake = FakeServer()
    private val now = Instant.now()

    @Before
    fun setUp() = FakeKeyStore.install()

    private fun signIn() = store.saveSession(Session(fake.url, FakeServer.PASSWORD))

    /** 放到桌面上，并等它读完。 */
    private fun place(kind: WidgetKind): Int {
        val id = shadowOf(manager).createWidget(kind.provider, R.layout.widget_wait)
        runBlocking {
            Widgets.update(app)
            // 放上去时系统也会让它在后台更新一次，要等那次结束，否则内容会在测试中途变化。
            background.coroutineContext.job.children.forEach { it.join() }
        }
        return id
    }

    private val background get() = Widgets::class.java.getDeclaredField("scope").apply { isAccessible = true }.get(Widgets) as CoroutineScope

    private fun shown(id: Int): View = shadowOf(manager).getViewFor(id)

    private fun texts(view: View): List<String> = when {
        view.visibility != View.VISIBLE -> emptyList()
        view is TextView -> listOf(view.text.toString()).filter { it.isNotEmpty() }
        view is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun apply(shot: Snapshot?, kind: WidgetKind, short: Boolean = false, hidden: Boolean = false, ignored: Set<String> = emptySet(), signedIn: Boolean = true, busy: Boolean = false): View =
        WidgetViews(app, shot, signedIn, ignored, hidden, busy, now).of(kind, short).apply(app, FrameLayout(app))

    private val sample = Snapshot(
        now, null, emptySet(),
        listOf(
            PendingLine("node:k1:n1:1", "tokyo-2 离线", "", true, now - Duration.ofMinutes(12)),
            PendingLine("issue:n1:cert", "示例主证书快到期", "还剩 3 天", false, null),
        ),
        2,
        MailPart("m1", 6, listOf(
            MailLine(1, "示例云", "十二月账单已出", true, now - Duration.ofMinutes(2), null),
            MailLine(2, "GitHub", "登录验证码", true, now - Duration.ofMinutes(5), "640271"),
        )),
        NodePart(7, 8, listOf("tokyo-2"), 1_258_291, 3_984_588),
        RenewPart("r1", "示例云主机", "$8", LocalDate.now().plusDays(2), 3, "¥312"),
    )

    @Test
    fun `读取后四个组件都有内容`() {
        fake.hub.addRenewlet()
        signIn()
        val board = texts(shown(place(WidgetKind.BOARD)))
        assertTrue("$board", board.containsAll(listOf("总览", "未读邮件", "新通知", "服务器在线", "下次续费", "7", "/ 8")))
        val saved = Snapshot.of(store.widgets!!)!!
        assertEquals("存下来再读出来是一样的", saved, Snapshot.of(saved.save()))
        assertNotNull(saved.at)
        assertTrue("离线的服务器要处理", saved.pending.any { it.title.endsWith("离线") && it.since != null })
        val mail = texts(shown(place(WidgetKind.MAIL)))
        assertTrue("新验证码在最前面：$mail", mail.any { it == "复制 640 271" })
        val servers = texts(shown(place(WidgetKind.SERVERS)))
        assertTrue("$servers", servers.any { it.endsWith("离线") })
        val renew = texts(shown(place(WidgetKind.RENEW)))
        assertTrue("$renew", renew.any { " · " in it })
    }

    @Test
    fun `内容加密保存，退出登录后清掉`() {
        signIn()
        val id = place(WidgetKind.MAIL)
        val raw = app.getSharedPreferences("norhaven", 0).all.toString()
        assertTrue("widgets" in raw)
        assertFalse("验证码不能明文存在手机里", "640271" in raw)
        store.clearSession()
        assertNull(store.widgets)
        Widgets.draw(app)
        assertEquals(listOf("登录 Norhaven 后显示"), texts(shown(id)))
    }

    @Test
    fun `没有放到桌面时不联网`() {
        signIn()
        runBlocking { Widgets.update(app) }
        assertTrue(fake.requests.none { "overview" in it })
        assertNull(store.widgets)
    }

    @Test
    fun `连不上时留着原来的数字`() {
        signIn()
        val id = place(WidgetKind.BOARD)
        val before = Snapshot.of(store.widgets!!)!!
        fake.failures["own GET /api/hub/overview"] = JSONObject().put("error", "暂时读不到")
        runBlocking { Widgets.update(app) }
        val after = Snapshot.of(store.widgets!!)!!
        assertEquals(before.copy(problem = "连不上服务器"), after)
        val lines = texts(shown(id))
        assertTrue("$lines", "连不上服务器" in lines && lines.any { it.startsWith("上次更新") } && "未读邮件" in lines)
        fake.failures.clear()
        runBlocking { Widgets.update(app) }
        assertFalse("连不上服务器" in texts(shown(id)))
    }

    @Test
    fun `一部分读不到或内容变了，不影响其他部分`() {
        fake.hub.addRenewlet()
        fake.hub.renewlet.items.first().remove("id")
        signIn()
        val renew = place(WidgetKind.RENEW)
        assertEquals(listOf("暂时读不到续费"), texts(shown(renew)))
        val board = texts(shown(place(WidgetKind.BOARD)))
        assertTrue("$board", "未读邮件" in board && "下次续费" !in board && "连不上服务器" !in board)
    }

    @Test
    fun `忽略的不显示，隐藏内容后只有数量`() {
        val first = sample.pending[0].key
        assertTrue("tokyo-2 离线" in texts(apply(sample, WidgetKind.BOARD)))
        val left = texts(apply(sample, WidgetKind.BOARD, ignored = setOf(first)))
        assertTrue("$left", "tokyo-2 离线" !in left && "示例主证书快到期" in left)
        assertTrue("没有需要处理的事" in texts(apply(sample, WidgetKind.BOARD, ignored = sample.pending.map { it.key }.toSet())))
        assertEquals(listOf("邮件", "6", "封未读", "1 个新验证码"), texts(apply(sample, WidgetKind.MAIL, hidden = true)))
        assertEquals(listOf("续费", "3", "笔", "30 天内要付"), texts(apply(sample, WidgetKind.RENEW, hidden = true)))
    }

    @Test
    fun `没有选过隐藏时跟着指纹解锁`() {
        assertFalse(store.widgetPrivate)
        store.fingerprint = true
        assertTrue(store.widgetPrivate)
        store.widgetPrivate = false
        assertFalse(store.widgetPrivate)
    }

    @Test
    fun `超过一小时的验证码不再显示`() {
        val old = sample.copy(mail = sample.mail!!.copy(lines = sample.mail.lines.map { it.copy(at = now - Duration.ofHours(2)) }))
        assertTrue(texts(apply(old, WidgetKind.MAIL)).none { it.startsWith("复制") })
    }

    @Test
    fun `没有的模块不占位置`() {
        val lean = sample.copy(mail = null, renew = null, nodes = null, pending = emptyList())
        val lines = texts(apply(lean, WidgetKind.BOARD))
        assertTrue("$lines", "新通知" in lines && listOf("未读邮件", "服务器在线", "下次续费").none { it in lines })
        assertEquals(listOf("还没有添加邮件模块"), texts(apply(lean, WidgetKind.MAIL)))
        assertEquals(listOf("暂时读不到邮件"), texts(apply(lean.copy(stale = setOf(WidgetKind.MAIL)), WidgetKind.MAIL)))
        assertEquals(listOf("正在读取"), texts(apply(null, WidgetKind.MAIL)))
    }

    @Test
    fun `按钮复制验证码，点整块打开对应页面`() {
        val mail = apply(sample, WidgetKind.MAIL)
        mail.findViewById<View>(R.id.code1).performClick()
        val copy = shadowOf(app).broadcastIntents.last()
        assertEquals(CopyReceiver::class.java.name, copy.component?.className)
        CopyReceiver().onReceive(app, copy)
        assertEquals("640271", app.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text.toString())
        apply(sample, WidgetKind.RENEW).findViewById<View>(android.R.id.background).performClick()
        val open: Intent = shadowOf(app).nextStartedActivity
        assertEquals("renewlet" to "r1", open.getStringExtra(EXTRA_KIND) to open.getStringExtra(EXTRA_SERVICE))
        apply(sample, WidgetKind.SERVERS).findViewById<View>(android.R.id.background).performClick()
        assertEquals(Shortcut.SERVERS, Shortcut.of(shadowOf(app).nextStartedActivity))
        assertTrue(shadowOf(Widgets.refreshIntent(app)).isBroadcast)
        assertEquals("不可修改", PendingIntent.FLAG_IMMUTABLE, shadowOf(Widgets.refreshIntent(app)).flags and PendingIntent.FLAG_IMMUTABLE)
    }

    // ---------- 截图 ----------

    private class Shot(val kind: WidgetKind, val x: Int, val y: Int, val w: Int, val h: Int, val view: View)

    private fun picture(name: String, height: Int, shots: List<Shot>) {
        val d = app.resources.displayMetrics.density
        val image = Bitmap.createBitmap((390 * d).toInt(), (height * d).toInt(), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        canvas.drawColor(if ("dark" in name) 0xFF1C2A38.toInt() else 0xFFB9C9D4.toInt())
        shots.forEach { shot ->
            val w = (shot.w * d).toInt()
            val h = (shot.h * d).toInt()
            shot.view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            shot.view.layout(0, 0, w, h)
            canvas.save()
            canvas.translate(shot.x * d, shot.y * d)
            shot.view.draw(canvas)
            canvas.restore()
        }
        File("build/shots").mkdirs()
        File("build/shots/$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun gallery(name: String) {
        picture("$name-widgets", 580, listOf(
            Shot(WidgetKind.BOARD, 16, 16, 358, 170, apply(sample, WidgetKind.BOARD)),
            Shot(WidgetKind.MAIL, 16, 202, 358, 170, apply(sample, WidgetKind.MAIL)),
            Shot(WidgetKind.SERVERS, 16, 388, 171, 170, apply(sample, WidgetKind.SERVERS)),
            Shot(WidgetKind.RENEW, 203, 388, 171, 170, apply(sample, WidgetKind.RENEW)),
        ))
        val calm = sample.copy(pending = emptyList(), notices = 0, nodes = sample.nodes!!.copy(online = 8, offline = emptyList()), renew = sample.renew!!.copy(due = LocalDate.now().plusDays(12)))
        picture("$name-widgets-2", 766, listOf(
            Shot(WidgetKind.BOARD, 16, 16, 358, 170, apply(calm, WidgetKind.BOARD)),
            Shot(WidgetKind.BOARD, 16, 202, 358, 170, apply(sample.copy(problem = "连不上服务器", at = now - Duration.ofMinutes(44)), WidgetKind.BOARD)),
            Shot(WidgetKind.MAIL, 16, 388, 358, 170, apply(sample, WidgetKind.MAIL, hidden = true)),
            Shot(WidgetKind.RENEW, 16, 574, 171, 170, apply(sample, WidgetKind.RENEW, hidden = true)),
            Shot(WidgetKind.SERVERS, 203, 574, 171, 170, apply(calm, WidgetKind.SERVERS)),
        ))
        picture("$name-widgets-short", 526, listOf(
            Shot(WidgetKind.BOARD, 16, 16, 300, 112, apply(sample, WidgetKind.BOARD, short = true)),
            Shot(WidgetKind.MAIL, 16, 144, 300, 112, apply(sample, WidgetKind.MAIL, short = true)),
            Shot(WidgetKind.SERVERS, 16, 272, 142, 112, apply(sample, WidgetKind.SERVERS, short = true)),
            Shot(WidgetKind.RENEW, 174, 272, 142, 112, apply(sample, WidgetKind.RENEW, short = true)),
            Shot(WidgetKind.MAIL, 16, 400, 300, 112, apply(null, WidgetKind.MAIL)),
        ))
    }

    @Test
    fun `截图：浅色`() = gallery("light")

    @Test
    @Config(qualifiers = "+night")
    fun `截图：深色`() = gallery("dark")
}
