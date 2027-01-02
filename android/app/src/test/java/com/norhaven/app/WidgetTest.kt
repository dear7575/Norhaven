package com.norhaven.app

import android.app.Activity
import android.app.Application
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.drawable.BitmapDrawable
import android.widget.ImageView
import android.util.SizeF
import android.os.Bundle
import android.net.Uri
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Shader
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import com.norhaven.app.data.HubService
import com.norhaven.app.data.Look
import com.norhaven.app.data.Session
import com.norhaven.app.data.Store
import com.norhaven.app.notify.CopyReceiver
import com.norhaven.app.notify.EXTRA_KIND
import com.norhaven.app.notify.EXTRA_MAIL
import com.norhaven.app.notify.EXTRA_SERVICE
import com.norhaven.app.ui.Hue
import com.norhaven.app.ui.inkOf
import com.norhaven.app.widget.CertLine
import com.norhaven.app.widget.FlowLine
import com.norhaven.app.widget.LineState
import com.norhaven.app.widget.MailLine
import com.norhaven.app.widget.MailPart
import com.norhaven.app.widget.NodePart
import com.norhaven.app.widget.NodeState
import com.norhaven.app.widget.NoticeLine
import com.norhaven.app.widget.PendingLine
import com.norhaven.app.widget.Pick
import com.norhaven.app.widget.RenewPart
import com.norhaven.app.widget.SetupActivity
import com.norhaven.app.widget.SitePart
import com.norhaven.app.widget.Glass
import com.norhaven.app.widget.Photo
import com.norhaven.app.widget.Shape
import com.norhaven.app.widget.Skin
import com.norhaven.app.widget.Snapshot
import com.norhaven.app.widget.Spot
import com.norhaven.app.widget.Tone
import com.norhaven.app.widget.WidgetKind
import com.norhaven.app.widget.WidgetViews
import com.norhaven.app.widget.Widgets
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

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

    private fun apply(shot: Snapshot?, kind: WidgetKind, short: Boolean = false, hidden: Boolean = false, ignored: Set<String> = emptySet(), signedIn: Boolean = true, busy: Boolean = false, level: Int = if (short) 0 else 1, wide: Boolean = false, picks: List<Pick> = emptyList(), skin: Skin = Skin(), size: SizeF = kind.usual): View =
        WidgetViews(app, shot, signedIn, ignored, hidden, skin, busy, now).of(kind, level, wide, picks, size).apply(app, FrameLayout(app))

    private fun node(key: String, name: String, online: Boolean, base: Double?) = NodeState(
        "k1/$key", name, online, 42, 18.0, 0.61, 0.9, 1_258_291, 3_984_588,
        listOf("1" to "电信", "2" to "联通").map { (id, line) ->
            LineState(id, line, base?.plus(id.toInt()), List(12) { if (base == null || key == "n4" && it == 5) null else base * (1 + it * 7 % 5 / 10.0) }, List(12) { if (key == "n4" && it == 5) 1.0 else 0.0 })
        },
    )

    private val nodes = listOf(node("n1", "hk-1", true, 40.0), node("n4", "us-1", true, 161.0), node("n3", "sg-1", true, 65.0), node("n2", "tokyo-2", false, null))

    private val sample = Snapshot(
        now, null, emptySet(),
        listOf(
            PendingLine("node:k1:n1:1", "tokyo-2 离线", "", true, now - Duration.ofMinutes(12)),
            PendingLine("issue:n1:cert", "示例主证书快到期", "还剩 3 天", false, null),
        ),
        2,
        MailPart("m1", 6, listOf(
            MailLine("1", "示例云", "十二月账单已出", true, now - Duration.ofMinutes(2), null),
            MailLine("2", "GitHub", "登录验证码", true, now - Duration.ofMinutes(5), "640271", "m1"),
        )),
        NodePart(7, 8, listOf("tokyo-2"), 1_258_291, 3_984_588, nodes),
        RenewPart("r1", "示例云主机", "$8", LocalDate.now().plusDays(2), 3, "¥312"),
        MailPart("p1", 2, listOf(
            MailLine("a", "示例商店", "订单已发货", true, now - Duration.ofMinutes(1), null, "p1", "shop@example.com"),
            MailLine("b", "云杉笔记", "登录提醒", true, now - Duration.ofMinutes(3), "582936", "p1", "note@example.com"),
            MailLine("c", "周报", "运行情况汇总", false, now - Duration.ofDays(1), null, "p1", "ops@example.com"),
            MailLine("d", "示例云", "欢迎使用", false, now - Duration.ofDays(3), null, "p1", "ops@example.com"),
        )),
        listOf(
            NoticeLine(1, "登录成功", "安全提醒", false, true, now - Duration.ofMinutes(1)),
            NoticeLine(2, "tokyo-2 离线", "Komari · 已经 12 分钟没有上报", true, true, now - Duration.ofMinutes(12)),
            NoticeLine(3, "数据库备份完成", "备份脚本 · 用时 48 秒", false, false, now - Duration.ofDays(1)),
            NoticeLine(4, "证书已续期", "反向代理", false, false, now - Duration.ofDays(2)),
        ),
        listOf(
            FlowLine("s1/主力", "主力", 98_784_247_808, 115_964_116_992, 214_748_364_800, LocalDate.now().plusDays(4), null),
            FlowLine("s1/备用", "备用", 5_368_709_120, 102_005_473_280, 107_374_182_400, null, now + Duration.ofDays(20)),
        ),
        SitePart("n1", 12, listOf("blog.example.com"), listOf(CertLine("example.com", now + Duration.ofHours(75)), CertLine("example.org", now + Duration.ofDays(60)))),
        mapOf(HubService.MAIL to "m1", "mailpit" to "p1", "komari" to "k1", "npm" to "n1", "substore" to "s1", "renewlet" to "r1"),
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
    fun `新组件读取后都有内容`() {
        fake.hub.addNpm()
        fake.hub.addSubStore()
        fake.hub.addMailpit()
        fake.hub.addMenu()
        signIn()
        val views = WidgetKind.entries.associateWith { kind -> shown(place(kind)) }
        val shown = views.mapValues { texts(it.value) }
        val saved = Snapshot.of(store.widgets!!)!!
        assertEquals("存下来再读出来是一样的", saved, Snapshot.of(saved.save()))
        assertEquals("没有读不到的", emptySet<WidgetKind>(), saved.stale)
        assertEquals("未读加上了 Mailpit 的", saved.mail!!.unread + saved.pit!!.unread, saved.unread)
        assertTrue("总览：${shown[WidgetKind.BOARD]}", "${saved.unread}" in shown.getValue(WidgetKind.BOARD))
        assertTrue("通知：${shown[WidgetKind.NOTICES]}", saved.recent.first().title in shown.getValue(WidgetKind.NOTICES))
        assertTrue("Mailpit：${shown[WidgetKind.PIT]}", saved.pit.lines.any { it.sender in shown.getValue(WidgetKind.PIT) })
        assertTrue("走势：${shown[WidgetKind.TREND]}", shown.getValue(WidgetKind.TREND).any { it.endsWith(" ms") } && saved.nodes!!.list.any { node -> node.lines.any { it.values.isNotEmpty() } })
        assertTrue("节点：${shown[WidgetKind.NODE]}", shown.getValue(WidgetKind.NODE).containsAll(listOf("CPU", "内存", "硬盘")))
        assertTrue("流量：${shown[WidgetKind.FLOW]}", shown.getValue(WidgetKind.FLOW).any { it.endsWith("剩余") })
        assertTrue("站点：${shown[WidgetKind.SITES]}", "${saved.sites!!.running}" in shown.getValue(WidgetKind.SITES))
        // 只有一格高时不写字，用按钮的说明来认。
        val buttons = listOf(R.id.button1, R.id.button2, R.id.button3, R.id.button4, R.id.button5).map { views.getValue(WidgetKind.ACTIONS).findViewById<View>(it).contentDescription }
        assertEquals(listOf("验证码", "未读", "写邮件", "服务器", "通知"), buttons)
    }

    @Test
    fun `只读桌面上的组件用得到的`() {
        fake.hub.addNpm()
        fake.hub.addSubStore()
        signIn()
        place(WidgetKind.SERVERS)
        assertTrue("${fake.requests}", fake.requests.none { "/n1/" in it || "/s1/" in it || "trends" in it || "notices" in it || "mails" in it })
    }

    @Test
    fun `验证码取邮件和 Mailpit 里最新的，点一下复制`() {
        val code = apply(sample, WidgetKind.CODE)
        assertEquals("582 936", texts(code).first())
        code.findViewById<View>(android.R.id.background).performClick()
        CopyReceiver().onReceive(app, shadowOf(app).broadcastIntents.last())
        assertEquals("582936", app.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text.toString())
        assertEquals("640 271", texts(apply(sample.copy(pit = null), WidgetKind.CODE)).first())
        assertEquals(listOf("验证码", "最近一小时没有"), texts(apply(sample.copy(pit = null, mail = sample.mail!!.copy(lines = emptyList())), WidgetKind.CODE)))
        val hidden = apply(sample, WidgetKind.CODE, hidden = true)
        assertEquals(listOf("验证码", "2 个新的，点开看"), texts(hidden))
        val copies = shadowOf(app).broadcastIntents.size
        hidden.findViewById<View>(android.R.id.background).performClick()
        assertEquals("隐藏后不直接复制", copies, shadowOf(app).broadcastIntents.size)
        assertEquals("mailpit", shadowOf(app).nextStartedActivity.getStringExtra(EXTRA_KIND))
    }

    @Test
    fun `隐藏内容后通知和 Mailpit 只有数量`() {
        assertEquals(listOf("通知", "2", "条新的", "点开再看"), texts(apply(sample, WidgetKind.NOTICES, hidden = true)))
        assertEquals(listOf("Mailpit", "2", "封未读", "1 个新验证码"), texts(apply(sample, WidgetKind.PIT, hidden = true)))
    }

    @Test
    fun `越高显示得越多`() {
        val counts = (0..3).map { level -> sample.recent.count { it.title in texts(apply(sample, WidgetKind.NOTICES, level = level)) } }
        assertEquals(listOf(2, 3, 4, 4), counts)
        val lines = (0..3).map { level -> nodes.count { it.name in texts(apply(sample, WidgetKind.TREND, level = level, picks = nodes.map { node -> Pick(node.key) })) } }
        assertEquals(listOf(2, 3, 4, 4), lines)
    }

    @Test
    fun `选了哪个就显示哪个，已删掉的换成默认的`() {
        val one = texts(apply(sample, WidgetKind.TREND, picks = listOf(Pick("k1/n1", "2"))))
        assertTrue("$one", one.containsAll(listOf("hk-1", "42", "ms · 联通")))
        assertEquals("hk-1", texts(apply(sample, WidgetKind.NODE, picks = listOf(Pick("k1/没有了")))).first())
        val off = texts(apply(sample, WidgetKind.NODE, picks = listOf(Pick("k1/n2"))))
        assertEquals(listOf("tokyo-2", "离线", "CPU", "—", "内存", "—", "硬盘", "—"), off)
        assertEquals("备用", texts(apply(sample, WidgetKind.FLOW)).first())
        assertEquals("主力", texts(apply(sample, WidgetKind.FLOW, picks = listOf(Pick("s1/主力")))).first())
        val node = apply(sample, WidgetKind.NODE, picks = listOf(Pick("k1/n3")))
        node.findViewById<View>(android.R.id.background).performClick()
        val open = shadowOf(app).nextStartedActivity
        assertEquals(listOf("komari", "k1", "k1/n3"), listOf(open.getStringExtra(EXTRA_KIND), open.getStringExtra(EXTRA_SERVICE), open.getStringExtra(EXTRA_MAIL)))
    }

    @Test
    fun `快捷操作可以放脚本，没有的模块不显示`() {
        val picks = listOf(Pick("RENEW"), Pick("script:abc", name = "SSH 安全中心"), Pick("CODE"))
        val view = apply(sample, WidgetKind.ACTIONS, picks = picks)
        assertEquals(listOf("续费", "SSH 安全中心", "验证码"), texts(view))
        view.findViewById<View>(R.id.button2).performClick()
        val open = shadowOf(app).nextStartedActivity
        assertEquals(listOf("script", "abc", "SSH 安全中心"), listOf(open.getStringExtra(EXTRA_KIND), open.getStringExtra(EXTRA_SERVICE), open.getStringExtra(EXTRA_MAIL)))
        assertEquals(listOf("SSH 安全中心", "验证码"), texts(apply(sample.copy(added = mapOf("mailpit" to "p1")), WidgetKind.ACTIONS, picks = picks)))
        assertEquals(listOf("通知"), texts(apply(sample.copy(added = emptyMap()), WidgetKind.ACTIONS)))
    }

    @Test
    fun `脚本按钮用它自己的图标和颜色`() {
        val picks = listOf(Pick("CODE"), Pick("script:abc", name = "SSH 安全中心"), Pick("script:xyz", name = "备份脚本"))
        val shot = sample.copy(looks = mapOf("abc" to Look("key", "pink")))
        assertEquals(shot, Snapshot.of(shot.save()))
        fun sign(view: View, id: Int) = view.findViewById<ImageView>(id)
        for (shade in listOf(Skin.Shade.LIGHT, Skin.Shade.DARK)) {
            val view = apply(shot, WidgetKind.ACTIONS, picks = picks, skin = Skin(Skin.Back.SOLID, shade))
            val (light, dark) = inkOf(Hue.PINK)
            assertEquals(android.graphics.PorterDuffColorFilter(if (shade == Skin.Shade.DARK) dark else light, android.graphics.PorterDuff.Mode.SRC_ATOP), sign(view, R.id.sign2).colorFilter)
            assertEquals("没读到的和别的按钮一样", sign(view, R.id.sign1).colorFilter, sign(view, R.id.sign3).colorFilter)
            val own = apply(sample.copy(looks = mapOf("abc" to Look("car", "#0b7f78"), "xyz" to Look("emoji:🐳", "blue"))), WidgetKind.ACTIONS, picks = picks, skin = Skin(Skin.Back.SOLID, shade))
            val ink = com.norhaven.app.ui.OwnColor.ink("#0b7f78").let { if (shade == Skin.Shade.DARK) it.second else it.first }
            assertEquals(android.graphics.PorterDuffColorFilter(ink, android.graphics.PorterDuff.Mode.SRC_ATOP), sign(own, R.id.sign2).colorFilter)
            assertEquals("表情用本来的颜色", android.graphics.PorterDuffColorFilter(0, android.graphics.PorterDuff.Mode.SRC_ATOP), sign(own, R.id.sign3).colorFilter)
            val drawn = listOf(R.id.sign2, R.id.sign3).map { (sign(own, it).drawable as android.graphics.drawable.BitmapDrawable).bitmap }
            drawn.forEach { image -> assertTrue("画出了东西", (0 until image.width).any { x -> (0 until image.height).any { y -> android.graphics.Color.alpha(image.getPixel(x, y)) > 200 } }) }
        }
        val missing = apply(sample.copy(looks = mapOf("abc" to Look("image:0123456789abcdef", "blue"))), WidgetKind.ACTIONS, picks = picks)
        assertEquals("图片还没下载时先用原来的图标", sign(missing, R.id.sign1).colorFilter, sign(missing, R.id.sign2).colorFilter)
    }

    @Test
    fun `背景设置存得住，乱写的按默认`() {
        val skin = Skin(Skin.Back.NONE, Skin.Shade.DARK, 40)
        listOf(skin, Skin(clear = 0), Skin(clear = 73), Skin(clear = 90), Skin(Skin.Back.FLOW, Skin.Shade.DARK), Skin(Skin.Back.FLOW, image = true, photo = 1_767_000_000_000, square = Spot(120, 800, 250), wide = Spot(500, 40, 100)), Skin(photo = 9)).forEach { assertEquals(it, Skin.of(it.save())) }
        listOf(null, "", "x,y,z", "GLASS,SYSTEM,95").forEach { assertEquals(Skin(), Skin.of(it)) }
        assertEquals("4.1.0 里选的图片接着用", Skin(Skin.Back.FLOW, image = true, photo = 7), Skin.of("PHOTO,SYSTEM,30,7"))
        assertEquals("4.1.0 里换成了流光，不会变回图片", Skin(Skin.Back.FLOW, photo = 7), Skin.of("FLOW,SYSTEM,30,7"))
        assertEquals("区域写坏了从正中开始", Skin(Skin.Back.FLOW, image = true, photo = 7), Skin.of("FLOW,SYSTEM,30,7,1,5000,2,100,1,2,9"))
        val bare = apply(sample, WidgetKind.SERVERS, skin = skin)
        assertEquals(View.GONE to View.GONE, bare.findViewById<View>(R.id.fill).visibility to bare.findViewById<View>(R.id.edge).visibility)
        val color = { shade: Skin.Shade -> apply(sample, WidgetKind.SERVERS, skin = Skin(shade = shade)).findViewById<TextView>(R.id.big).currentTextColor }
        assertTrue("浅色配深字，深色配浅字", Color.luminance(color(Skin.Shade.LIGHT)) < 0.1f && Color.luminance(color(Skin.Shade.DARK)) > 0.8f)
    }

    /** 画一张图存成背景，返回带上它的外观。 */
    private fun hang(width: Int = 600, height: Int = 400, draw: (Canvas) -> Unit): Skin {
        val file = File(app.cacheDir, "pick.png")
        file.outputStream().use { Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { draw(Canvas(it)) }.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return Skin(Skin.Back.FLOW, image = true, photo = Photo.save(app, Uri.fromFile(file)))
    }

    private fun back(view: View) = (view.findViewById<ImageView>(R.id.fill).drawable as BitmapDrawable).bitmap

    /** 晚霞和树影，亮的暗的都有。 */
    private fun sunset(canvas: Canvas) {
        val w = canvas.width.toFloat()
        val h = canvas.height.toFloat()
        canvas.drawPaint(android.graphics.Paint().apply { shader = LinearGradient(0f, 0f, 0f, h, intArrayOf(0xFF2D4A73.toInt(), 0xFFE3A98B.toInt(), 0xFFFFE2B8.toInt()), null, Shader.TileMode.CLAMP) })
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF213A4E.toInt() }
        for (i in 0..12) canvas.drawRect(w * i / 12 - 6, h * (0.35f + i * 5 % 4 * 0.12f), w * i / 12 + 14, h, paint)
    }

    @Test
    fun `图片上的字看得清`() {
        val skins = listOf(
            "白图" to hang { it.drawColor(Color.WHITE) }, "黑图" to hang { it.drawColor(Color.BLACK) }, "灰图" to hang { it.drawColor(Color.GRAY) }, "晚霞" to hang(draw = ::sunset),
        ).flatMap { (name, skin) -> skin.shades.map { "$name${it.second}" to skin.copy(shade = it.first) } }
        for ((name, skin) in skins) for (kind in listOf(WidgetKind.SERVERS, WidgetKind.BOARD, WidgetKind.ACTIONS)) {
            val image = back(apply(sample, kind, skin = skin))
            val words = apply(sample, WidgetKind.SERVERS, skin = skin).findViewById<TextView>(R.id.big).currentTextColor
            val inner = (image.width / 8 until image.width * 7 / 8 step 5).flatMap { x -> (image.height / 6 until image.height * 5 / 6 step 5).map { y -> image.getPixel(x, y) } }
            val clear = inner.count { ColorUtils.calculateContrast(words, ColorUtils.setAlphaComponent(it, 255)) >= 4.5 }
            assertTrue("$name ${kind.label} 只有 $clear / ${inner.size} 处看得清", clear >= inner.size * 0.9)
        }
        assertEquals("白图配深色字，黑图配浅色字", listOf(true, false), listOf(Color.WHITE, Color.BLACK).map { fill ->
            Color.luminance(apply(sample, WidgetKind.SERVERS, skin = hang { it.drawColor(fill) }).findViewById<TextView>(R.id.big).currentTextColor) < 0.1f
        })
    }

    @Test
    fun `玻璃只在边上弯，圆角外面是空的`() {
        // 深浅相间的竖条，边上弯过去就对不齐了。
        val base = Bitmap.createBitmap(480, 320, Bitmap.Config.ARGB_8888).also { image -> for (x in 0 until 480) for (y in 0 until 320) image.setPixel(x, y, if (x / 24 % 2 == 0) 0xFF7A8FB5.toInt() else 0xFFE8D9C4.toInt()) }
        val glass = Glass.card(base, 44f, 2f, dark = false)
        fun changed(x: Int, y: Int) = ColorUtils.setAlphaComponent(glass.getPixel(x, y), 255).let { now ->
            val was = ColorUtils.blendARGB(base.getPixel(x, y), Color.WHITE, Glass.veil(base, false))
            listOf<(Int) -> Int>(Color::red, Color::green, Color::blue).maxOf { kotlin.math.abs(it(now) - it(was)) }
        }
        assertTrue("中间原样", (100..380 step 20).all { changed(it, 160) <= 2 })
        assertTrue("边上不一样", (60..260 step 10).count { changed(10, it) > 8 } > 5)
        for (image in listOf(glass, Glass.edge(480, 320, 44f, 2f, false), Glass.edge(480, 320, 44f, 2f, true))) {
            assertEquals(listOf(0, 0, 0, 0), listOf(0 to 0, 479 to 0, 0 to 319, 479 to 319).map { Color.alpha(image.getPixel(it.first, it.second)) })
        }
        assertEquals("水晶玻璃中间不挡壁纸", 0, Color.alpha(Glass.edge(480, 320, 44f, 2f, false).getPixel(400, 200)))
    }

    @Test
    fun `流光和玻璃一样透明，边是彩色的，玻璃是白色细边`() {
        for (clear in listOf(0, 30, 75, 90)) for (shade in listOf(Skin.Shade.SYSTEM, Skin.Shade.LIGHT, Skin.Shade.DARK)) {
            fun look(back: Skin.Back) = apply(sample, WidgetKind.SERVERS, skin = Skin(back, shade, clear)).let { view ->
                val fill = view.findViewById<ImageView>(R.id.fill)
                listOf(fill.imageAlpha, shadowOf(fill.drawable).createdFromResId, view.findViewById<TextView>(R.id.big).currentTextColor)
            }
            assertEquals("$clear $shade 的底色和字色", look(Skin.Back.GLASS), look(Skin.Back.FLOW))
        }
        val (glass, flow) = listOf(false, true).map { Glass.edge(700, 340, 44f, 2f, it) }
        fun Int.spread() = maxOf(Color.red(this), Color.green(this), Color.blue(this)) - minOf(Color.red(this), Color.green(this), Color.blue(this))
        assertTrue("中间不挡壁纸", listOf(glass, flow).all { image -> (40..660 step 20).all { x -> (40..300 step 20).all { y -> Color.alpha(image.getPixel(x, y)) == 0 } } })
        val sides = (60..640 step 20).flatMap { listOf(it to 1, it to 338) }
        assertTrue("玻璃的边是白的", sides.all { (x, y) -> glass.getPixel(x, y).let { it.spread() < 12 && Color.red(it) > 230 && Color.alpha(it) > 60 } })
        assertTrue("白边很窄", (60..640 step 20).all { x -> glass.getPixel(x, 5).let { Color.alpha(it) < 12 } })
        assertTrue("流光的边有颜色", sides.all { (x, y) -> flow.getPixel(x, y).let { it.spread() > 40 && Color.alpha(it) > 200 } })
    }

    /** 四种颜色各占一角的图，框住哪一角，组件上就只有那种颜色。 */
    @Test
    fun `组件只显示选中的那一块`() {
        val all = hang(800, 800) { canvas ->
            listOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW).forEachIndexed { at, color ->
                val x = at % 2 * 400f
                val y = at / 2 * 400f
                canvas.drawRect(x, y, x + 400, y + 400, android.graphics.Paint().apply { this.color = color })
            }
        }
        val skin = all.copy(shade = Skin.Shade.LIGHT, square = Spot(750, 250, 220), wide = Spot(250, 750, 220))
        fun main(kind: WidgetKind, skin: Skin) = back(apply(sample, kind, skin = skin)).let { image ->
            (image.width / 6 until image.width * 5 / 6 step 7).flatMap { x -> (image.height / 6 until image.height * 5 / 6 step 7).map { y -> image.getPixel(x, y) } }
                .map { pixel -> listOf(Color.red(pixel), Color.green(pixel), Color.blue(pixel)).let { all -> all.map { it > all.min() + 4 } } }.toSet()
        }
        assertEquals("方形取右上角的绿", setOf(listOf(false, true, false)), main(WidgetKind.SERVERS, skin))
        assertEquals("长条取左下角的蓝", setOf(listOf(false, false, true)), main(WidgetKind.BOARD, skin))
        assertTrue("没有框过时用正中，四种都有", main(WidgetKind.SERVERS, all.copy(shade = Skin.Shade.LIGHT)).size >= 4)
        for (spot in listOf(Spot(0, 0, 100), Spot(1000, 1000, 500), Spot(500, 0, 130))) for (shape in Shape.entries) {
            val area = spot.area(1440, 480, shape.ratio)
            assertTrue("$spot 超出了图片：$area", area.left >= 0 && area.top >= 0 && area.right <= 1440.01f && area.bottom <= 480.01f)
        }
    }

    @Test
    fun `图片不在这台手机上时用不带图片的流光`() {
        val lost = Skin(Skin.Back.FLOW, image = true, photo = 5)
        val view = apply(sample, WidgetKind.SERVERS, skin = lost)
        assertEquals("和流光一样透明", Skin(Skin.Back.FLOW).alpha to View.VISIBLE, view.findViewById<ImageView>(R.id.fill).imageAlpha to view.findViewById<View>(R.id.edge).visibility)
        val skin = hang(draw = ::sunset)
        val old = File(app.filesDir, "widget-photo-${skin.photo}.jpg")
        assertTrue(old.exists())
        Photo.keep(app, 5)
        assertFalse("换了就删掉原来的", old.exists())
        val text = File(app.cacheDir, "a.txt").apply { writeText("不是图片") }
        assertTrue(runCatching { Photo.save(app, Uri.fromFile(text)) }.exceptionOrNull() is java.io.IOException)
    }

    @Test
    fun `大图先缩小，背景按组件大小画，拉大后重画`() {
        val skin = hang(3000, 1000, ::sunset)
        assertEquals(1440 to 480, Photo.read(app, skin.photo)!!.let { it.width to it.height })
        store.widgetSkin = skin.save()
        val id = place(WidgetKind.SERVERS)
        fun resize(width: Int, height: Int): Pair<Int, Int> {
            manager.updateAppWidgetOptions(id, Bundle().apply {
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, width)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, height)
            })
            WidgetKind.SERVERS.provider.getDeclaredConstructor().newInstance().onAppWidgetOptionsChanged(app, manager, id, Bundle())
            runBlocking { background.coroutineContext.job.children.forEach { it.join() } }
            return back(shown(id)).let { it.width to it.height }
        }
        assertEquals(320 to 340, resize(160, 170))
        assertEquals(700 to 360, resize(350, 180))
        val (width, height) = resize(390, 1600)
        assertTrue("再大也不超过一屏", width * height <= app.resources.displayMetrics.let { it.widthPixels * it.heightPixels })
    }

    @Test
    fun `从桌面打开的设置页只认自己的组件`() {
        fun open(id: Int) = Robolectric.buildActivity(SetupActivity::class.java, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)).create().get()
        assertTrue("不是自己的编号", open(9999).isFinishing)
        assertTrue("没有可选的种类", open(place(WidgetKind.RENEW)).isFinishing)
        val id = place(WidgetKind.NODE)
        val page = open(id)
        assertFalse(page.isFinishing)
        assertEquals("不选也能放上去", Activity.RESULT_OK, shadowOf(page).resultCode)
    }

    @Test
    fun `移走组件时清掉选过的内容`() {
        store.pickWidget(7, Pick.save(listOf(Pick("k1/n1", "2"), Pick("script:a", name = "示例"))))
        assertEquals(listOf(Pick("k1/n1", "2"), Pick("script:a", name = "示例")), Widgets.picks(app, 7))
        WidgetKind.TREND.provider.getDeclaredConstructor().newInstance().onDeleted(app, intArrayOf(7))
        assertEquals(emptyList<Pick>(), Widgets.picks(app, 7))
    }

    /** 半透明的底叠在最亮和最暗的壁纸上，字都要看得清。 */
    @Test
    fun `玻璃背景上的字看得清`() {
        for (dark in listOf(false, true)) {
            val config = Configuration(app.resources.configuration).apply { uiMode = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO }
            val context = app.createConfigurationContext(config)
            // 最不利的常见壁纸：浅色玻璃下面偏暗，深色玻璃下面偏亮。
            val wall = if (dark) 0xFFB0B0B0.toInt() else 0xFF505050.toInt()
            val base = ColorUtils.compositeColors(ColorUtils.setAlphaComponent(context.getColor(R.color.widget_card), 255 * 70 / 100), wall)
            listOf(Tone.TEXT to 4.5, Tone.SOFT to 3.0, Tone.CONTROL to 3.0, Tone.BAD to 3.0).forEach { (tone, least) ->
                val ratio = ColorUtils.calculateContrast(context.getColor(tone.color), base)
                assertTrue("${if (dark) "深色" else "浅色"} $tone 只有 $ratio", ratio >= least)
            }
        }
    }

    /** 底色很淡时，深浅跟着壁纸走，字的颜色和壁纸总是反着的。 */
    @Test
    fun `玻璃很透明时字也看得清`() {
        for (dark in listOf(false, true)) for (clear in 41..90) {
            val context = app.createConfigurationContext(Configuration(app.resources.configuration).apply { uiMode = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO })
            val wall = if (dark) 0xFF505050.toInt() else 0xFFB0B0B0.toInt()
            val base = ColorUtils.compositeColors(ColorUtils.setAlphaComponent(context.getColor(R.color.widget_card), Skin(clear = clear).alpha), wall)
            listOf(Tone.TEXT to 4.5, Tone.SOFT to 2.5).forEach { (tone, least) ->
                val ratio = ColorUtils.calculateContrast(context.getColor(tone.color), base)
                assertTrue("${if (dark) "深色" else "浅色"} $clear% $tone 只有 $ratio", ratio >= least)
            }
        }
        // 测试环境读不到壁纸，按暗的算：太透明时用浅色字，不透明时照旧跟随系统。
        val big = { skin: Skin -> Color.luminance(apply(sample, WidgetKind.SERVERS, skin = skin).findViewById<TextView>(R.id.big).currentTextColor) }
        assertTrue(big(Skin(clear = 40)) < 0.1f && big(Skin(clear = 41)) > 0.8f)
        assertTrue("自己选了浅色就不变", big(Skin(shade = Skin.Shade.LIGHT, clear = 90)) < 0.1f)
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
        val lean = sample.copy(mail = null, pit = null, renew = null, nodes = null, pending = emptyList())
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

    private fun picture(name: String, height: Int, shots: List<Shot>, wall: Boolean = false) {
        val d = app.resources.displayMetrics.density
        val image = Bitmap.createBitmap((390 * d).toInt(), (height * d).toInt(), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        canvas.drawColor(if ("dark" in name) 0xFF1C2A38.toInt() else 0xFFB9C9D4.toInt())
        if (wall) canvas.drawPaint(android.graphics.Paint().apply {
            val colors = if ("dark" in name) intArrayOf(0xFF31506B.toInt(), 0xFF8A5A3C.toInt(), 0xFF16283A.toInt(), 0xFF3F6B5C.toInt()) else intArrayOf(0xFFE9A36B.toInt(), 0xFF9DB9CC.toInt(), 0xFF5C86A6.toInt(), 0xFFB7CDBB.toInt())
            shader = LinearGradient(0f, 0f, 390 * d, height * d, colors, null, Shader.TileMode.CLAMP)
        })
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
        val trio = nodes.map { Pick(it.key) }
        listOf("glass" to Skin(), "solid" to Skin(Skin.Back.SOLID), "none" to Skin(Skin.Back.NONE, if (name == "dark") Skin.Shade.DARK else Skin.Shade.LIGHT), "clear" to Skin(clear = 75), "flow-clear" to Skin(Skin.Back.FLOW, clear = 75), "flow" to Skin(Skin.Back.FLOW, if (name == "dark") Skin.Shade.DARK else Skin.Shade.LIGHT), "photo" to hang(900, 1200, ::sunset).copy(shade = if (name == "dark") Skin.Shade.DARK else Skin.Shade.LIGHT)).forEach { (label, skin) ->
            fun one(kind: WidgetKind, x: Int, y: Int, w: Int = 171, h: Int = 170, level: Int = 1, picks: List<Pick> = emptyList()) = Shot(kind, x, y, w, h, apply(sample, kind, level = level, wide = w > 240, picks = picks, skin = skin, size = SizeF(w.toFloat(), h.toFloat())))
            picture("$name-new-$label", 860, listOf(
                one(WidgetKind.NOTICES, 16, 16), one(WidgetKind.PIT, 203, 16), one(WidgetKind.TREND, 16, 202, picks = trio), one(WidgetKind.TREND, 203, 202, picks = trio.drop(1).take(1)),
                one(WidgetKind.NODE, 16, 388), one(WidgetKind.FLOW, 203, 388), one(WidgetKind.SITES, 16, 574), one(WidgetKind.CODE, 203, 574, h = 77), one(WidgetKind.ACTIONS, 16, 760, w = 358, h = 82),
            ), wall = true)
        }
        picture("$name-new-size", 860, listOf(
            Shot(WidgetKind.NOTICES, 16, 16, 142, 112, apply(sample, WidgetKind.NOTICES, level = 0)), Shot(WidgetKind.PIT, 174, 16, 142, 112, apply(sample, WidgetKind.PIT, level = 0)),
            Shot(WidgetKind.TREND, 16, 140, 142, 112, apply(sample, WidgetKind.TREND, level = 0, picks = trio)), Shot(WidgetKind.TREND, 174, 140, 142, 112, apply(sample, WidgetKind.TREND, level = 0, picks = trio.take(1))),
            Shot(WidgetKind.NODE, 16, 264, 142, 112, apply(sample, WidgetKind.NODE, level = 0)), Shot(WidgetKind.FLOW, 174, 264, 142, 112, apply(sample, WidgetKind.FLOW, level = 0)),
            Shot(WidgetKind.SITES, 16, 388, 142, 112, apply(sample, WidgetKind.SITES, level = 0)), Shot(WidgetKind.CODE, 174, 388, 142, 52, apply(sample, WidgetKind.CODE, level = 0)),
            Shot(WidgetKind.CODE, 174, 448, 142, 52, apply(sample, WidgetKind.CODE, hidden = true, level = 0)),
            Shot(WidgetKind.PIT, 16, 512, 358, 170, apply(sample, WidgetKind.PIT, wide = true)), Shot(WidgetKind.NOTICES, 16, 694, 171, 150, apply(sample, WidgetKind.NOTICES, hidden = true)),
            Shot(WidgetKind.ACTIONS, 200, 694, 180, 56, apply(sample, WidgetKind.ACTIONS, level = 0, picks = listOf(Pick("CODE"), Pick("script:a", name = "SSH 安全中心"), Pick("RENEW")))),
        ), wall = true)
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
