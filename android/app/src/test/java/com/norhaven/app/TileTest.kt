package com.norhaven.app

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.service.quicksettings.Tile
import androidx.core.app.NotificationCompat
import com.norhaven.app.data.HubService
import com.norhaven.app.data.Notice
import com.norhaven.app.data.Session
import com.norhaven.app.data.Store
import com.norhaven.app.notify.Notifier
import com.norhaven.app.tile.CodeTile
import com.norhaven.app.tile.PauseTile
import com.norhaven.app.tile.TileKind
import com.norhaven.app.tile.TileText
import com.norhaven.app.widget.MailLine
import com.norhaven.app.widget.MailPart
import com.norhaven.app.widget.NodePart
import com.norhaven.app.widget.Snapshot
import java.time.Duration
import java.time.Instant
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
import org.robolectric.shadows.ShadowToast

/** 下拉栏的按钮、暂停提醒，以及认出分享来的内容。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN")
class TileTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val store get() = Store(app)
    private val now = Instant.now()

    @Before
    fun setUp() = FakeKeyStore.install()

    private fun ready(code: String? = "640271", online: Int = 7) {
        store.saveSession(Session("http://127.0.0.1:9", "", "token"))
        store.kinds = setOf(HubService.MAIL, "komari")
        store.widgets = Snapshot(now, mail = MailPart("m1", 1, listOf(MailLine("1", "GitHub", "登录", true, now - Duration.ofMinutes(5), code, "m1"))), nodes = NodePart(online, 8, emptyList(), 0, 0)).save()
    }

    private fun text(kind: TileKind, locked: Boolean = false) = kind.text(store, locked, now)

    @Test
    fun `按钮上写最新的情况，锁屏时不写`() {
        assertEquals(TileText("没有登录", Tile.STATE_UNAVAILABLE), text(TileKind.CODE))
        ready()
        assertEquals("640 271".filter { it != ' ' }, text(TileKind.CODE).note.filter { it.isDigit() })
        assertEquals("1 个离线", text(TileKind.SERVERS).note)
        listOf(TileKind.CODE, TileKind.SERVERS).forEach { assertEquals("解锁后显示", text(it, locked = true).note) }
        store.widgetPrivate = true
        assertEquals("有新的", text(TileKind.CODE).note)
        ready(code = null, online = 8)
        assertEquals("没有新的", text(TileKind.CODE).note)
        assertEquals(TileText("8 个在线"), text(TileKind.SERVERS))
        store.kinds = setOf("komari")
        assertEquals(Tile.STATE_UNAVAILABLE, text(TileKind.WRITE).state)
        store.clearSession()
        assertTrue(store.kinds.isEmpty())
    }

    @Test
    fun `锁着屏时要解锁后才复制验证码`() {
        ready()
        val tile = Robolectric.setupService(CodeTile::class.java)
        val clip = app.getSystemService(ClipboardManager::class.java)
        clip.setPrimaryClip(ClipData.newPlainText("", "原来的"))
        shadowOf(tile).setLocked(true)
        tile.onClick()
        // 测试里的系统在解锁后才执行。
        shadowOf(tile).setLocked(false)
        tile.onClick()
        assertEquals("640271", clip.primaryClip!!.getItemAt(0).text.toString())
        assertEquals("已复制 640271", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `暂停一小时里的通知不响，但还收得到`() {
        ready()
        val alert = Notice(5, "a", "脚本", "script", "标题", "", alert = true, unread = true, at = now)
        fun silent() = Notifier.notice(app, alert).groupAlertBehavior == NotificationCompat.GROUP_ALERT_SUMMARY
        assertFalse(silent())
        val tile = Robolectric.setupService(PauseTile::class.java)
        tile.onClick()
        assertNotNull(store.pausedUntil())
        assertTrue(text(TileKind.PAUSE).note.startsWith("到 "))
        assertTrue(silent())
        assertNull("到时间自己恢复", store.pausedUntil(now + Duration.ofMinutes(61)))
        assertNull("手机时间往回调了也不会一直停着", store.pausedUntil(now - Duration.ofHours(5)))
        tile.onClick()
        assertNull(store.pausedUntil())
        assertFalse(silent())
    }

    // ---------- 分享 ----------

    private val all = ShareTo.entries.map { it.kind }.toSet()

    @Test
    fun `认出分享来的是什么`() {
        val page = Shared("示例页面 https://www.example.com/a?b=1。", "")
        assertEquals(listOf("https://www.example.com/a?b=1", "example.com"), listOf(page.link, page.host))
        assertEquals(ShareTo.SITE, page.choices(all).first())
        assertEquals("example.com", Shared("https://www.example.com/").name)
        assertEquals("网页标题", Shared("https://www.example.com/", "网页标题").name)
        assertEquals(ShareTo.SUB, Shared("https://sub.example.com/api/v1/client/subscribe?token=abc").choices(all).first())
        assertEquals(listOf(ShareTo.SUB, ShareTo.MAIL, ShareTo.AI), Shared("vless://id@203.0.113.8:443#示例").choices(all))
        assertEquals(listOf(ShareTo.AI, ShareTo.MAIL), Shared("只有文字").choices(all))
        assertEquals("没打开 AI 助手时没有这一项", listOf(ShareTo.MAIL), Shared("只有文字").choices(all - ShareTo.AI.kind))
        assertEquals(emptyList<ShareTo>(), Shared("只有文字").choices(setOf("sites")))
    }

    @Test
    fun `不收 App 自己的文件和文件路径`() {
        fun send(uri: String) = Shared.of(app, Intent(Intent.ACTION_SEND).setType("*/*").putExtra(Intent.EXTRA_STREAM, Uri.parse(uri)))
        assertNull(send("content://${app.packageName}.files/open/a.pdf"))
        assertNull(send("content://10@${app.packageName}.files/open/a.pdf"))
        assertNull(send("file://${app.filesDir}/kept.bin"))
        val good = send("content://photos.example/1")!!
        assertEquals(listOf(ShareTo.AI, ShareTo.DRIVE), good.choices(all))
        val (to, given) = Shared.given(good.intent(app, ShareTo.DRIVE))!!
        assertEquals(ShareTo.DRIVE to good.files, to to given.files)
        assertNull(Shared.of(app, Intent(Intent.ACTION_VIEW)))
        assertNull(Shared.of(app, Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "  ")))
    }

    @Test
    fun `分享页面空的时候直接关上`() {
        assertTrue(Robolectric.buildActivity(ShareActivity::class.java, Intent(Intent.ACTION_SEND)).create().get().isFinishing)
    }
}
