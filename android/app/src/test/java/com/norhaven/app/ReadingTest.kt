package com.norhaven.app

import android.app.Application
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.norhaven.app.data.ApiException
import com.norhaven.app.data.UNREADABLE
import com.norhaven.app.data.parsing
import com.norhaven.app.data.spaced
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config

/** 往下翻页、锁定和从 App 外面打开时，内容不会少，也不会被挡住。 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
class ReadingTest(theme: String) : ScreenCase(theme) {
    private fun lost(message: String) = JSONObject().put("error", message)

    /** 一直往下读，直到没有更多。 */
    private fun drain(more: () -> Unit, state: () -> ListState<*>) {
        repeat(20) {
            if (!state().hasMore) return
            rule.runOnIdle(more)
            settle()
        }
        assertTrue("没有读完", !state().hasMore)
    }

    @Test
    fun `看未读时读过几封，后面的也不会漏掉`() {
        repeat(120) { fake.add("通知 <n$it@mail.example>", "第 $it 封", 3000L + it) }
        repeat(120) { fake.hub.add("backup", "第 $it 条", "内容", 3000L + it) }
        start()
        openMail()
        rule.runOnIdle { model.mail.chooseFilter(MailModel.UNREAD) }
        settle()
        val all = fake.mails.count { it.isNull("read_at") }
        model.mail.inbox.items.take(5).forEach { mail ->
            rule.runOnIdle { model.mail.open(mail.id) }
            settle()
        }
        rule.runOnIdle { model.mail.closeDetail() }
        drain(model.mail::moreInbox) { model.mail.inbox }
        assertEquals(all, model.mail.inbox.items.size)

        rule.runOnIdle {
            model.tab = Tab.NOTICES
            model.hub.choose(NoticeFilter(unread = true))
        }
        settle()
        val notices = fake.hub.notices.count { it.getBoolean("unread") && it.isNull("mail") }
        rule.runOnIdle { model.hub.notices.items.take(5).forEach(model.hub::markRead) }
        settle()
        drain(model.hub::moreNotices) { model.hub.notices }
        assertEquals(notices, model.hub.notices.items.size)
    }

    @Test
    fun `更早的内容没读到时留着已有的，可以重试`() {
        repeat(120) { fake.add("通知 <n$it@mail.example>", "第 $it 封", 3000L + it, unread = false) }
        start()
        openMail()
        settle()
        val before = model.mail.inbox.items.size
        assertTrue(model.mail.inbox.hasMore)
        fake.failures["GET /api/mails"] = lost("邮箱服务器没有回应")
        rule.runOnIdle { model.mail.moreInbox() }
        waitUntil { model.mail.inbox.tailError != null }
        assertEquals(before, model.mail.inbox.items.size)
        assertNull("不能说成整个列表都读取失败", model.mail.inbox.error)
        find("邮箱服务器没有回应")
        shot("list-tail-error")
        fake.failures.clear()
        find("重试")
        tap("重试")
        waitUntil { model.mail.inbox.items.size > before }
        assertNull(model.mail.inbox.tailError)
    }

    @Test
    fun `锁定再解锁后，填到一半的内容还在`() {
        start()
        openDuck()
        rule.onNodeWithContentDescription("生成 Duck 地址").performClick()
        waitFor("生成并复制")
        rule.onNode(hasSetTextAction() and hasText("例如注册用途")).performTextInput("论坛账号")
        rule.runOnIdle { model.locked = true }
        waitFor("已锁定")
        assertEquals("锁定后不能看到内容", 0, rule.onAllNodesWithText("论坛账号").fetchSemanticsNodes().size)
        rule.runOnIdle { model.locked = false }
        waitFor("生成并复制")
        rule.onNodeWithText("论坛账号").assertExists()
    }

    @Test
    fun `从系统通知打开时，关掉盖在上面的页面`() {
        start()
        waitFor("个新验证码")
        val notice = model.hub.recent.first()
        rule.runOnIdle {
            model.mail.open(model.mail.home.recent.first().id)
            model.openSettings(SettingsPage.ABOUT)
        }
        settle()
        rule.runOnIdle { model.hub.open(notice.id) }
        settle()
        assertNull(model.mail.detail)
        assertNull(model.settings)
        assertEquals(Tab.NOTICES, model.tab)
        assertNotNull(model.hub.opened)
        waitFor("复制内容")
    }

    @Test
    fun `连不上服务器时不会说一切正常`() {
        start()
        waitFor("个新验证码")
        rule.runOnIdle { model.troubles.forEach(model::ignore) }
        waitFor("没有新的问题")
        fake.failures["own GET /api/hub/overview"] = lost("服务器正在重启")
        rule.runOnIdle { model.hub.refreshServices() }
        waitFor("没有读到最新情况")
        find("服务器正在重启")
        shot("board-lost")
        assertEquals(0, rule.onAllNodesWithText("没有新的问题").fetchSemanticsNodes().size)
    }

    @Test
    fun `内容格式变了按读取失败处理，名称前按需要空格`() {
        val odd = JSONObject().put("one", JSONArray())
        assertEquals(UNREADABLE, assertThrows(ApiException::class.java) { parsing { odd.getJSONObject("one") } }.message)
        assertEquals(UNREADABLE, assertThrows(ApiException::class.java) { parsing { odd.get("one") as JSONObject } }.message)
        assertEquals("删除主力", spaced("删除", "主力"))
        assertEquals("删除 blog.example.com", spaced("删除", "blog.example.com"))
        assertEquals("删除", spaced("删除", null))
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun themes() = listOf(arrayOf("light"), arrayOf("dark"))
    }
}
