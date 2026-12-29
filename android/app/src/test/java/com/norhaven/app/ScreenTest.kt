package com.norhaven.app

import com.norhaven.app.data.MAILPIT
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.assertIsDisplayed
import android.app.Application
import android.app.NotificationManager
import android.os.Looper
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.click
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.norhaven.app.data.Session
import com.norhaven.app.data.Store
import com.norhaven.app.notify.EXTRA_KIND
import com.norhaven.app.notify.EXTRA_MAIL
import com.norhaven.app.notify.EXTRA_SERVICE
import com.norhaven.app.notify.Push
import com.norhaven.app.notify.PushState
import com.norhaven.app.ui.SystemState
import kotlinx.coroutines.runBlocking
import com.github.takahirom.roborazzi.captureScreenRoboImage
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** 用示例服务器走一遍主要操作，并保存每个页面的截图。 */
@OptIn(ExperimentalTestApi::class)
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
class ScreenTest(theme: String) : ScreenCase(theme) {
    @Test
    fun `登录`() {
        start(signedIn = false)
        shot("login")
        rule.onAllNodes(hasSetTextAction())[0].performTextInput(fake.url)
        rule.onAllNodes(hasSetTextAction())[1].performTextInput("wrong")
        tap("登录")
        waitFor("密码不正确")
        shot("login-error")
        rule.onAllNodes(hasSetTextAction())[1].performTextInput("x")
        fake.password = "wrongx"
        tap("登录")
        waitFor("个新验证码")
        assertEquals(Session(fake.url, "wrongx"), Store(app).session())
    }

    @Test
    fun `登录时填成别的地址，不会存下来`() {
        start(signedIn = false)
        fake.product = null
        rule.onAllNodes(hasSetTextAction())[0].performTextInput(fake.url)
        rule.onAllNodes(hasSetTextAction())[1].performTextInput(FakeServer.PASSWORD)
        tap("登录")
        waitFor("这不是 Norhaven 服务器的地址")
        shot("login-address")
        assertNull(Store(app).session())
        fake.product = "别的程序"
        tap("登录")
        waitFor("这不是 Norhaven 服务器的地址")
        fake.garbage = "<html>"
        tap("登录")
        waitFor("这不是 Norhaven 服务器的地址")
        fake.garbage = null
        fake.product = "Norhaven"
        tap("登录")
        waitFor("个新验证码")
    }

    @Test
    fun `首页复制验证码并打开邮件`() {
        start()
        waitFor("2 个新验证码")
        waitFor("4 封未读")
        waitFor("东京 02 离线")
        shot("home")
        rule.onNodeWithContentDescription("复制验证码 640271").performClick()
        assertEquals("640271", clipboard())
        waitFor("已复制 640271")
        rule.onAllNodesWithText("云杉笔记", substring = true).onFirst().performClick()
        waitFor("你正在登录云杉笔记")
        rule.mainClock.advanceTimeBy(4000)
        shot("detail")
        rule.onNodeWithContentDescription("返回").performClick()
        waitFor("3 封未读")
    }

    @Test
    fun `点底部栏及其四周不会打开后面的邮件`() {
        repeat(20) { fake.add("发件人 $it <a@example.com>", "邮件 $it", 3000L + it, unread = false) }
        start()
        waitFor("个新验证码")
        openMail()
        waitFor("今天")
        val density = app.resources.displayMetrics.density
        // 从底部栏上沿外 10dp 到屏幕最下方，横向每 8dp 点一次；最右侧是写邮件按钮，不在此列。
        for (up in listOf(76, 70, 45, 14, 8, 2)) {
            for (x in 4..300 step 8) {
                rule.onRoot().performTouchInput { click(Offset(x * density, height - up * density)) }
                rule.runOnIdle { assertNull("距底部 ${up}dp、左侧 ${x}dp 处误触了邮件", model.mail.detail) }
                if (model.tab != Tab.INBOX) rule.runOnIdle { model.tab = Tab.INBOX }
                if (model.hub.opened != null || model.hub.openNode != null) error("距底部 ${up}dp、左侧 ${x}dp 处误触了别的页面")
            }
        }
    }

