package com.norhaven.app

import android.content.Intent
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import android.app.Application
import android.appwidget.AppWidgetManager
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.swipeRight
import androidx.core.content.pm.ShortcutManagerCompat
import com.norhaven.app.data.NoticeLevel
import com.norhaven.app.data.HubService
import com.norhaven.app.data.Store
import com.norhaven.app.widget.Skin
import com.norhaven.app.widget.WidgetKind
import com.norhaven.app.widget.WidgetViews
import com.norhaven.app.widget.Widgets
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** 管理中心的各个页面：Komari、通知、服务和相关设置。 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
class HubScreenTest(theme: String) : ScreenCase(theme) {
    private fun go(module: String, text: String) {
        start()
        waitFor("个新验证码")
        switchTo(module)
        waitFor(text)
    }

    private fun backKey() {
        rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
    }

    /** 图的说明里同时有这些内容。 */
    private fun chart(vararg parts: String) =
        rule.onAllNodes(SemanticsMatcher("图上有 ${parts.toList()}") { node -> node.config.getOrNull(SemanticsProperties.ContentDescription)?.any { text -> parts.all { it in text } } == true }).fetchSemanticsNodes().isNotEmpty()

    /** 重新打开 App。 */
    private fun reopen() = AppModel(app)

    @Test
    fun `查看节点、筛选和详情里的曲线`() {
        go("Komari", "7 / 8 在线")
        waitUntil { model.hub.trends.size == 7 }
        shot("komari")
        tap("离线 1")
        waitUntil { model.hub.shownNodes.size == 1 }
        filter("欧洲", "komari-filter")
        assertEquals("选了地区就不再只看离线", listOf("法兰克福 01", "伦敦 01"), model.hub.shownNodes.map { it.name })
        shot("komari-filtered")
        clearFilter()
        assertEquals(8, model.hub.shownNodes.size)
        filter("CPU 占用")
        assertEquals("离线的始终在最前", listOf("东京 02", "伦敦 01", "香港 01"), model.hub.shownNodes.map { it.name }.take(3))
        assertEquals("没登录管理时没有监测", listOf(Tab.KOMARI, Tab.MAP, Tab.KOMARI_SET), model.dockTabs)
        filter("落地")
        waitFor("4 / 4 在线")
        find("洛杉矶 01")
        tap("洛杉矶 01")
        waitFor("本月流量")
        waitUntil { rule.onAllNodesWithText("平均", substring = true).fetchSemanticsNodes().isNotEmpty() || rule.onAllNodesWithContentDescription("平均", substring = true).fetchSemanticsNodes().isNotEmpty() }
        shot("node")
        rule.onNodeWithContentDescription("平均", substring = true).performTouchInput { click(Offset(width * 0.43f, height / 2f)) }
        shot("node-picked")
        tap("网络")
        waitUntil { rule.onAllNodesWithContentDescription("下载 最低", substring = true).fetchSemanticsNodes().isNotEmpty() }
        shot("node-net")
        tap("7 天")
        waitUntil { fake.requests.any { "n3/history?hours=168" in it } }
        tap("延迟")
        waitUntil { chart("上海电信 最低", "上海联通 最低", "广东移动 最低", "IPv6 没有数据") }
        rule.onAllNodesWithText("丢包 0.4%", substring = true).assertCountEquals(1)
        rule.onNodeWithText("不通").performScrollToIfNeeded()
        shot("node-ping")
        tap("广东移动")
        waitUntil { chart("广东移动 最低") && !chart("上海电信") }
        shot("node-ping-one")
        tap("广东移动")
        waitUntil { chart("上海电信 最低", "广东移动 最低") }
        press("提醒方式")
        waitFor("和其他节点一样")
        shot("level")
        tap("静音")
        waitUntil { "silent" in fake.own.setup.toString() }
        waitUntil { rule.onAllNodesWithContentDescription("关闭").fetchSemanticsNodes().isEmpty() }
        settle()
        back()
        waitUntil { model.hub.openNode == null }
    }

    @Test
    fun `节点列表画出最近一小时的延迟和网速`() {
        go("Komari", "7 / 8 在线")
        waitUntil { model.hub.trends.size == 7 }
        settle()
        find("法兰克福 01")
        shot("komari-trends")
        assertTrue(chart("最近 1 小时最低", "毫秒"))
        assertTrue("断过的线路要说明", chart("1 段有不通"))
        assertTrue(chart("最近 1 小时都不通"))
        assertTrue(chart("最近 1 小时平均", "/s"))
        assertEquals("不会跟着节点一起几秒读一次", 1, fake.requests.count { it.endsWith("k1/trends") })
    }

    @Test
    fun `服务器还是旧版时只写数值`() {
        fake.hub.old = true
        go("Komari", "7 / 8 在线")
        waitUntil { "k1" in model.hub.trendless }
        find("上海电信")
        assertFalse(chart("最近 1 小时"))
        find("↓ 下载")
        shot("komari-old")
    }

    @Test
    fun `节点的刷新间隔可以选，下次打开还记得`() {
        go("Komari", "7 / 8 在线")
        dock(Tab.KOMARI_SET)
        find("刷新间隔")
        rule.onNodeWithText("5 秒").assertExists()
        tap("刷新间隔")
        shot("komari-interval")
        tap("30 秒")
        waitUntil { model.nodeSeconds == 30 }
        assertEquals(30, reopen().nodeSeconds)
        shot("komari-set")
    }

