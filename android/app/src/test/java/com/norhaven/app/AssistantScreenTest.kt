package com.norhaven.app

import android.app.Application
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import com.norhaven.app.data.RulePart
import com.norhaven.app.data.Store
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config

/** AI 助手：连接模型、勾选能看的内容、提问、发送记录和总结邮件。 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
class AssistantScreenTest(theme: String) : ScreenCase(theme) {
    private val assistant get() = fake.hub.assistant

    private fun absent(text: String) = assertTrue("不该有“$text”", rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isEmpty())

    private fun last(text: String) {
        waitFor(text)
        rule.onAllNodesWithText(text).onLast().performScrollToIfNeeded().performClick()
        settle()
    }

    private fun ask(text: String) {
        type("问点什么", text)
        rule.onNodeWithContentDescription("发送").performClick()
    }

    @Test
    fun `没连接时从头连好，自动打开`() {
        openPage(SettingsPage.ASSISTANT, "还没有连接")
        shot("ai-empty")
        last("打开 AI 助手")
        waitFor("获取模型")
        assertFalse("还没有模型时不能打开", assistant.on)
        type("例如 https://api.example.com/v1", "https://api.example.com/v1")
        // 有的密钥很长，复制时还会夹带换行。
        val key = "eyJ" + "a1B2-_.".repeat(700)
        type("接口给的 API Key", " ${key.take(2000)}\n${key.drop(2000)} ")
        shot("ai-connect")
        last("获取模型")
        waitFor("选择模型")
        last("model-b-pro")
        last("测试一下")
        waitFor("可以用，1.2 秒答完")
        shot("ai-models")
        val tested = fake.bodies.getValue("POST /api/assistant/test")
        assertEquals("model-b-pro", tested.getString("model"))
        assertEquals("不截断，换行去掉", key, tested.getString("key"))
        last("就用这个")
        waitFor("已打开 AI 助手")
        assertTrue(assistant.on)
        assertEquals("model-b-pro", assistant.model)
        waitUntil { model.settings == SettingsPage.ASSISTANT }
        settle()
        shot("ai-settings")
    }

    @Test
    fun `取不到列表时手动填，不改密钥就不传`() {
        assistant.connect()
        assistant.broken = "这个接口不提供模型列表"
        openPage(SettingsPage.AI_MODEL, "连接模型")
        last("获取模型")
        waitFor("这个接口不提供模型列表")
        last("手动填写名称")
        rule.onNodeWithContentDescription("和接口文档里写的一样").performScrollToIfNeeded()
        type("和接口文档里写的一样", "x-")
        last("确定")
        shot("ai-manual")
        last("测试一下")
        waitFor("这个接口不提供模型列表")
        last("就用这个")
        waitFor("已保存")
        assertTrue(assistant.model.contains("x-"))
        assertFalse("没有改密钥时不传", fake.bodies.getValue("PUT /api/assistant/model").has("key"))
    }

    @Test
    fun `勾选、次数、清空和断开`() {
        assistant.connect()
        openPage(SettingsPage.ASSISTANT, "它能看到什么")
        absent("续费和花费")
        find("邮件正文")
        last("邮件正文")
        settle()
        assertTrue("mails" in assistant.sees)
        press("每天最多问")
        last("20 次")
        assertEquals(20, assistant.limit)
        press("断开模型")
        shot("ai-leave")
        last("断开")
        waitFor("已断开")
        assertFalse(assistant.on)
        assertFalse(assistant.hasKey)
    }

    @Test
    fun `提问，看图，打开提到的节点`() {
        assistant.connect()
        fake.hub.addRenewlet()
        openPage(SettingsPage.CHAT, "这周哪台服务器最闲？")
        shot("ai-chat-empty")
        ask("哪台最闲？")
        waitFor("香港 01 最闲")
        settle()
        shot("ai-chat")
        waitFor("没有连上：NPM")
        ask("那它多少钱？")
        waitUntil { assistant.asked.size == 2 }
        settle()
        val history = assistant.asked[1].getJSONArray("history")
        assertEquals("哪台最闲？", history.getJSONObject(0).getString("question"))
        assertEquals("关掉 App 再打开还在", 2, com.norhaven.app.data.readTurns(Store(app).chat).size)
        press("到期前提醒我")
        waitUntil { model.settings == SettingsPage.RULE }
        assertEquals(RulePart.RENEW, model.rules.draft?.`when`?.type)
        assertEquals("vps", model.rules.draft?.`when`?.id)
        assertTrue("只是填好，没有保存", fake.hub.rules.items.isEmpty())
        rule.runOnIdle { model.openSettings(SettingsPage.CHAT) }
        settle()
        press("看香港 01")
        waitUntil { model.hub.openNode?.name == "香港 01" }
        assertNull(model.settings)
    }

    @Test
    fun `答不出来可以重试，关着时不能问`() {
        assistant.connect()
        assistant.broken = "今天已经问了 50 次"
        openPage(SettingsPage.CHAT, "AI 助手")
        ask("在吗")
        waitFor("今天已经问了 50 次")
        settle()
        shot("ai-chat-error")
        assistant.broken = null
        last("重试")
        waitFor("香港 01 最闲")
        assistant.on = false
        rule.runOnIdle { model.openSettings(SettingsPage.ASSISTANT) }
        waitFor("它能看到什么")
        settle()
        press("清空对话")
        last("清空")
        waitUntil { model.assistant.turns.isEmpty() }
        assertTrue(com.norhaven.app.data.readTurns(Store(app).chat).isEmpty())
        rule.runOnIdle { model.openSettings(SettingsPage.CHAT) }
        waitFor("去打开 AI 助手")
        absent("问点什么")
    }

    @Test
    fun `发送记录能看全文，也能清空`() {
        assistant.connect()
        assistant.answer("POST", "/api/assistant/ask", org.json.JSONObject().put("question", "哪台最闲？"), emptySet())
        openPage(SettingsPage.SENT, "哪台最闲？")
        shot("ai-log")
        press("哪台最闲？")
        waitFor("n1 东京 02 离线")
        shot("ai-log-one")
        rule.runOnIdle { model.assistant.openRecord = null }
        settle()
        rule.onAllNodesWithContentDescription("清空").onLast().performClick()
        last("清空")
        waitFor("还没有发送过")
    }

    @Test
    fun `总结长邮件，没勾选时没有`() {
        assistant.connect()
        assistant.sees = listOf("nodes", "mails")
        start()
        waitFor("个新验证码")
        openMail()
        settle()
        val long = fake.mails.first { !it.isNull("text") || it.has("html") }
        long.put("text", "机房维护通知。".repeat(80))
        rule.runOnIdle { model.mail.open(long.getLong("id")) }
        waitFor("总结这封邮件")
        shot("ai-mail")
        last("总结这封邮件")
        waitFor("不用处理")
        shot("ai-mail-done")
        assertTrue("机房维护通知" in fake.bodies.getValue("POST /api/assistant/mail").getString("text"))
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun themes() = listOf("light", "dark")
    }
}
