package com.norhaven.app

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import org.unifiedpush.android.connector.data.PushMessage
import com.norhaven.app.notify.PushReceiver
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.norhaven.app.data.Session
import com.norhaven.app.data.Store
import com.norhaven.app.notify.Hub
import com.norhaven.app.notify.Notifier
import com.norhaven.app.notify.NoticeWatcher
import com.norhaven.app.notify.Push
import com.norhaven.app.notify.PushRegistrar
import com.norhaven.app.notify.PushState
import com.norhaven.app.notify.PushTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** 代替手机谷歌服务：申请后立即给出推送地址，[url] 为空时不响应。 */
class FakeRegistrar(var url: String? = "https://push.example/device-1") : PushRegistrar {
    var unregistered = false

    override fun register(context: Context, serverKey: String) {
        url?.let { Push.onTarget(context, PushTarget(it, "public", "auth")) }
    }

    override fun unregister(context: Context) {
        unregistered = true
    }
}

/** 系统推送：开启、失败提示、提醒去重和关闭。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PushTest {
    private val fake = FakeServer()
    private val registrar = FakeRegistrar()
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val store get() = Store(app)
    private val session = Session(fake.url, FakeServer.PASSWORD)
    private val shown get() = app.getSystemService(NotificationManager::class.java).activeNotifications.filter { it.tag == "notice" }

    @Before
    fun setUp() {
        FakeKeyStore.install()
        Notifier.createChannels(app)
        Push.registrar = registrar
        Push.waitMs = 1000
        Push.state.value = PushState()
        Hub.visible = false
        store.saveSession(session)
        fake.onPushTest = { Push.onContent(app, """{"title":"Norhaven 通知正常","body":"","code":null}""".toByteArray()) }
    }

    @After
    fun tearDown() {
        Push.waitMs = 30_000
    }

    private fun sync(force: Boolean = false) = runBlocking { Push.sync(app, force).join() }

    private fun payload(id: Long, code: String?, mail: String = "$id") = JSONObject()
        .put("title", if (code != null) "验证码 $code · 云杉笔记" else "云杉笔记").put("body", "登录验证码\n发给 info@mail.example")
        .put("noticeId", id).put("sourceName", "邮件").put("kind", "clawemail").put("alert", false).put("silent", false).put("nightMute", false)
        .put("code", code ?: JSONObject.NULL).put("mail", JSONObject().put("id", mail).put("serviceId", FakeHub.MAIL).put("code", code ?: JSONObject.NULL))
        .toString().toByteArray()

    @Test
    fun `收到测试推送后才算可用，且不显示测试通知`() {
        sync()
        assertEquals(PushState(ready = true), Push.state.value)
        assertTrue(store.pushReady)
        assertEquals(setOf("id-device-1"), fake.pushDevices.keys)
        assertEquals("public", fake.pushDevices.values.single().getJSONObject("keys").getString("p256dh"))
        assertEquals(0, app.getSystemService(NotificationManager::class.java).activeNotifications.size)

        val before = fake.requests.size
        sync()
        assertEquals("一天内不重复检查", before, fake.requests.size)
    }

    @Test
    fun `推送地址更换后登记新地址并移除旧的`() {
        sync()
        registrar.url = "https://push.example/device-2"
        sync(force = true)
        assertEquals(setOf("id-device-2"), fake.pushDevices.keys)
        assertTrue(store.pushReady)
    }

    @Test
    fun `推送不可用时说明原因`() {
        registrar.url = null
        sync()
        assertEquals("手机连不上谷歌推送服务", Push.state.value.error)

        registrar.url = "https://push.example/device-1"
        fake.pushError = "服务器连不上推送服务 push.example，请检查系统设置里的代理地址"
        sync(force = true)
        assertEquals(fake.pushError, Push.state.value.error)

        fake.pushError = null
        fake.onPushTest = {}
        sync(force = true)
        assertEquals("服务器已发出测试，但手机没有收到", Push.state.value.error)
        assertFalse(store.pushReady)
    }

    @Test
    fun `连续几封都提醒，正在联网查询也不耽误`() = runBlocking {
        NoticeWatcher.check(app, session)
        fake.delayMs = 5000
        val slow = launch(Dispatchers.IO) { NoticeWatcher.check(app, session) }
        delay(300)
        val codes = listOf("593031", "349222", null, "G-518010")
        withTimeout(4000) { codes.forEachIndexed { index, code -> Push.onContent(app, payload(100L + index, code))!!.join() } }
        assertEquals(listOf(100, 101, 102, 103), shown.map { it.id }.sorted())
        assertEquals(List(4) { "已显示" }, store.pushLog.map { it.result })
        assertEquals(103L, store.pushLog.first().notice)
        fake.delayMs = 0
        slow.join()
    }

    @Test
    fun `推送由 App 直接接收，不经过会断开的转发服务`() {
        val receivers = app.packageManager.queryBroadcastReceivers(Intent("org.unifiedpush.android.connector.MESSAGE").setPackage(app.packageName), 0)
        // 组件自带的接收器优先级为 -500，存在更高优先级的接收器时它不会运行。
        assertEquals(listOf("com.norhaven.app.notify.PushReceiver"), receivers.map { it.activityInfo.name }.filter { it.startsWith("com.norhaven.app") })
        val receiver = PushReceiver()
        receiver.onMessage(app, PushMessage(payload(201, "593031"), true), "default")
        assertEquals("返回时通知已经显示", 201, shown.single().id)
        receiver.onMessage(app, PushMessage(payload(202, null), false), "default")
        assertEquals("无法解密的不显示", 1, shown.size)
        assertEquals(listOf("收到但无法解密", "已显示"), store.pushLog.map { it.result })
    }

    @Test
    fun `新邮件推送和查询不会重复提醒，读过后自动收起`() = runBlocking {
        NoticeWatcher.check(app, session)
        fun mail(id: String, title: String, code: String?) = fake.hub.addMailNotice(id, title, "登录验证码\n发给 info@mail.example", code)
        val added = fake.hub.payload(mail("10", "验证码 112233 · 云杉笔记", "112233"))
        Push.onContent(app, added)!!.join()
        assertEquals("验证码 112 233", shown.single().notification.extras.getString("android.title"))
        assertEquals("云杉笔记 · 登录验证码", shown.single().notification.extras.getString("android.text"))
        assertEquals("mail", shown.single().notification.channelId)
        app.getSystemService(NotificationManager::class.java).cancelAll()

        NoticeWatcher.check(app, session)
        Push.onContent(app, added)!!.join()
        assertEquals("已提醒过的不再出现", 0, shown.size)

        val next = mail("11", "云杉笔记", null)
        NoticeWatcher.check(app, session)
        assertEquals("云杉笔记", shown.single().notification.extras.getString("android.title"))
        next.put("unread", false)
        NoticeWatcher.check(app, session)
        assertEquals("在别处读过后收起", 0, shown.size)
    }

    private fun noticePayload(id: Long, body: String = "root 登录成功") = JSONObject().put("title", "SSH 登录提醒").put("body", body).put("code", JSONObject.NULL)
        .put("noticeId", id).put("sourceName", "SSH 登录提醒").put("alert", false).put("silent", false).put("nightMute", false).toString().toByteArray()

    @Test
    fun `通知推送和查询不会重复提醒，在别处读过后收起`() = runBlocking {
        NoticeWatcher.check(app, session)
        assertEquals("首次登录不提醒已有通知", 0, shown.size)
        val added = fake.hub.add("ssh", "SSH 登录提醒", "root 登录成功", 0)
        val id = added.getLong("id")
        Push.onContent(app, noticePayload(id))!!.join()
        val first = shown.single().notification
        assertEquals("SSH 登录提醒", first.extras.getString("android.title"))
        assertEquals("root 登录成功", first.extras.getString("android.text"))
        assertEquals("notice", first.channelId)
        assertEquals(id to "已显示", store.pushLog.first().run { notice to result })

        NoticeWatcher.check(app, session)
        assertEquals("推送过的不再提醒", 1, shown.size)
        // 没推送到的由查询补上；只进列表的不提醒。
        fake.hub.add("ssh", "第二条", "", 0)
        fake.hub.add("backup", "备份完成", "", 0)
        NoticeWatcher.check(app, session)
        assertEquals(setOf(id.toInt(), id.toInt() + 1), shown.map { it.id }.toSet())

        added.put("unread", false)
        NoticeWatcher.check(app, session)
        assertEquals(listOf(id.toInt() + 1), shown.map { it.id })
        Notifier.cancelNotices(app)
        assertEquals("最后一条收起后分组标题也收起", 0, app.getSystemService(NotificationManager::class.java).activeNotifications.size)
    }

    @Test
    fun `升级到 3 后不再用原来的邮件服务器，也不再收它的推送`() {
        val prefs = app.getSharedPreferences("norhaven", Context.MODE_PRIVATE)
        // 2.x 把地址和密码存在这两个位置，加密方法相同。
        prefs.edit().putString("server", prefs.getString("address", null)).putString("password", prefs.getString("secret", null)).putLong("lastMailId", 9)
            .remove("address").remove("secret").commit()
        store.pushId = "id-old"
        fake.pushDevices["id-old"] = JSONObject()
        val model = AppModel(app)
        assertNull("要重新登录", model.session)
        val end = System.currentTimeMillis() + 5000
        while (fake.pushDevices.isNotEmpty() && System.currentTimeMillis() < end) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        assertEquals("让原来的服务器停止推送", 0, fake.pushDevices.size)
        assertEquals(emptyList<String>(), listOf("server", "password", "lastMailId").filter(prefs::contains))
    }

    private fun aboutNotice(id: Long, title: String, body: String, alert: Boolean, about: String, buttons: String = "[]") = Push.parseNotice(
        JSONObject().put("title", title).put("body", body).put("noticeId", id).put("sourceName", "Komari").put("kind", "komari").put("alert", alert).put("about", JSONObject(about)).put("buttons", org.json.JSONArray(buttons)),
    )!!

    /** 展开后的通知里显示的文字，隐藏的不算。 */
    private fun texts(notice: com.norhaven.app.data.Notice): List<String> {
        val root = Notifier.expanded(app, notice)!!.apply(app, android.widget.FrameLayout(app))
        fun walk(view: android.view.View): List<String> = when {
            view.visibility != android.view.View.VISIBLE -> emptyList()
            view is android.widget.TextView -> listOf("${view.text}").filter { it.isNotEmpty() }
            view is android.view.ViewGroup -> (0 until view.childCount).flatMap { walk(view.getChildAt(it)) }
            else -> emptyList()
        }
        return walk(root)
    }

    @Test
    fun `通知展开后有两个按钮，数值放在右边`() {
        val disk = aboutNotice(7, "伦敦 01 硬盘 91%", "超过 85%", true, """{"type":"node","service":"k1","id":"n7","name":"伦敦 01"}""")
        assertEquals(setOf("伦敦 01 硬盘", "91%", "超过 85%", "1 小时内别提醒", "知道了"), texts(disk).toSet())
        val site = aboutNotice(8, "网盘 打不开", "10 秒内没有回应", true, """{"type":"site","service":"w1","id":"2","name":"网盘"}""")
        assertEquals(setOf("网盘 打不开", "10 秒内没有回应", "查看网址", "知道了"), texts(site).toSet())
        val brief = aboutNotice(9, "今天有 2 件事", "香港 VPS 明天到期", false, """{"type":"brief"}""")
        assertTrue(texts(brief).containsAll(listOf("知道了", "打开总览")))
        val back = aboutNotice(10, "伦敦 01 硬盘恢复正常", "", false, """{"type":"node","service":"k1","id":"n7","name":"伦敦 01"}""")
        assertNull("恢复的通知没有要做的事，用系统样式", Notifier.expanded(app, back))
    }

    @Test
    fun `脚本的按钮只打开 App，不在通知栏里直接执行`() {
        val notice = aboutNotice(11, "SSH 登录", "root 登录成功", false, "{}", """["🚫 封禁 IP","✅ 是我本人"]""")
        assertEquals(setOf("SSH 登录", "root 登录成功", "封禁 IP", "是我本人"), texts(notice).toSet())
        val root = Notifier.expanded(app, notice)!!.apply(app, android.widget.FrameLayout(app))
        val before = fake.requests.size
        root.findViewById<android.view.View>(R.id.notice_first).performClick()
        val started = org.robolectric.Shadows.shadowOf(app).nextStartedActivity
        assertEquals(MainActivity::class.java.name, started.component?.className)
        assertNull("没有发广播去执行", org.robolectric.Shadows.shadowOf(app).broadcastIntents.firstOrNull { it.component?.className?.contains("NoticeReceiver") == true })
        assertEquals("服务器没有收到操作", before, fake.requests.size)
    }

    /** 提示要在主线程上显示，等的时候让主线程继续运行。 */
    private fun finish(job: kotlinx.coroutines.Job) {
        val end = System.currentTimeMillis() + 5000
        while (!job.isCompleted && System.currentTimeMillis() < end) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue("没有按时完成", job.isCompleted)
    }

    @Test
    fun `通知上的“1 小时内别提醒”和“知道了”不用打开 App`() {
        val added = fake.hub.add("svc-k1", "伦敦 01 硬盘 91%", "超过 85%", 0, alert = true)
        val id = added.getLong("id")
        val notice = aboutNotice(id, "伦敦 01 硬盘 91%", "超过 85%", true, """{"type":"node","service":"k1","id":"n7","name":"伦敦 01"}""")
        val root = Notifier.expanded(app, notice)!!.apply(app, android.widget.FrameLayout(app))
        fun pressed(view: Int): Intent {
            root.findViewById<android.view.View>(view).performClick()
            return org.robolectric.Shadows.shadowOf(app).broadcastIntents.last()
        }
        finish(com.norhaven.app.notify.NoticeReceiver.handle(app, pressed(R.id.notice_first)))
        assertEquals(3600L, fake.bodies.getValue("POST /api/hub/services/k1/nodes/n7/pause").getLong("seconds"))
        assertFalse(added.getBoolean("unread"))
        added.put("unread", true)
        finish(com.norhaven.app.notify.NoticeReceiver.handle(app, pressed(R.id.notice_second)))
        assertFalse(added.getBoolean("unread"))
    }

    @Test
    fun `Norhaven 停了时，别的机器发来的提醒照样显示，恢复后收起`() = runBlocking {
        fun watch(title: String) = JSONObject().put("title", title).put("body", "家里的 NAS 连续 3 次没有连上").put("kind", "norhaven").put("sourceName", "Norhaven").put("alert", true).put("silent", false).put("nightMute", false).toString().toByteArray()
        Push.onContent(app, watch("Norhaven 连不上"))!!.join()
        assertEquals("Norhaven 连不上", shown.single().notification.extras.getString("android.title"))
        NoticeWatcher.check(app, session)
        assertEquals("查询时不会把它收掉", 1, shown.size)
        Push.onContent(app, watch("Norhaven 已恢复"))?.join()
        assertTrue(shown.none { it.notification.extras.getString("android.title") == "Norhaven 连不上" })
    }

    @Test
    fun `关闭通知后不再提醒，并从服务器移除`() {
        sync()
        store.notify = false
        assertNull(Push.onContent(app, payload(99, "112233")))
        runBlocking { Push.stop(app, session).join() }
        assertTrue(registrar.unregistered)
        assertEquals(0, fake.pushDevices.size)
        assertNull(store.pushId)
    }

    @Test
    fun `验证码按实时通知发出，到时间后变回普通通知`() {
        val mail = Push.parseNotice(JSONObject(String(payload(7, "112233"))))!!
        val notification = Notifier.mail(app, mail, codeOnLockScreen = true, island = true)
        assertTrue(NotificationCompat.isRequestPromotedOngoing(notification))
        assertEquals("112 233", NotificationCompat.getShortCriticalText(notification))
        assertTrue(notification.flags and NotificationCompat.FLAG_ONGOING_EVENT != 0)
        val hidden = Notifier.mail(app, mail, codeOnLockScreen = false, island = true)
        assertEquals("锁屏不显示验证码时，岛上也不显示", "验证码", NotificationCompat.getShortCriticalText(hidden))

        app.getSystemService(NotificationManager::class.java).notify("notice", 7, notification)
        Notifier.leaveIsland(app, 7)
        val after = shown.single().notification
        assertFalse(NotificationCompat.isRequestPromotedOngoing(after))
        assertEquals(0, after.flags and NotificationCompat.FLAG_ONGOING_EVENT)
        assertEquals("验证码 112 233", after.extras.getString("android.title"))
    }
}