    @Test
    fun `通知筛选、查看、标记和删除`() {
        go("通知", "数据库备份完成")
        shot("notices")
        filter("告警", "notice-filter")
        waitUntil { model.hub.notices.loaded && model.hub.notices.items.size == 1 }
        clearFilter()
        waitFor("流量日报")
        rule.onNodeWithText("香港 01，root 登录成功", substring = true).performClick()
        waitFor("复制内容")
        shot("notice")
        waitUntil { fake.hub.notices.none { it.getLong("id") == 5L && it.getBoolean("unread") } }
        tap("复制内容")
        assertEquals("SSH 登录提醒\n香港 01\nroot 登录成功\n来源 203.0.113.8", clipboard())
        rule.onNodeWithContentDescription("关闭").performClick()
        gone("复制内容")
        assertEquals(2, model.hub.unread)

        rule.onNodeWithText("洛杉矶 01，deploy 登录成功", substring = true).performTouchInput { longClick() }
        waitFor("修改提醒方式")
        shot("notice-menu")
        tap("修改提醒方式")
        waitFor("手机不提醒")
        tap("只进列表")
        waitUntil { fake.hub.sources.first().getString("level") == "list" }
        gone("提醒方式")
        rule.onNodeWithText("数据库备份完成").performTouchInput { longClick() }
        tap("删除")
        waitUntil { fake.hub.notices.none { it.getString("title") == "数据库备份完成" } }

        rule.onNodeWithContentDescription("搜索").performClick()
        rule.onNode(hasSetTextAction()).performTextInput("日报")
        waitUntil { model.hub.notices.loaded && model.hub.notices.items.size == 1 }
        tap("取消")
        waitUntil { model.hub.notices.items.size > 1 }
        rule.onNodeWithContentDescription("全部标为已读").performClick()
        waitFor("已标记 2 条为已读")
        assertTrue(fake.hub.notices.none { it.getBoolean("unread") })
    }

    @Test
    fun `脚本菜单逐级打开、返回和确认操作`() {
        fake.hub.addMenu()
        go("SSH 登录提醒", "登记概览")
        shot("menu-home")
        rule.onNodeWithText("安全状态").performScrollTo().performClick()
        waitFor("有服务停止或运行失败")
        shot("menu-security")
        back()
        waitFor("登记概览")
        waitUntil { "refresh_start" in fake.hub.presses }
        rule.onNodeWithText("磁盘状态").performScrollTo().performClick()
        waitFor("两台服务器根分区")
        shot("menu-disk")
        back()
        waitFor("登记概览")
        rule.onNodeWithText("异地备份").performScrollTo().performClick()
        waitFor("每天凌晨自动互备")
        rule.onNodeWithText("立即备份 服务器 A").performScrollTo().performClick()
        waitFor("不能从这里撤回")
        assertTrue("run_backup_a" !in fake.hub.presses)
        tap("执行")
        waitFor("已触发备份")
        rule.onNodeWithText("立即备份 服务器 A").performScrollTo()
        shot("menu-backup")
        assertEquals("结果仍是同一页", 2, model.menu.pages.size)
        back()
        waitFor("登记概览")
        rule.onNodeWithText("取消登记").performScrollTo().performClick()
        waitFor("可取消的配对 2 项")
        shot("menu-remove")
        rule.onAllNodes(hasText("取消登记") and hasClickAction()).onLast().performScrollTo().performClick()
        waitFor("确认取消登记")
        shot("menu-removing")
        back()
        waitFor("可取消的配对")
        waitUntil { fake.hub.presses.any { it.startsWith("cancel:") } }
        waitUntil { model.menu.busy == null }
        assertEquals(2, model.menu.pages.size)
        back()
        waitFor("登记概览")
        fake.hub.menuError = "脚本没有连上，请检查它是否在运行"
        back()
        waitUntil { model.menu.source == null }
        switchTo("SSH 登录提醒")
        waitFor("没能打开")
        shot("menu-offline")
    }

    @Test
    fun `在登录提醒里登记设备`() {
        fake.hub.addMenu()
        go("通知", "desktop-07")
        rule.onNodeWithText("desktop-07", substring = true).performClick()
        waitFor("登记设备与密钥")
        shot("notice-menu-page")
        tap("登记设备与密钥")
        waitFor("请核对设备和完整指纹")
        shot("menu-confirm")
        assertTrue("确认页不是菜单首页", !model.menu.atHome)
        rule.onNodeWithText("取消").assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        tap("复制")
        assertTrue(clipboard()!!.startsWith("SHA256:AbCdEfGh1234"))
        tap("确认登记")
        waitFor("登记成功")
        shot("menu-done")
        assertEquals(listOf("add", "yes"), fake.hub.presses.map { it.substringBefore(':') })
        waitUntil { model.hub.notices.items.first().page!!.buttons[0][0].data == "pending" }
        back()
        waitUntil { model.menu.source == null }
    }

    @Test
    fun `没有接入 Komari 时不列出，从桌面菜单进来会引导去设置`() {
        fake.hub.services.removeIf { it.getString("kind") == "komari" }
        start()
        waitFor("个新验证码")
        waitUntil { model.hub.services != null }
        assertEquals(listOf("邮件", "SSH 登录提醒", "备份脚本"), model.modules.map { it.name })
        rule.runOnUiThread { model.run(Shortcut.SERVERS) }
        waitUntil { model.settings == SettingsPage.ADD }
        settle()
        rule.onNodeWithContentDescription("添加Komari").performClick()
        waitFor("登录管理")
        shot("service-add")
        tap("只查看")
        type("https://status.example.com", "https://bad.example.com")
        submit("测试连接", "连不上这个地址")
        shot("service-error")
        type("https://status.example.com", "/x")
        fake.hub.serviceError = null
        rule.runOnIdle { model.settings = null }
        gone("测试连接")
    }

    @Test
    fun `添加、修改和移除服务`() {
        fake.hub.services.clear()
        addModule("Komari", "登录管理")
        tap("只查看")
        type("https://status.example.com", "https://k.example.com")
        type("公开站点可以留空", "key-for-test")
        submit("测试连接", "连接正常，读到 8 个节点")
        shot("service-tested")
        submit("保存", "已添加 Komari")
        saved()
        assertEquals("key-for-test", fake.bodies["POST /api/hub/services"]!!.getString("secret"))
        waitUntil { rule.onAllNodesWithContentDescription("再加一个Komari").fetchSemanticsNodes().isNotEmpty() }
        rule.runOnIdle { model.settings = null }
        rule.runOnIdle { model.enter(model.modules.first { it.kind == Module.KOMARI }) }
        settle()
        dock(Tab.KOMARI_SET)
        waitFor("已连接")
        shot("module-komari")
        press("名称、地址和密码")
        type("例如 Komari", "2")
        submit("保存", "已保存")
        saved()
        assertTrue("没重新填写时不能清掉原来的密钥", !fake.bodies["PUT /api/hub/services/k1"]!!.has("secret"))
        press("移除模块")
        waitFor("不影响 Komari 本身")
        submit("移除", "已移除")
        assertTrue(fake.hub.services.isEmpty())
        waitUntil { model.tab == Tab.HOME }
        assertTrue(model.modules.none { it.kind == Module.KOMARI })
    }

