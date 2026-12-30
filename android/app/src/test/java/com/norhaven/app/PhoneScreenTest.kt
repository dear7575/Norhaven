package com.norhaven.app

import android.app.Application
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.norhaven.app.data.Problems
import com.norhaven.app.data.Session
import com.norhaven.app.data.Store
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config

/** 每台手机单独的登录、失联检查、简报、离线内容和问题记录。 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
class PhoneScreenTest(theme: String) : ScreenCase(theme) {
    private fun files() = app.dataDir.walk().filter { it.isFile }.map { it.readBytes().decodeToString() }

    @Test
    fun `登录后手机里只有自己的 Token，没有后台密码`() {
        start(signedIn = false)
        rule.onAllNodes(hasSetTextAction())[0].performTextInput(fake.url)
        rule.onAllNodes(hasSetTextAction())[1].performTextInput(FakeServer.PASSWORD)
        tap("登录")
        waitFor("个新验证码")
        assertEquals("", Store(app).session()!!.password)
        assertEquals("token-d13", Store(app).session()!!.token)
        assertFalse(files().any { FakeServer.PASSWORD in it })
    }

    @Test
    fun `从旧版升级时自动换成 Token，并删掉存着的密码`() {
        val prefs = app.getSharedPreferences("norhaven", android.content.Context.MODE_PRIVATE)
        Store(app).saveSession(Session(fake.url, FakeServer.PASSWORD))
        assertTrue(prefs.contains("secret"))
        model = AppModel(app)
        waitUntil { model.session?.token?.isNotEmpty() == true }
        assertFalse(prefs.contains("secret"))
        assertEquals("" to "token-d13", Store(app).session()!!.run { password to token })
    }

    @Test
    fun `服务器还是旧版时照样能用密码登录`() {
        fake.own.old = true
        Store(app).saveSession(Session(fake.url, FakeServer.PASSWORD))
        model = AppModel(app)
        waitUntil { model.hub.services != null && fake.requests.any { it.startsWith("POST /api/devices") } }
        settle()
        assertEquals(FakeServer.PASSWORD, model.session!!.password)
    }

    @Test
    fun `查看登录的手机，改名和退出`() {
        openPage(SettingsPage.PHONES, "Redmi K70")
        shot("phones")
        tap("Redmi K70")
        waitFor("退出这台手机")
        shot("phone")
        tap("改名称")
        settle()
        rule.onAllNodes(hasSetTextAction()).onLast().performTextInput("2")
        submit("保存", "已保存")
        waitUntil { fake.own.phones.any { "2" in it.getString("name") && it.getString("id") == "d2" } }
        gone("改名称")
        tap("旧手机")
        tap("退出这台手机")
        waitFor("要重新输入后台密码")
        rule.onAllNodesWithText("退出").onLast().performClick()
        waitUntil { fake.own.phones.none { it.getString("id") == "d3" } }
        settle()
        press("退出其他全部手机")
        rule.onAllNodesWithText("退出").onLast().performClick()
        waitUntil { fake.own.phones.map { it.getString("id") } == listOf("d1") }
    }

    @Test
    fun `这台手机被别处退出后，要重新登录`() {
        start()
        waitFor("个新验证码")
        fake.own.phones.removeIf { it.getString("id") == "d1" }
        rule.runOnIdle { model.reload() }
        waitUntil { model.session == null || rule.onAllNodesWithText("这台手机已退出", substring = true).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun `添加失联检查，安装命令只显示一次`() {
        openPage(SettingsPage.WATCH, "添加一台")
        shot("watch-empty")
        tap("添加一台")
        type("例如 家里的 NAS", "家里的 NAS")
        rule.onAllNodesWithText("生成安装命令").onLast().performClick()
        waitFor("只显示这一次")
        shot("watch-command")
        tap("复制")
        assertTrue(clipboard()!!.contains("watch-token-for-tests") && clipboard()!!.contains("/api/watch/install"))
        assertFalse("安装命令里没有后台密码", clipboard()!!.contains(FakeServer.PASSWORD) || clipboard()!!.contains(FakeOwn.TOKEN))
        rule.runOnIdle { model.settings = SettingsPage.MAIN }
        settle()
        fake.own.watchers.first().put("ago", 40)
        rule.runOnIdle { model.settings = SettingsPage.WATCH }
        waitFor("正常")
        shot("watch")
        tap("家里的 NAS")
        tap("发一条试试")
        waitUntil { fake.own.watchers.first().getBoolean("testing") }
        settle()
        tap("家里的 NAS")
        tap("移除")
        waitFor("不再检查 Norhaven")
        rule.onAllNodesWithText("移除").onLast().performClick()
        waitUntil { fake.own.watchers.isEmpty() }
    }

    @Test
    fun `设置每日简报`() {
        openPage(SettingsPage.BRIEF, "每天发一条")
        tap("每天发一条")
        waitUntil { fake.own.brief.getBoolean("on") }
        waitFor("没事时不发")
        shot("brief")
        tap("时间")
        waitFor("08:00")
        tap("08:00")
        waitUntil { fake.own.brief.getString("at") == "08:00" }
        assertTrue(fake.own.brief.getBoolean("skipQuiet"))
        settle()
        tap("现在发一条看看")
        waitUntil { fake.requests.any { it.startsWith("POST /api/brief/test") } }
    }

    @Test
    fun `连不上时显示上次的内容，恢复后提示消失`() {
        start()
        waitFor("个新验证码")
        settle()
        rule.runOnIdle { model.keepContent() }
        waitUntil { app.filesDir.resolve("kept.bin").exists() }
        assertFalse("存下来的内容是加密的", app.filesDir.resolve("kept.bin").readText().contains("overview"))
        // 重新打开 App，这时服务器已经连不上。
        fake.down = true
        val fresh = AppModel(app)
        waitUntil { fresh.hub.services != null }
        assertTrue(fresh.lostAt != null)
        rule.runOnIdle { model.reload() }
        waitFor("连不上，显示")
        shot("offline")
        fake.down = false
        tap("重试")
        waitUntil { model.lostAt == null }
        gone("重试")
        rule.runOnIdle { model.logout() }
        waitUntil { !app.filesDir.resolve("kept.bin").exists() }
    }

    @Test
    fun `问题记录里没有地址和密码`() {
        Problems.install(app)
        Problems.clear()
        Problems.add("内容读不出来", Problems.clean("https://nh.example.com/api 192.0.2.7 me@example.com ABCDEFGHIJKLMNOPQRSTUV"))
        openPage(SettingsPage.PROBLEMS, "内容读不出来")
        shot("problems")
        tap("内容读不出来")
        waitFor("‹地址›")
        tap("复制")
        listOf("example.com", "192.0.2.7", "ABCDEFGHIJ").forEach { assertFalse(it, clipboard()!!.contains(it)) }
        rule.runOnIdle { Problems.clear() }
        assertTrue(Problems.list().isEmpty())
        assertNull(model.lostAt)
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun themes() = listOf("light", "dark")
    }
}