    @Test
    fun `返回键逐层关闭，先关最上面的邮件`() {
        start()
        waitFor("个新验证码")
        fun back() {
            rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
            rule.waitForIdle()
        }
        rule.runOnIdle { model.settings = SettingsPage.MAIN }
        rule.waitForIdle()
        rule.runOnIdle { model.openSettings(SettingsPage.NOTIFY) }
        rule.waitForIdle()
        rule.runOnIdle { model.mail.open(6) }
        rule.waitForIdle()
        back()
        assertNull(model.mail.detail)
        assertEquals(SettingsPage.NOTIFY, model.settings)
        back()
        assertEquals(SettingsPage.MAIN, model.settings)
        back()
        assertNull(model.settings)
    }

    @Test
    fun `往下翻时悬浮最新验证码，可直接复制`() {
        repeat(20) { fake.add("发件人 $it <a@example.com>", "邮件 $it", 3000L + it, unread = false) }
        start()
        waitFor("个新验证码")
        assertTrue(rule.onAllNodesWithContentDescription("复制最新验证码").fetchSemanticsNodes().isEmpty())
        openMail()
        waitFor("登录验证码")
        assertTrue(rule.onAllNodesWithContentDescription("复制最新验证码").fetchSemanticsNodes().isEmpty())
        repeat(3) { rule.onRoot().performTouchInput { swipeUp(startY = height * 0.7f, endY = height * 0.1f) } }
        waitUntil { rule.onAllNodesWithContentDescription("复制最新验证码").fetchSemanticsNodes().isNotEmpty() }
        shot("inbox-floating")
        rule.onNodeWithContentDescription("复制最新验证码").performClick()
        assertEquals("640271", clipboard())
    }