    @Test
    fun `添加脚本后可以复制地址和 Token`() {
        openPage(SettingsPage.ADD, "已添加")
        waitUntil { model.hub.services != null && model.hub.sources != null }
        settle()
        shot("module-add")
        rule.onAllNodes(hasScrollToNodeAction()).onLast().performScrollToNode(hasContentDescription("再加一个脚本"))
        rule.onNodeWithContentDescription("再加一个脚本").performClick()
        type("例如 SSH 登录提醒", "路由器")
        submit("添加", "已添加路由器")
        waitFor("接收地址")
        gone("添加脚本")
        shot("source")
        rule.onAllNodesWithContentDescription("复制Token").onLast().performScrollToIfNeeded().performClick()
        assertEquals("3234567890:abcdefghijklmnopqrstuvwxyzABCDEFGHI", clipboard())
        tap("Webhook")
        shot("source-webhook")
        rule.onAllNodesWithContentDescription("复制地址").onLast().performScrollToIfNeeded().performClick()
        assertEquals("${fake.url}/api/notify/3234567890:abcdefghijklmnopqrstuvwxyzABCDEFGHI", clipboard())
        rule.onNodeWithText("静音").performScrollToIfNeeded().performClick()
        waitUntil { model.hub.source("new")?.level == NoticeLevel.SILENT && fake.hub.sources.last().getString("level") == "silent" }
        submit("发送测试通知", "已发送测试通知")
        rule.onNodeWithText("重新生成 Token").performScrollToIfNeeded().performClick()
        waitFor("用到它的脚本都要改")
        submit("重新生成", "已更换 Token")
        gone("重新生成 Token？")
        press("移除模块")
        waitFor("脚本不能再发通知")
        submit("移除", "已移除路由器")
        assertEquals(4, fake.hub.sources.size)
        waitUntil { model.settings == SettingsPage.ADD }
    }

    @Test
    fun `停用模块后不显示也不读取，再启用就回来`() {
        fake.hub.addNpm()
        openPage(SettingsPage.MODULES, "固定在最前")
        waitFor("反向代理")
        shot("modules")
        press("反向代理")
        assertNull("在用的服务直接打开它自己的设置", model.settings)
        assertEquals(Tab.NPM_SET, model.tab)
        waitFor("用户和权限")
        shot("npm-set")
        rule.onNodeWithText("启用").performClick()
        waitUntil { fake.hub.services.last().optBoolean("enabled", true).not() }
        waitUntil { model.tab == Tab.HOME }
        settle()
        assertTrue(model.shownModules.none { it.name == "反向代理" })
        assertTrue(model.cards.none { it.name == "反向代理" })
        fake.hub.npm.requests.clear()
        rule.runOnIdle { model.reload() }
        settle()
        assertEquals("停用后不再读取", emptyList<String>(), fake.hub.npm.requests.toList())

        rule.runOnIdle { model.settings = SettingsPage.MODULES }
        waitFor("已停用")
        shot("modules-off")
        press("反向代理")
        waitUntil { model.settings == SettingsPage.MODULE }
        waitFor("移除模块")
        shot("module-off")
        rule.onAllNodesWithText("启用").onLast().performClick()
        waitUntil { fake.hub.services.last().getBoolean("enabled") }
        settle()
        assertTrue(model.shownModules.any { it.name == "反向代理" })
        assertEquals("登录信息没有动", "admin@example.com", fake.hub.services.last().getString("account"))

        rule.runOnIdle { model.enable(model.modules.first { it.name == "备份脚本" }, false) }
        waitUntil { fake.hub.sources.first { it.getString("id") == "backup" }.optBoolean("enabled", true).not() }
    }

    @Test
    fun `底栏只有图标，长按显示名称`() {
        fake.hub.addNpm()
        openPanel("npm", "blog.example.net")
        assertTrue(rule.onAllNodesWithText("访问控制").fetchSemanticsNodes().isEmpty())
        rule.onNodeWithContentDescription("访问控制").performTouchInput { longClick() }
        waitFor("访问控制")
        assertEquals("长按不会切换", Tab.SITES, model.tab)
        dock(Tab.NPM_SET)
        rule.onNodeWithContentDescription("新增站点").performClick()
        waitFor("代理站点")
    }

    @Test
    fun `停用邮件后不再读取和提醒`() {
        start()
        waitFor("个新验证码")
        switchTo("邮件")
        dock(Tab.MAIL_SET)
        waitFor("Claw 连接")
        shot("mail-set")
        rule.onNodeWithText("启用").performClick()
        waitUntil { model.tab == Tab.HOME && !model.mail.on }
        settle()
        assertEquals(listOf("alerts", "notices"), model.cards.map { it.key }.take(2))
        assertTrue(model.shownModules.none { it.kind == Module.MAIL })
        waitUntil { fake.hub.services.first().optBoolean("enabled", true).not() }
        fake.requests.clear()
        rule.runOnIdle { model.reload() }
        settle()
        assertEquals(emptyList<String>(), fake.requests.filter { "/api/mails" in it || "/api/mailboxes" in it || "/api/connections" in it })
        shot("home-no-mail")
        assertEquals("重新打开后仍是停用的", false, reopen().mail.on)

        rule.runOnIdle { model.enable(model.modules.first { it.kind == Module.MAIL }, true) }
        waitFor("个新验证码")
        rule.runOnIdle { model.configure(model.modules.first { it.kind == Module.MAIL }) }
        press("移除模块")
        waitFor("ClawEmail 和里面的邮件不受影响")
        shot("mail-remove")
        submit("移除", "已移除邮件")
        assertTrue(model.modules.none { it.kind == Module.MAIL })
        assertTrue("ClawEmail 里的邮件不动", fake.mails.isNotEmpty())
        assertNull(Store(app).mail)
    }

    private fun input(hint: String, text: String) = rule.onAllNodesWithContentDescription(hint).onLast().performScrollToIfNeeded().performTextInput(text)

    @Test
    fun `添加邮件：密码不对时写在密码下面，连上后就能用`() {
        fake.hub.services.removeIf { it.getString("id") == FakeHub.MAIL }
        fake.hub.sources.removeIf { it.getString("id") == "svc-m1" }
        addModule("邮件", "连接你自己的 ClawEmail")
        shot("mail-login")
        input("ClawEmail 的地址，如 mail.example.com", "nothing.example.com")
        input("登录 ClawEmail 网页版的密码", "wrong")
        rule.onAllNodesWithText("连接").onLast().performScrollToIfNeeded().performClick()
        waitFor("管理密码不正确")
        assertEquals("只在密码下面写一次", 1, rule.onAllNodesWithText("管理密码不正确").fetchSemanticsNodes().size)
        shot("mail-login-error")
        input("登录 ClawEmail 网页版的密码", "x")
        gone("管理密码不正确")
        rule.onAllNodesWithText("连接").onLast().performScrollToIfNeeded().performClick()
        waitFor("这个地址没有找到 ClawEmail")
        rule.onAllNodesWithContentDescription("ClawEmail 的地址，如 mail.example.com").onLast().performTextReplacement("mail.example.com")
        rule.onAllNodesWithText("连接").onLast().performScrollToIfNeeded().performClick()
        saved()
        assertEquals("clawemail 邮件 mail.example.com wrongx", fake.bodies.getValue("POST /api/hub/services/login").run { "${getString("kind")} ${getString("name")} ${getString("baseUrl")} ${getString("password")}" })
        waitUntil { model.mail.on && model.mail.home.loaded }
        rule.runOnIdle { model.settings = null }
        waitFor("个新验证码")
        assertEquals(Module.MAIL, model.modules.first().key)
        assertFalse("密码不能留在手机里", app.dataDir.walk().filter { it.isFile }.any { "wrongx" in it.readBytes().decodeToString() })
        assertEquals("重新打开时不用等服务列表", true, reopen().mail.on)
        rule.runOnIdle { model.settings = SettingsPage.ADD }
        waitFor("已添加")
        assertTrue("只能加一个", rule.onAllNodesWithContentDescription("再加一个邮件").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun `ClawEmail 换了密码后提醒重新填写`() {
        start()
        waitFor("个新验证码")
        settle()
        // 读邮件时才发现密码换了，总览马上跟着变。
        fake.hub.mailLost = true
        rule.runOnIdle { model.mail.reload() }
        waitFor("邮件需要重新登录")
        waitFor("管理密码已更换")
        waitFor("重新登录之前收不到新邮件提醒")
        settle()
        shot("home-mail-login")
        assertEquals("没有邮件可看", false, model.mail.on)
        tap("去填写")
        waitUntil { model.settings == SettingsPage.SERVICE }
        waitFor("管理密码已更换，请重新填写")
        shot("mail-login-again")
        input("登录 ClawEmail 网页版的密码", "new-password")
        rule.onAllNodesWithText("保存").onLast().performScrollToIfNeeded().performClick()
        saved()
        waitFor("个新验证码")
    }

    @Test
    fun `需要处理的可以忽略，能撤销和恢复，解决后再出现时重新提示`() {
        fake.hub.addSubStore()
        start()
        waitFor("流量包 流量只剩 8%")
        settle()
        val all = model.troubles.size
        val title = "流量包 流量只剩 8%"
        fun ignore() {
            rule.onNodeWithText(title).performTouchInput { longClick() }
            tap("忽略")
        }
        ignore()
        waitFor("撤销")
        shot("ignore")
        assertEquals(all - 1, model.troubles.size)
        tap("撤销")
        assertEquals(all, model.troubles.size)

        ignore()
        assertTrue("重新打开 App 后仍然忽略", Store(app).ignored.single().endsWith("flow-pack-low"))
        rule.runOnIdle { model.troubles.forEach(model::ignore) }
        waitFor("没有新的问题")
        waitFor("已忽略 $all 项")
        tap("没有新的问题")
        waitFor("已忽略")
        shot("ignored")
        rule.onNodeWithContentDescription("恢复$title").performScrollTo().performClick()
        assertEquals(listOf(title), model.troubles.map { it.title })
        rule.runOnIdle { model.ignore(model.troubles.single()) }

        // 解决以后不再记着，下次出现要重新提示。
        fake.hub.store.solved = true
        rule.runOnIdle { model.hub.loadServices() }
        waitUntil { Store(app).ignored.none { "flow-pack-low" in it } }
        fake.hub.store.solved = false
        settle()
        rule.runOnIdle { model.hub.loadServices() }
        waitUntil { model.troubles.map { it.title } == listOf(title) }
    }

    @Test
    fun `Claw 账号断开和连不上 ClawEmail 都在总览提示`() {
        fake.hub.mailIssues.put(JSONObject("""{"key":"claw:claw-2","title":"Claw 连接已断开","note":"old@163.com 收不到新邮件，请重新登录","target":"accounts","bad":true}"""))
        start()
        waitFor("Claw 连接已断开")
        shot("home-claw")
        tap("Claw 连接已断开")
        waitUntil { model.settings == SettingsPage.CLAW_LINK }
        rule.runOnIdle { model.settings = null }
        fake.hub.mailError = "连不上 ClawEmail，请检查地址"
        rule.runOnIdle { model.hub.refreshServices() }
        waitFor("邮件连不上")
        waitFor("连不上 ClawEmail")
        shot("home-mail-down")
    }

    @Test
    fun `一个模块都没有时引导添加`() {
        fake.hub.services.clear()
        fake.hub.sources.clear()
        start()
        waitFor("用哪个就加哪个")
        waitFor("还没有添加模块")
        shot("home-empty")
        assertTrue(rule.onAllNodesWithContentDescription("搜索").fetchSemanticsNodes().isEmpty())
        tap("添加模块")
        waitFor("可以添加")
        shot("module-add-empty")
        back()
        waitUntil { model.settings == null }
        tap("设置")
        waitUntil { model.settings == SettingsPage.MAIN }
    }

    @Test
    fun `编辑看板：换顺序、不显示和改条数`() {
        fake.hub.addNpm()
        fake.hub.addSubStore()
        fake.hub.addRenewlet()
        fake.hub.addMenu()
        start()
        waitFor("个新验证码")
        waitUntil { model.board.facts.size == 3 }
        settle()
        shot("board")
        find("只剩 8 GB")
        shot("board-2")
        find("编辑看板")
        shot("board-3")
        tap("编辑看板")
        waitFor("新添加的模块会自动出现在最后")
        shot("board-edit")
        assertEquals(listOf("需要处理", "邮件", "通知", "Komari"), model.cards.map { it.name }.take(4))
        shift("拖动Komari", -3)
        assertEquals(listOf("Komari", "需要处理", "邮件", "通知"), model.cards.map { it.name }.take(4))
        rule.onNodeWithContentDescription("显示通知").performClick()
        rule.onNodeWithText("邮件").performClick()
        waitFor("1 条")
        shot("board-count")
        tap("1 条")
        waitFor("最近 1 封和验证码")
        back()
        waitUntil { model.settings == null }
        rule.waitForIdle()
        assertTrue("重新打开后还在", Store(app).board!!.startsWith("komari,alerts,mail,-notices,"))
        // 固定读不到服务列表，否则读得快时下面看到的已经是读完以后的。
        fake.failures["own GET /api/hub/overview"] = JSONObject().put("error", "暂时读不到")
        val next = reopen()
        assertEquals("服务列表还没读到时先放上邮件", listOf("alerts" to true, "mail" to true, "notices" to false), next.cards.map { it.key to it.shown }.take(3))
        waitUntil { next.hub.servicesError != null }
        fake.failures.clear()
        rule.runOnIdle { next.hub.refreshServices() }
        waitUntil { next.hub.services != null }
        assertEquals("读到以后仍按排好的顺序", listOf("komari" to true, "alerts" to true, "mail" to true, "notices" to false), next.cards.map { it.key to it.shown }.take(4))
        assertEquals(1, next.cards.first { it.key == Module.MAIL }.count)
        assertTrue(rule.onAllNodesWithText("数据库备份完成").fetchSemanticsNodes().isEmpty())
    }

    private fun searchAll(word: String) {
        if (model.search.keyword.isEmpty() && rule.onAllNodesWithContentDescription("搜索").fetchSemanticsNodes().isNotEmpty()) rule.onNodeWithContentDescription("搜索").performClick()
        rule.onNode(hasSetTextAction()).performTextReplacement(word)
        waitUntil { model.search.keyword == word && !model.search.busy }
        settle()
    }

    private fun found() = model.search.groups.associate { it.module.name to it.hits.size }

    @Test
    fun `总览的搜索会搜全部模块`() {
        listOf(fake.hub::addNpm, fake.hub::addSubStore, fake.hub::addRenewlet, fake.hub::addMailpit).forEach { it() }
        start()
        waitFor("个新验证码")
        settle()
        rule.onNodeWithContentDescription("搜索").performClick()
        assertEquals("留在总览，不会跳到邮件", Tab.HOME, model.tab)
        waitFor("搜索全部模块")
        shot("search-empty")
        // 每个模块里都有的词，分模块列出来。
        searchAll("验证码")
        val mails = found()
        assertTrue("$mails", mails.keys.containsAll(listOf("邮件", "Mailpit")))
        shot("search")
        searchAll("香港")
        assertTrue("${found()}", listOf("Komari", "通知").all { it in found() })
        searchAll("example.com")
        assertTrue("${found()}", model.search.groups.any { it.module.kind == "npm" && it.hits.isNotEmpty() })
        shot("search-sites")
        searchAll("主力")
        assertTrue("${found()}", model.search.groups.any { it.module.kind == "substore" })
        searchAll("备份")
        assertTrue("${found()}", model.search.groups.any { it.module.kind == "renewlet" })
        searchAll("没有这个词")
        waitFor("没有找到")
        assertTrue(model.search.groups.isEmpty())
        tap("取消")
        waitFor("个新验证码")
        assertEquals("", model.search.keyword)
        assertEquals(Tab.HOME, model.tab)
    }

    @Test
    fun `搜索结果可以打开，也可以去模块里接着搜`() {
        repeat(30) { fake.add("发件人 $it <a$it@many.example>", "月度账单 $it", 5000L + it, unread = false) }
        start()
        waitFor("个新验证码")
        searchAll("香港 01")
        rule.onAllNodesWithText("香港 01").onFirst().performClick()
        waitUntil { model.hub.openNode?.name == "香港 01" }
        rule.runOnIdle { model.hub.openNode = null }
        settle()
        assertEquals("关掉节点后还在搜索结果里", "香港 01", model.search.keyword)
        searchAll("月度账单")
        waitFor("再显示 16 项")
        tap("再显示 16 项")
        rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("在邮件里看全部"))
        tap("在邮件里看全部")
        waitUntil { model.tab == Tab.INBOX && model.mail.keyword == "月度账单" }
        settle()
        tap("取消")
        waitUntil { model.mail.keyword.isEmpty() }
    }

    @Test
    fun `一个模块搜不了时，别的照常显示`() {
        fake.hub.addMailpit()
        fake.hub.pit.failure = "Mailpit 连不上"
        start()
        waitFor("个新验证码")
        searchAll("验证码")
        waitFor("没有搜到这里")
        assertTrue("${found()}", (found()["邮件"] ?: 0) > 0)
        fake.hub.pit.failure = null
        tap("重试")
        waitUntil { !model.search.busy && (found()["Mailpit"] ?: 0) > 0 }
    }

    @Test
    fun `桌面组件只列出添加了的模块，可以隐藏内容`() {
        shadowOf(AppWidgetManager.getInstance(app)).setRequestPinAppWidgetSupported(true)
        openPage(SettingsPage.WIDGETS, "要处理的事和四个数字 · 4×2")
        assertEquals(listOf(WidgetKind.BOARD, WidgetKind.NOTICES, WidgetKind.MAIL, WidgetKind.CODE, WidgetKind.TREND, WidgetKind.NODE, WidgetKind.SERVERS, WidgetKind.ACTIONS), model.widgets)
        assertEquals(0, rule.onAllNodesWithText("续费").fetchSemanticsNodes().size)
        fake.hub.addRenewlet()
        rule.runOnIdle { model.hub.refreshServices() }
        waitFor("最近一笔和 30 天合计 · 2×2")
        settle()
        shot("widgets-page")
        rule.onNodeWithContentDescription("添加续费组件").assertExists()
        press("隐藏内容")
        waitUntil { Store(app).widgetPrivate }
    }

    /** [answers] 为假时模拟答应了却什么都不做的桌面。 */
    private fun askForWidget(answers: Boolean) {
        Widgets.ask = if (answers) Widgets.askLauncher else { _, _, _ -> true }
        shadowOf(AppWidgetManager.getInstance(app)).setRequestPinAppWidgetSupported(true)
        openPage(SettingsPage.WIDGETS, "要处理的事和四个数字 · 4×2")
        rule.onNodeWithContentDescription("添加服务器组件").performScrollTo().performClick()
    }

    @Test
    fun `桌面说可以却没有加上时，告诉用户怎么办`() {
        askForWidget(answers = false)
        rule.mainClock.advanceTimeBy(1_000)
        assertEquals("先等一会，别急着说没加上", 0, rule.onAllNodesWithText("桌面没有加上").fetchSemanticsNodes().size)
        rule.mainClock.advanceTimeBy(2_000)
        waitFor("桌面没有加上")
        settle()
        shot("widgets-stuck")
        tap("去桌面")
        assertTrue(Intent.CATEGORY_HOME in shadowOf(app).nextStartedActivity.categories)
        gone("桌面没有加上")
        rule.onNodeWithContentDescription("添加服务器组件").performScrollTo().performClick()
        rule.mainClock.advanceTimeBy(3_000)
        waitFor("桌面没有加上")
        settle()
        tap("打开应用设置")
        assertEquals(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, shadowOf(app).nextStartedActivity.action)
    }

    @Test
    fun `真的加上了才说已添加`() {
        askForWidget(answers = true)
        waitFor("已添加服务器组件")
        rule.mainClock.advanceTimeBy(3_000)
        settle()
        assertEquals(0, rule.onAllNodesWithText("桌面没有加上").fetchSemanticsNodes().size)
    }

    @Test
    fun `桌面弹出确认但用户没有放时，不再打扰`() {
        askForWidget(answers = false)
        rule.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.STARTED)
        rule.mainClock.advanceTimeBy(5_000)
        rule.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
        rule.mainClock.advanceTimeBy(3_000)
        settle()
        assertEquals(0, rule.onAllNodesWithText("桌面没有加上").fetchSemanticsNodes().size)
        rule.onNodeWithContentDescription("添加服务器组件").assertIsEnabled()
        assertTrue(Widgets.ids(app, WidgetKind.SERVERS).isEmpty())
    }