    @Test
    fun `滑一点露出按钮，点了才执行，删除后可以撤销`() {
        start()
        waitFor("个新验证码")
        openMail()
        waitFor("今天")
        fun row() = rule.onAllNodesWithText("云杉笔记").onFirst()
        row().performTouchInput { swipeRight(startX = 0f, endX = 25f * density, durationMillis = 400) }
        rule.waitForIdle()
        assertNull("滑一点不能打开邮件", model.mail.detail)
        assertEquals("滑一点会弹回，只剩验证码卡片上的两个", 2, rule.onAllNodesWithText("复制").fetchSemanticsNodes().size)
        row().performTouchInput { swipeRight(startX = 0f, endX = 110f * density) }
        rule.waitForIdle()
        assertNull("滑动本身不能复制", clipboard())
        shot("inbox-swipe")
        rule.onAllNodesWithText("复制").onLast().assertHeightIsAtLeast(56.dp).performClick()
        rule.waitForIdle()
        assertEquals("640271", clipboard())
        assertNull("滑动不能打开邮件", model.mail.detail)
        row().performTouchInput { swipeLeft(startX = 150f * density, endX = 40f * density) }
        rule.waitForIdle()
        row().performClick()
        rule.waitForIdle()
        assertNull("展开时点邮件只会收起", model.mail.detail)
        row().performTouchInput { swipeLeft(startX = 150f * density, endX = 40f * density) }
        rule.waitForIdle()
        val before = model.mail.inbox.items.map { it.id }
        val id = model.mail.inbox.items.first { it.sender == "云杉笔记" }.id
        tap("删除")
        waitFor("撤销")
        shot("undo")
        assertEquals("先从列表里拿掉", before.size - 1, model.mail.inbox.items.size)
        assertTrue("能撤销时还没真正删除", fake.mails.any { it.getLong("id") == id })
        tap("撤销")
        gone("撤销")
        assertEquals("放回原来的位置", before, model.mail.inbox.items.map { it.id })
        rule.runOnIdle { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(8)) }
        settle()
        assertTrue("撤销后不会再删除", fake.mails.any { it.getLong("id") == id })
    }

    @Test
    fun `滑过半行直接删除，几秒后才真正执行`() {
        start()
        waitFor("个新验证码")
        openMail()
        waitFor("今天")
        val unread = model.mail.home.unreadTotal
        val id = model.mail.inbox.items.first { it.sender == "云杉笔记" }.id
        fun remove() = rule.onAllNodesWithText("云杉笔记").onFirst().performTouchInput { swipeLeft(startX = 220f * density, endX = -140f * density) }
        remove()
        waitUntil { model.undo != null }
        rule.mainClock.autoAdvance = false
        rule.mainClock.advanceTimeBy(400)
        captureScreenRoboImage("build/shots/undo-ring.png")
        rule.mainClock.autoAdvance = true
        assertTrue("不再弹框确认", rule.onAllNodesWithText("无法恢复", substring = true).fetchSemanticsNodes().isEmpty())
        assertTrue(fake.mails.any { it.getLong("id") == id })
        assertEquals(unread - 1, model.mail.home.unreadTotal)
        // 等待期间刷新，不能又冒出来。
        rule.runOnIdle { model.mail.loadInbox(reset = false) }
        settle()
        assertTrue(model.mail.inbox.items.none { it.id == id })
        waitUntil { fake.mails.none { it.getLong("id") == id } }
        settle()
        assertNull(model.undo)
        assertEquals("未读只减一次", unread - 1, model.mail.home.unreadTotal)
        assertTrue(model.mail.inbox.items.none { it.id == id })
    }

    @Test
    fun `连着删除时上一封马上执行，离开时不再等待`() {
        start()
        waitFor("个新验证码")
        openMail()
        waitFor("今天")
        val (first, second) = model.mail.inbox.items.take(2)
        rule.runOnIdle { model.mail.remove(first) }
        rule.runOnIdle { model.mail.remove(second) }
        waitUntil { fake.mails.none { it.getLong("id") == first.id } }
        assertTrue(fake.mails.any { it.getLong("id") == second.id })
        rule.runOnIdle { model.finishUndo() }
        waitUntil { fake.mails.none { it.getLong("id") == second.id } }
    }

    @Test
    fun `在页面上左右滑动切换页签`() {
        start()
        waitFor("个新验证码")
        openMail()
        waitFor("今天")
        fun onHeader(left: Boolean) = rule.onAllNodesWithText("今天收到", substring = true).onFirst().performTouchInput { if (left) swipeLeft(startX = 260f * density, endX = -20f * density) else swipeRight(startX = 0f, endX = 280f * density) }
        onHeader(left = false)
        settle()
        assertEquals("第一页不能再往前", Tab.INBOX, model.tab)
        onHeader(left = true)
        waitUntil { model.tab == Tab.DUCK }
        settle()
        rule.onNodeWithText("Duck 地址").performTouchInput { swipeLeft(startX = 260f * density, endX = -20f * density) }
        waitUntil { model.tab == Tab.BOXES }
        waitFor("info.work@mail.example")
        settle()
        // 这里的行没有滑动操作，在行上滑也能切换。
        rule.onNodeWithText("info.work@mail.example").performTouchInput { swipeRight(startX = 0f, endX = 280f * density) }
        waitUntil { model.tab == Tab.DUCK }
        assertNull("只切换页面，不能打开邮箱", model.mail.scope)
        dock(Tab.INBOX)
        assertNull("不能误删邮件", model.undo)
        // 滑一点点会弹回。
        rule.onAllNodesWithText("今天收到", substring = true).onFirst().performTouchInput { swipeLeft(startX = 100f * density, endX = 40f * density, durationMillis = 900) }
        settle()
        assertEquals(Tab.INBOX, model.tab)
    }

    @Test
    fun `邮箱页点一个只看它的邮件，长按管理`() {
        start()
        waitFor("个新验证码")
        openMail()
        dock(Tab.BOXES)
        waitFor("info.work@mail.example")
        waitFor("3 未读")
        shot("boxes")
        rule.onNodeWithContentDescription("搜索").performClick()
        rule.onNode(hasSetTextAction()).performTextInput("work")
        gone("test@pit.example")
        rule.onNodeWithText("info.work@mail.example").performTouchInput { longClick() }
        waitFor("通讯规则")
        rule.onNodeWithContentDescription("关闭").performClick()
        gone("通讯规则")
        rule.onNodeWithText("info.work@mail.example").performClick()
        waitUntil { model.tab == Tab.INBOX && model.mail.scope?.email == "info.work@mail.example" }
        // 换了页面就结束搜索。
        waitUntil { model.mail.boxKeyword.isEmpty() }
        rule.onAllNodesWithText("info.work@mail.example").onLast().performClick()
        waitFor("全部邮箱")
        shot("scope")
        tap("全部邮箱")
        waitUntil { model.mail.scope == null }
        dock(Tab.BOXES)
        rule.onNodeWithContentDescription("新建邮箱").performClick()
        waitFor("创建并复制")
    }

    private fun startWithManyMails() {
        repeat(90) { fake.add("发件人 $it <a$it@many.example>", "旧邮件 $it", 5000L + it, unread = false) }
        start()
        waitFor("个新验证码")
    }

    private fun showOneMailboxThenAll() {
        waitUntil { model.mail.mailboxes.isNotEmpty() }
        change { model.mail.chooseScope(model.mail.mailboxes.first { it.connectionId == MAILPIT }) }
        change { model.mail.chooseScope(null) }
    }

    @Test
    fun `收件切换邮箱和筛选后回到顶部`() {
        startWithManyMails()
        openMail()
        waitFor("今天")
        showOneMailboxThenAll()
        rule.onNodeWithText("登录验证码").assertIsDisplayed()
        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(30)
        change { model.mail.chooseFilter(model.mail.filters.first { it.kind == FilterKind.UNREAD }) }
        change { model.mail.chooseFilter(MailModel.ALL) }
        rule.onNodeWithText("登录验证码").assertIsDisplayed()
        // 在别的页面切换邮箱，回来时也在顶部。
        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(30)
        switchTo("总览")
        showOneMailboxThenAll()
        openMail()
        rule.waitForIdle()
        rule.onNodeWithText("登录验证码").assertIsDisplayed()
    }

    @Test
    fun `Duck 切换账号后回到顶部`() {
        repeat(90) { fake.addDuck("old-$it@duck.com", "info@mail.example", null, 9000L + it) }
        start()
        waitFor("个新验证码")
        openDuck()
        waitFor("maple-river-tide@duck.com")
        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(30)
        change { model.mail.chooseDuckAccount(model.mail.duckAccounts.last().id) }
        change { model.mail.chooseDuckAccount(null) }
        rule.onNodeWithText("maple-river-tide@duck.com").assertIsDisplayed()
    }

    @Test
    fun `长按邮件弹出操作`() {
        start()
        waitFor("个新验证码")
        openMail()
        waitFor("今天")
        rule.onAllNodesWithText("云杉笔记").onFirst().performTouchInput { longClick() }
        waitFor("复制验证码")
        shot("inbox-menu")
        tap("复制验证码")
        assertEquals("640271", clipboard())
        assertNull(model.mail.detail)
    }

    @Test
    fun `收件箱筛选搜索和删除`() {
        start()
        waitFor("个新验证码")
        openMail()
        waitFor("今天")
        shot("inbox")
        tap("验证码")
        waitUntil { model.mail.inbox.loaded && model.mail.inbox.items.size == 2 }
        tap("全部")
        rule.onNodeWithContentDescription("搜索").performClick()
        rule.onNode(hasSetTextAction()).performTextInput("账单")
        waitUntil { model.mail.inbox.loaded && model.mail.inbox.items.size == 1 }
        shot("search")
        tap("账单通知")
        waitFor("你正在登录云杉笔记")
        rule.onNodeWithContentDescription("删除邮件").performClick()
        waitUntil { model.mail.detail == null }
        waitFor("撤销")
        shot("delete")
        waitUntil { fake.mails.none { it.getLong("id") == 6L } }
    }

    @Test
    fun `生成 Duck 地址并复制`() {
        start()
        waitFor("个新验证码")
        openDuck()
        waitFor("maple-river-tide@duck.com")
        shot("duck-list")
        rule.onNodeWithContentDescription("生成 Duck 地址").performClick()
        waitFor("使用的账号")
        shot("duck")
        tap("不指定")
        waitFor("转发到哪个邮箱")
        shot("duck-forward")
        tap("info.work@mail.example")
        rule.onNodeWithContentDescription("例如注册用途").performTextInput("测试")
        tap("生成并复制")
        waitFor("fresh-pine-owl@duck.com")
        assertEquals("fresh-pine-owl@duck.com", clipboard())
        assertEquals("info.work@mail.example", fake.duck.last().getString("forwarding_mailbox_email"))
        assertEquals("测试", fake.duck.last().getString("note"))
    }

    @Test
    fun `设置从头像进入，开关会保存，退出后清除密码`() {
        start()
        system = SystemState(notificationsAllowed = false, backgroundAllowed = false, islandAllowed = false)
        waitFor("个新验证码")
        rule.onNodeWithContentDescription("设置，有问题需要处理").performClick()
        Store(app).logPush(2085, "已显示")
        waitFor("需要处理")
        shot("settings")
        assertTrue("总览只有值，没有开关", rule.onAllNodes(isToggleable()).fetchSemanticsNodes().isEmpty())
        fun reveal(text: String) {
            rule.onAllNodes(hasScrollToNodeAction()).onLast().performScrollToNode(hasText(text))
            rule.waitForIdle()
        }
        fun enter(title: String, page: SettingsPage) {
            reveal(title)
            tap(title)
            assertEquals(page, model.settings)
        }
        fun leave() {
            rule.onAllNodesWithContentDescription("返回").onLast().performClick()
            waitUntil { model.settings == SettingsPage.MAIN }
        }

        enter("通知总开关", SettingsPage.NOTIFY)
        waitFor("系统没有允许 Norhaven 发通知")
        shot("settings-notify-blocked")
        rule.runOnIdle { system = SystemState() }
        rule.waitForIdle()
        shot("settings-notify")
        leave()

        rule.runOnIdle { Push.state.value = PushState(error = "手机连不上谷歌推送服务") }
        enter("接收方式", SettingsPage.CONNECT)
        waitFor("手机连不上谷歌推送服务")
        shot("settings-push-failed")
        rule.runOnIdle { Push.state.value = PushState(ready = true) }
        waitFor("正常")
        shot("settings-connect")
        leave()

        enter("外观", SettingsPage.LOOK)
        shot("settings-look")
        leave()
        enter("图标", SettingsPage.ICON)
        shot("settings-icon")
        leave()
        enter("手感", SettingsPage.FEEL)
        shot("settings-feel")
        tap("按键震动")
        assertEquals(false, Store(app).feel)
        leave()
        enter("安全", SettingsPage.LOCK)
        shot("settings-lock")
        leave()
        enter("推送记录", SettingsPage.LOG)
        waitFor("通知编号 2085")
        shot("settings-log")
        leave()
        assertTrue("顶部是 App 自己，不显示服务器域名", rule.onAllNodesWithText("版本 ${BuildConfig.VERSION_NAME}").fetchSemanticsNodes().size == 1)
        enter("Norhaven", SettingsPage.ABOUT)
        waitFor("项目主页")
        shot("settings-about")
        leave()
        reveal("退出登录")
        shot("settings-bottom")
        rule.runOnIdle { model.settings = null }
        gone("退出登录")
        openMail()
        dock(Tab.MAIL_SET)
        waitFor("1 个在线")
        shot("settings-mail")
        find("打开网页版")
        shot("settings-mail-bottom")
        press("验证码")
        waitFor("锁屏显示验证码")
        shot("settings-codes")
        tap("锁屏显示验证码")
        assertEquals(false, Store(app).codeOnLockScreen)
        back()
        waitUntil { model.settings == null }
        assertTrue("Mailpit 有自己的模块，这里不设置", rule.onAllNodesWithText("Mailpit", substring = true).fetchSemanticsNodes().isEmpty())
        model.logout()
        waitFor("连接到你自己的服务器")
        assertNull(Store(app).session())
    }

    @Test
    fun `新建、改规则和删除 Claw 邮箱`() {
        start()
        waitFor("个新验证码")
        openMail()
        dock(Tab.BOXES)
        waitUntil { model.mail.server.connections != null }
        waitFor("info.work@mail.example")
        fun menu(email: String) {
            find(email)
            rule.onAllNodesWithText(email).onLast().performTouchInput { longClick() }
            waitFor("查看邮件")
        }
        rule.onNodeWithContentDescription("新建邮箱").performClick()
        type("例如 shop", "Shop 1")
        waitFor("info.shop1@mail.example")
        shot("claw-create")
        submit("创建并复制", "已创建并复制")
        assertEquals("info.shop1@mail.example", clipboard())
        gone("创建并复制")

        menu("info.shop1@mail.example")
        shot("claw-actions")
        tap("通讯规则")
        tap("开放外部通信")
        shot("claw-rules")
        submit("保存", "已保存通讯规则")
        val rules = fake.bodies["POST /api/mailboxes/new/comm-settings"]!!
        assertEquals("[2, 1, 0]", listOf("commLevel", "extReceiveType", "extSendType").map(rules::getInt).toString())

        gone("查看邮件")
        menu("info.shop1@mail.example")
        tap("删除邮箱")
        waitFor("之后不能再收发邮件")
        assertEquals("确认前不能删除", 4, fake.mailboxes.size)
        submit("删除", "已删除 info.shop1@mail.example")
        assertEquals(3, fake.mailboxes.size)

        gone("查看邮件")
        menu("info@mail.example")
        assertTrue("主邮箱不能删除", rule.onAllNodesWithText("删除邮箱").fetchSemanticsNodes().isEmpty())
        tap("查看邮件")
        waitUntil { model.tab == Tab.INBOX && model.mail.scope?.email == "info@mail.example" }
    }

    @Test
    fun `邮箱页下拉时从 Claw 重新读取`() {
        start()
        waitFor("个新验证码")
        openMail()
        dock(Tab.BOXES)
        fake.requests.clear()
        fake.mailboxes += JSONObject(fake.mailboxes.first().toString()).put("id", "later").put("email", "info.later@mail.example")
        rule.runOnIdle { model.pull() }
        waitFor("info.later@mail.example")
        waitUntil { fake.requests.any { it.startsWith("GET /api/mailboxes?") && "sync=true" in it && "connectionId=claw-1" in it } }
        settle()
        assertTrue("断开的账号读不了", fake.requests.none { "claw-2" in it && "sync=true" in it })
    }

    @Test
    fun `绑定、查看、断开和删除 Claw 连接`() {
        openPage(SettingsPage.CLAW_LINK, "主连接")
        shot("connections")
        tap("主连接")
        waitFor("登录已过期")
        waitFor("1 / 2 正常")
        shot("connection")
        assertTrue("在线时不能删除", rule.onAllNodesWithText("删除").fetchSemanticsNodes().isEmpty())
        tap("断开")
        waitFor("需要时可以重新绑定")
        submit("断开", "已断开 主连接")
        waitUntil { rule.onAllNodesWithText("刷新连接").fetchSemanticsNodes().isEmpty() }
        tap("old@163.com")
        tap("删除")
        waitFor("不会注销 Claw 账号")
        submit("删除", "已删除 old@163.com")
        assertEquals(1, fake.connections.size)

        waitUntil { rule.onAllNodesWithText("刷新连接").fetchSemanticsNodes().isEmpty() }
        tap("添加账号")
        type("账号名", "New＠163.com")
        tap("发送验证码")
        waitFor("重新发送验证码")
        assertEquals("new@163.com", fake.bodies["POST /api/connections/send-code"]!!.getString("email"))
        type("验证码", "12 34a56")
        shot("bind")
        submit("绑定", "已绑定，同步了 2 个邮箱")
        assertEquals("123456", fake.bodies["POST /api/connections/verify-code"]!!.getString("code"))
    }

    @Test
    fun `保存同步和网络设置`() {
        openPage(SettingsPage.SYNC, "断线重连")
        shot("sync")
        tap("每 5 分钟")
        waitUntil { fake.sync.getString("inboxSyncInterval") == "300" }
        assertEquals("standard", fake.sync.getString("reconnectMode"))

        rule.runOnIdle { model.settings = SettingsPage.MAIL_NETWORK }
        waitFor("ClawEmail 访问 Duck")
        shot("network")
        fake.failures["PUT /api/system/network-settings"] = org.json.JSONObject("""{"detail":[{"loc":["body","proxyUrl"],"msg":"Input should be a valid URL, relative URL without a base"}]}""")
        type("http://host.docker.internal:7890", "abc")
        submit("保存", "代理地址格式不正确")
        shot("network-error")
        fake.failures.clear()
        submit("保存", "已保存")
        assertEquals("abc", fake.network.getString("proxyUrl"))
        assertEquals("Norhaven 自己的不受影响", "", fake.ownNetwork.getString("proxyUrl"))

        rule.runOnIdle { model.settings = SettingsPage.NETWORK }
        waitFor("接入的服务")
        shot("network-own")
        type("http://host.docker.internal:7890", "http://127.0.0.1:7890")
        // 上一次的提示还没消失时也能提交，以服务器收到的为准。
        rule.onAllNodesWithText("保存").onLast().performClick()
        waitUntil { fake.ownNetwork.getString("proxyUrl") == "http://127.0.0.1:7890" }
        assertEquals("abc", fake.network.getString("proxyUrl"))
    }

    @Test
    fun `设置 Telegram 和移除通知设备`() {
        openPage(SettingsPage.TELEGRAM, "转发通知")
        shot("telegram-own")
        assertTrue("命令和公网地址只属于邮件", rule.onAllNodesWithText("公网地址", substring = true).fetchSemanticsNodes().isEmpty())
        type("私聊、群组或频道的编号", "1")
        rule.onAllNodesWithText("保存").onLast().performScrollToIfNeeded().performClick()
        waitUntil { fake.bodies["PUT /api/telegram/settings"] != null }
        assertEquals(setOf("enabled", "chatId"), fake.bodies["PUT /api/telegram/settings"]!!.keys().asSequence().toSet())
        assertEquals("10086", fake.telegram.getString("chatId"))
        rule.runOnIdle { model.settings = SettingsPage.MAIL_TELEGRAM }
        waitFor("转发新邮件")
        shot("telegram")
        tap("纯文本")
        rule.onAllNodesWithText("保存").onLast().performScrollToIfNeeded().performClick()
        waitUntil { fake.telegram.getString("messageFormat") == "plain" }
        settle()
        val saved = fake.bodies["PUT /api/telegram/settings"]!!
        assertEquals("plain", saved.getString("messageFormat"))
        assertTrue("没填 Token 时保留原来的", !saved.has("botToken"))
        submit("安装命令", "已安装邮件命令")
        waitFor("卸载命令")
        type("要发送到 Telegram 的内容", "你好")
        shot("telegram-bottom")
        submit("发送", "已发送到 Telegram")
        assertEquals("你好", fake.bodies["POST /api/telegram/send"]!!.getString("text"))

        rule.runOnIdle { model.settings = SettingsPage.DEVICES }
        waitFor("Windows · Chrome")
        shot("devices")
        tap("Windows · Chrome")
        submit("移除", "已移除 Windows · Chrome")
        assertTrue(fake.devices.isEmpty())
    }

    @Test
    fun `管理 Duck 账号和地址`() {
        openPage(SettingsPage.DUCK, "主账号")
        shot("duck-accounts")
        tap("添加账号")
        type("例如主账号", "工作")
        type("从 DuckDuckGo 扩展的请求里复制", "token-for-test-only")
        submit("保存", "已添加 工作")
        waitUntil { rule.onAllNodesWithText("Bearer Token").fetchSemanticsNodes().isEmpty() }
        tap("备用账号")
        tap("删除账号")
        waitFor("已生成的地址仍会继续转发")
        submit("删除", "已删除 备用账号")
        assertEquals(listOf("main", "added"), fake.accounts.map { it.getString("id") })

        rule.runOnIdle {
            model.settings = null
            model.tab = Tab.DUCK
        }
        waitFor("maple-river-tide@duck.com")
        fun menu() {
            rule.onNodeWithText("maple-river-tide@duck.com").performTouchInput { longClick() }
            rule.waitForIdle()
        }
        menu()
        shot("duck-menu")
        tap("编辑")
        waitFor("OpenAI 密码")
        type("可选", "secret-1")
        shot("duck-edit")
        submit("保存", "已保存")
        assertEquals("secret-1", fake.passwords[1L])
        assertEquals("info@mail.example", fake.duck.first().getString("forwarding_mailbox_email"))
        waitUntil { rule.onAllNodesWithText("编辑地址").fetchSemanticsNodes().isEmpty() }
        menu()
        tap("复制 OpenAI 密码")
        waitUntil { clipboard() == "secret-1" }
        menu()
        tap("删除")
        waitFor("仍会转发邮件")
        shot("duck-undo")
        waitUntil { fake.duck.none { it.getLong("id") == 1L } }
    }

    @Test
    fun `写邮件，关掉后草稿还在`() {
        start()
        waitFor("个新验证码")
        waitUntil { model.mail.mailboxes.isNotEmpty() }
        openMail()
        rule.onNodeWithContentDescription("写邮件").performClick()
        waitFor("收件人")
        type("多个地址用逗号隔开", "a@example.com，b@example.com")
        type("写点什么", "正文")
        shot("compose")
        assertEquals("a@example.com，b@example.com", model.mail.draft.to)
        submit("发送", "已发送")
        val mail = fake.bodies["POST /api/send"]!!
        assertEquals("""["a@example.com","b@example.com"]""", mail.getJSONArray("to").toString())
        assertEquals("info@mail.example", mail.getString("from"))
        assertEquals(Draft(), model.mail.draft)
    }

    @Test
    fun `发送途中关掉面板，失败会提示并保留草稿，成功则清空`() {
        start()
        waitFor("个新验证码")
        waitUntil { model.mail.mailboxes.isNotEmpty() }
        rule.runOnIdle { model.mail.draft = Draft(to = "a@example.com", body = "正文") }
        openMail()
        fun sendAndClose() {
            rule.onNodeWithContentDescription("写邮件").performClick()
            waitFor("收件人")
            fake.delayMs = 700
            rule.onNodeWithText("发送").performScrollToIfNeeded().performClick()
            rule.onNodeWithContentDescription("关闭").performClick()
            waitUntil { rule.onAllNodesWithText("收件人").fetchSemanticsNodes().isEmpty() }
        }
        fake.failures["POST /api/send"] = org.json.JSONObject().put("error", "发信服务暂时不可用")
        sendAndClose()
        waitFor("发信服务暂时不可用")
        assertEquals("a@example.com", model.mail.draft.to)
        fake.failures.clear()
        fake.delayMs = 0
        sendAndClose()
        waitUntil { model.mail.draft == Draft() }
    }

    @Test
    fun `全部已读和清空只处理当前范围`() {
        start()
        waitFor("个新验证码")
        openMail()
        waitFor("今天")
        waitUntil { model.mail.mailboxes.isNotEmpty() }
        rule.onNodeWithContentDescription("更多操作").performClick()
        shot("inbox-more")
        submit("全部标为已读", "已标记 4 封为已读")
        assertTrue(fake.mails.none { it.isNull("read_at") })
        change { model.mail.chooseFilter(model.mail.filters.first { it.kind == FilterKind.CODE }) }
        rule.onNodeWithContentDescription("更多操作").performClick()
        waitFor("切换到“全部”后才能清空")
        tap("清空邮件")
        assertTrue("只看验证码时不能清空", rule.onAllNodesWithText("无法恢复", substring = true).fetchSemanticsNodes().isEmpty())
        submit("全部标为已读", "没有未读邮件")
        change {
            model.mail.chooseFilter(MailModel.ALL)
            model.mail.chooseScope(model.mail.mailboxes.first { it.fromMailpit })
        }
        rule.onNodeWithContentDescription("更多操作").performClick()
        tap("清空邮件")
        waitFor("清空 2 封邮件？")
        shot("inbox-clear")
        assertEquals("确认前不能删除", 9, fake.mails.size)
        submit("清空", "已清空 2 封邮件")
        assertEquals(7, fake.mails.size)
        assertTrue(fake.mails.all { it.getString("connection_id") == "claw-1" })
    }

    @Test
    fun `查看收信统计`() {
        openPage(SettingsPage.STATS, "最近两周收信")
        waitFor("今天")
        shot("stats")
        rule.onNodeWithContentDescription("封，", substring = true).performTouchInput { click(Offset(2f, height / 2f)) }
        waitFor("11 封")
    }

    @Test
    fun `读取服务器设置失败时可以重试`() {
        fake.failures["own GET /api/telegram/settings"] = org.json.JSONObject().put("error", "数据库忙")
        openPage(SettingsPage.TELEGRAM, "数据库忙")
        fake.failures.clear()
        tap("重试")
        waitFor("转发通知")
    }

    @Test
    fun `点开新邮件的提醒，直接看到那封`() = runBlocking {
        val notice = fake.hub.addMailNotice("1", "验证码 640271 · 云杉笔记", "登录验证码\n发给 info@mail.example", "640271")
        start()
        waitFor("个新验证码")
        settle()
        val manager = app.getSystemService(NotificationManager::class.java)
        Push.onContent(app, fake.hub.payload(notice))!!.join()
        val shown = manager.activeNotifications.single { it.tag == "notice" }
        assertEquals("复制验证码", shown.notification.actions.single().title)
        val intent = org.robolectric.Shadows.shadowOf(shown.notification.contentIntent).savedIntent
        assertEquals(listOf("clawemail", FakeHub.MAIL, "1"), listOf(EXTRA_KIND, EXTRA_SERVICE, EXTRA_MAIL).map(intent::getStringExtra))
        rule.runOnIdle { model.openMail("clawemail", FakeHub.MAIL, "1") }
        waitUntil { model.tab == Tab.INBOX && model.mail.detail != null }
        waitFor("你正在登录云杉笔记")

        rule.runOnIdle { model.enable(model.modules.first { it.kind == Module.MAIL }, false) }
        waitUntil { model.tab == Tab.HOME }
        rule.runOnIdle { model.openMail("clawemail", FakeHub.MAIL, "1") }
        waitFor("邮件已停用或移除")
        assertEquals(Tab.HOME, model.tab)
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun themes() = listOf(arrayOf("light"), arrayOf("dark"))
    }
}