    /** 放一个组件到桌面上，返回它的编号。 */
    private fun place(kind: WidgetKind) = shadowOf(AppWidgetManager.getInstance(app)).createWidget(kind.provider, R.layout.widget_wait)

    @Test
    fun `流光可以选用不用图片，用图片先选区域`() {
        openPage(SettingsPage.WIDGETS, "要处理的事和四个数字 · 4×2")
        assertEquals("图片不再是单独的一种", 0, rule.onAllNodesWithText("图片").fetchSemanticsNodes().size)
        tap("流光")
        settle()
        assertEquals(Skin(Skin.Back.FLOW), model.widgetSkin)
        waitFor("使用图片")
        waitFor("透明程度")
        shot("widgets-flow")
        press("颜色")
        settle()
        press("深色")
        settle()
        assertEquals(Skin.Shade.DARK, model.widgetSkin.shade)
        shot("widgets-flow-night")
        fun answer(file: java.io.File?) {
            val asked = shadowOf(rule.activity).nextStartedActivityForResult
            rule.runOnUiThread { shadowOf(rule.activity).receiveResult(asked.intent, if (file == null) android.app.Activity.RESULT_CANCELED else android.app.Activity.RESULT_OK, file?.let { Intent().setData(android.net.Uri.fromFile(it)) }) }
            settle()
        }
        // 没有选图片，或者选了打不开的，都不变。
        press("使用图片")
        answer(null)
        press("使用图片")
        answer(java.io.File(app.cacheDir, "bad.png").apply { writeText("x") })
        waitFor("打不开这张图片，换一张试试")
        assertEquals(false to SettingsPage.WIDGETS, model.widgetSkin.image to model.settings)
        val image = android.graphics.Bitmap.createBitmap(800, 600, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(image)
        canvas.drawPaint(android.graphics.Paint().apply { shader = android.graphics.LinearGradient(0f, 0f, 500f, 600f, intArrayOf(0xFF0E5A6B.toInt(), 0xFFEDB57A.toInt(), 0xFF7A2E4D.toInt()), null, android.graphics.Shader.TileMode.CLAMP) })
        canvas.drawCircle(560f, 200f, 90f, android.graphics.Paint().apply { color = 0xFFFFF0C8.toInt() })
        val good = java.io.File(app.cacheDir, "good.png").apply { outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } }
        press("使用图片")
        answer(good)
        waitFor("用在 2×2 的组件上")
        settle()
        assertEquals("还没有点使用，组件不变", false, model.widgetSkin.image)
        val square = rule.onNodeWithContentDescription("图片，框里是方形组件的背景")
        // 往左拖，看到图片靠右的部分；再放大一倍。
        square.performTouchInput {
            down(center)
            repeat(5) { moveBy(Offset(-width * 0.05f, 0f)) }
            up()
        }
        settle()
        square.performTouchInput { pinch(center - Offset(60f, 0f), center - Offset(180f, 0f), center + Offset(60f, 0f), center + Offset(180f, 0f)) }
        settle()
        shot("photo-square")
        tap("长条")
        settle()
        shot("photo-wide")
        rule.onNodeWithContentDescription("图片，框里是长条组件的背景").performTouchInput {
            down(center)
            repeat(5) { moveBy(Offset(0f, height * 0.05f)) }
            up()
        }
        settle()
        tap("使用")
        settle()
        val used = model.widgetSkin
        assertEquals(SettingsPage.WIDGETS, model.settings)
        assertTrue("用上了：$used", used.pictured && used.shade == Skin.Shade.SYSTEM)
        assertTrue("方形往右、放大了：${used.square}", used.square.x > 520 && used.square.zoom in 180..260)
        assertTrue("长条跟着方形，又往上移了：${used.wide}", used.wide.x == used.square.x && used.wide.zoom == used.square.zoom && used.wide.y < used.square.y)
        assertEquals(used, Skin.of(Store(app).widgetSkin))
        waitFor("图片只存在这台手机里。")
        shot("widgets-photo")
        // 重新调整时从上次的位置开始，不点使用就不变。
        press("调整区域")
        waitFor("用在 2×2 的组件上")
        assertEquals(used, model.framing)
        rule.onNodeWithContentDescription("图片，框里是方形组件的背景").performTouchInput { swipeRight() }
        settle()
        back()
        settle()
        assertEquals(used, model.widgetSkin)
        // 关掉再打开，图片和区域都还在。
        press("使用图片")
        settle()
        assertEquals(false, model.widgetSkin.image)
        press("使用图片")
        settle()
        assertEquals(used, model.widgetSkin)
    }

    @Test
    fun `设置里改组件背景，选走势显示哪些节点`() {
        val id = place(WidgetKind.TREND)
        openPage(SettingsPage.WIDGETS, "已放到桌面的")
        settle()
        shot("widgets-skin")
        waitFor("30%")
        val slider = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress) and hasContentDescription("透明程度"))
        slider.performTouchInput {
            down(Offset(width * 0.4f, centerY))
            moveTo(Offset(width * 0.6f, centerY))
            moveTo(Offset(width * 0.8f, centerY))
        }
        rule.waitForIdle()
        assertEquals("松手前只改预览", Skin(), Skin.of(Store(app).widgetSkin))
        slider.performTouchInput { up() }
        settle()
        val clear = Skin.of(Store(app).widgetSkin).clear
        assertTrue("滑到了 $clear", clear in 68..80)
        waitFor("$clear%")
        waitFor("跟随壁纸")
        waitFor("字可能看不清")
        shot("widgets-clear")
        slider.performSemanticsAction(SemanticsActions.SetProgress) { it(200f) }
        settle()
        assertEquals("最多到 90%", 90, model.widgetSkin.clear)
        slider.performSemanticsAction(SemanticsActions.SetProgress) { it(40f) }
        settle()
        assertEquals(Skin(clear = 40), Skin.of(Store(app).widgetSkin))
        waitFor("跟随系统")
        tap("全透明")
        assertEquals(Skin.Back.NONE, model.widgetSkin.back)
        assertEquals("全透明没有透明程度", 0, rule.onAllNodesWithText("透明程度").fetchSemanticsNodes().size)
        shot("widgets-bare")
        press("还没有选，按默认显示")
        waitFor("按选的顺序显示")
        settle()
        tap("洛杉矶 01")
        tap("香港 01")
        shot("widgets-pick")
        tap("上海联通")
        tap("完成")
        val picks = Widgets.picks(app, id)
        assertEquals("按点的顺序", listOf("洛杉矶 01", "香港 01"), picks.map { pick -> model.hub.nodes.first { it.key == pick.key }.name })
        assertEquals(1, picks.count { it.line.isNotEmpty() })
        gone("完成")
    }

    @Test
    fun `快捷操作能选脚本菜单，最多五个`() {
        fake.hub.addMenu()
        val id = place(WidgetKind.ACTIONS)
        openPage(SettingsPage.WIDGETS, "已放到桌面的")
        press("还没有选，按默认显示")
        waitFor("按选的顺序排")
        settle()
        shot("widgets-actions")
        tap("写邮件")
        find("脚本菜单")
        rule.onAllNodesWithText("脚本菜单").onLast().performClick()
        tap("完成")
        val picks = Widgets.picks(app, id)
        assertEquals(5, picks.size)
        assertEquals(listOf("CODE", "UNREAD", "SERVERS", "NOTICES"), picks.take(4).map { it.key })
        assertTrue("$picks", picks.last().key.startsWith("script:") && picks.last().name.isNotEmpty())
    }

    @Test
    fun `从组件打开节点、写邮件和脚本菜单`() {
        fake.hub.addMenu()
        start()
        // 服务列表还没读到时就点开。
        rule.runOnIdle { model.openMail("komari", "k1", "k1/n3") }
        waitUntil { model.hub.openNode?.name == "洛杉矶 01" }
        assertEquals(Tab.KOMARI, model.tab)
        settle()
        rule.runOnIdle { model.openMail(HubService.MAIL, FakeHub.MAIL, WidgetViews.WRITE) }
        waitFor("收件人")
        backKey()
        settle()
        val script = model.hub.scripts.first { it.menu }
        rule.runOnIdle { model.openMail("script", script.id, script.name) }
        waitUntil { model.menu.source?.id == script.id }
        rule.runOnIdle { model.openMail("npm", "没有了", "") }
        waitFor("已停用或移除")
    }

    @Test
    fun `只有 Mailpit 时也能从桌面复制验证码`() {
        fake.hub.addMailpit()
        fake.hub.services.removeAll { it.getString("id") == FakeHub.MAIL }
        start()
        waitUntil { model.hub.services != null }
        settle()
        rule.runOnUiThread { model.run(Shortcut.CODE) }
        waitFor("已复制")
        assertTrue("${clipboard()}", clipboard()!!.length >= 4)
    }

    @Test
    fun `从续费组件打开，服务列表还没读到也行`() {
        fake.hub.addRenewlet()
        start()
        rule.runOnIdle { model.openMail("renewlet", "r1", "") }
        assertEquals("renewlet", model.panel.service?.kind)
        waitFor("未来 30 天要付")
    }

    @Test
    fun `一个服务读不到时只影响它自己的卡片`() {
        fake.hub.addNpm()
        fake.hub.addRenewlet()
        fake.hub.renewlet.failure = "连接超时"
        start()
        waitFor("个新验证码")
        waitUntil { model.board.facts.containsKey("n1") && model.board.errors.containsKey("r1") }
        find("连接超时")
        shot("board-error")
        find("运行中")
        find("封未读")
    }

    @Test
    fun `从左上角切换模块，返回时先回第一页再回总览`() {
        fake.hub.addMenu()
        fake.hub.addNpm()
        fake.hub.addSubStore()
        fake.hub.addRenewlet()
        start()
        waitFor("个新验证码")
        waitUntil { model.modules.size == 7 }
        rule.onNodeWithContentDescription("切换模块，现在是总览").performClick()
        waitFor("1 台离线 · 7 / 8 在线")
        waitFor("项需要留意")
        waitFor("脚本菜单 · 已连接")
        shot("switcher")
        rule.onAllNodesWithText("反向代理").onLast().performClick()
        waitFor("blog.example.net")
        assertEquals(Tab.SITES, model.tab)
        dock(Tab.CERTS)
        waitFor("示例主证书")
        rule.runOnIdle { model.panel.go("certificates", "1") }
        rule.waitForIdle()
        backKey()
        assertEquals(Tab.CERTS, model.tab)
        assertTrue(model.panel.pages.isEmpty())
        backKey()
        assertEquals(Tab.SITES, model.tab)
        backKey()
        assertEquals(Tab.HOME, model.tab)
        val before = fake.hub.npm.requests.size
        switchTo("反向代理")
        rule.onNodeWithText("blog.example.net").assertIsDisplayed()
        waitUntil { fake.hub.npm.requests.size > before }
        // 服务被移除后，不停留在它的页面上。
        fake.hub.services.removeIf { it.getString("kind") == "npm" }
        rule.runOnIdle { model.hub.refreshServices() }
        waitUntil { model.tab == Tab.HOME && model.panel.service == null }
    }

    @Test
    fun `调整模块顺序和打开时先显示的`() {
        fake.hub.addNpm()
        openPage(SettingsPage.MODULES, "固定在最前")
        waitFor("反向代理")
        val density = app.resources.displayMetrics.density
        rule.onNodeWithContentDescription("拖动Komari").performTouchInput {
            down(center)
            repeat(12) { moveBy(Offset(0f, -10f * density)) }
            up()
        }
        rule.waitForIdle()
        assertEquals(listOf("Komari", "邮件", "反向代理"), model.modules.map { it.name }.take(3))
        press("打开 App 时先显示")
        waitFor("先显示")
        rule.onAllNodesWithText("反向代理").onLast().performClick()
        waitUntil { model.start?.key == "svc-n1" }
        rule.waitForIdle()
        shot("modules-changed")

        val next = reopen()
        assertEquals("服务列表还没读到就能进入", Tab.SITES, next.tab)
        assertEquals("反向代理", next.panel.service?.name)
        assertEquals(listOf("komari", "mail", "svc-n1"), Store(app).modules!!.split(',').take(3))
        rule.runOnIdle { model.enable(model.modules.first { it.key == "svc-n1" }, false) }
        waitUntil { model.start == null }
        assertNull("停用后不再先显示它", Store(app).start)
        assertEquals(Tab.HOME, reopen().tab)
    }

    @Test
    fun `换图标后 App 内的标志一起换`() {
        openPage(SettingsPage.ICON, "N 指北")
        shot("icons")
        assertEquals(10, AppIcon.ALL.size)
        rule.onNodeWithContentDescription("N 港灯 · 浅色").performScrollTo().performClick()
        assertEquals("F-light", Store(app).icon)
        val pm = app.packageManager
        AppIcon(Logo.F, true).apply(app)
        val main = android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_LAUNCHER).setPackage(app.packageName)
        assertEquals(listOf("com.norhaven.app.IconFLight"), pm.queryIntentActivities(main, 0).map { it.activityInfo.name })
        back()
        waitUntil { model.settings == SettingsPage.MAIN }
        shot("settings-top")
    }

    @Test
    fun `长按桌面图标的菜单`() {
        fun published() = ShortcutManagerCompat.getDynamicShortcuts(app).sortedBy { it.rank }
        Shortcut.publish(app, AppIcon(), Shortcut.entries)
        assertEquals(listOf("复制最新验证码", "未读邮件", "最近通知", "服务器状态"), published().map { it.shortLabel })
        assertEquals(Shortcut.entries, published().map { Shortcut.of(it.intent) })
        Shortcut.publish(app, AppIcon(Logo.F, true), Shortcut.entries)
        assertEquals(setOf("com.norhaven.app.IconFLight"), published().map { it.activity?.className }.toSet())
        Shortcut.clear(app)
        assertEquals(0, published().size)

        start()
        waitFor("个新验证码")
        model.settings = SettingsPage.MAIN
        rule.runOnUiThread { model.run(Shortcut.CODE) }
        waitFor("已复制 ${model.mail.home.codes.first().code}")
        assertNull(model.settings)
        val clip = app.getSystemService(android.content.ClipboardManager::class.java).primaryClip
        assertEquals(model.mail.home.codes.first().code, clip?.getItemAt(0)?.text.toString())
        rule.runOnUiThread { model.run(Shortcut.UNREAD) }
        waitUntil { model.tab == Tab.INBOX && model.mail.filter == MailModel.UNREAD && model.mail.inbox.loaded }
        rule.runOnUiThread { model.run(Shortcut.NOTICES) }
        waitUntil { model.tab == Tab.NOTICES }
        rule.runOnUiThread { model.run(Shortcut.SERVERS) }
        waitFor("7 / 8 在线")
    }

    @Test
    fun `从旧版升级后默认图标换成新的一款`() {
        // 2.0 默认的图标占用 IconDark 和 IconLight，这两个入口现在是新图标。
        assertEquals(AppIcon(Logo.H), AppIcon.of("A-dark"))
        assertEquals(AppIcon(Logo.H, true), AppIcon.of("A-light"))
        assertEquals(AppIcon(Logo.K, true), AppIcon.of("K-light"))
        val main = android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_LAUNCHER).setPackage(app.packageName)
        assertEquals("没有选过时是浅色", AppIcon(Logo.H, true), AppIcon.of(com.norhaven.app.data.Store(app).icon))
        assertEquals(listOf("com.norhaven.app.IconLight"), app.packageManager.queryIntentActivities(main, 0).map { it.activityInfo.name })
        AppIcon.ALL.forEach { icon ->
            icon.apply(app)
            assertEquals(1, app.packageManager.queryIntentActivities(main, 0).size)
        }
        // 3.2 去掉的几款：桌面入口还在，打开后换成默认款，不会出现两个图标。
        assertEquals(listOf(true, false, false), listOf("C-light", "K-light", "A-dark").map(AppIcon::retired))
        assertEquals(AppIcon(Logo.H, true), AppIcon.of("C-light"))
        val pm = app.packageManager
        val old = android.content.ComponentName(app, "com.norhaven.app.IconCLight")
        pm.setComponentEnabledSetting(old, android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED, android.content.pm.PackageManager.DONT_KILL_APP)
        AppIcon.of("C-light").apply(app)
        assertEquals(listOf("com.norhaven.app.IconLight"), pm.queryIntentActivities(main, 0).map { it.activityInfo.name })
    }

    @Test
    fun `连不上时给出说明`() {
        fake.hub.serviceError = "API Key 不正确"
        start()
        waitFor("Komari 连不上")
        shot("home-down")
        switchTo("Komari")
        waitFor("Komari：API Key 不正确")
        assertNull(model.hub.openNode)
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun themes() = listOf(arrayOf("light"), arrayOf("dark"))
    }
}
