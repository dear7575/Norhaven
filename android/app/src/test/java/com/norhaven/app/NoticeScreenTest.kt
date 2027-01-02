package com.norhaven.app

import android.app.Application
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** 文字通知和 Markdown 通知打开后的样子。 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
class NoticeScreenTest(theme: String) : ScreenCase(theme) {
    private fun open(title: String) {
        settle()
        rule.runOnIdle { model.hub.open(model.hub.notices.items.first { it.title == title }) }
        waitFor("复制内容")
        settle()
    }

    @Test
    fun `来电、短信、报告和 Markdown`() {
        val now = LocalDateTime.now(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
        fake.hub.add("ssh", "☎ +44 7700 900123", "通讯录名：未知号码\n通话时间：$now\n通话类型：未接来电\nSIM1_示例卡 · iPhone · $now", 1)
        fake.hub.add("ssh", "📩 10010", "【示例商店】您的验证码是582936，5分钟内有效，请勿告诉他人。详情见 shop.example.com/help\nSIM2_示例卡 · iPhone · $now", 2)
        fake.hub.add("backup", "✅ 异地备份完成 · VPS", "异地备份已同步到 阿里云\n💾 备份信息\n├ 来源：示例 VPS\n├ 文件：backup-0102.tar.gz\n├ 状态：🟢 正常\n├ 保存位置：示例对象存储里的一个名字很长很长的文件夹\n└ 大小：1.2 GB\n📦 保留情况\n├ 本地：7 份\n└ 异地：30 份", 3)
        val words = "**共 3 项**，[看详情](https://example.com/a)\n\n| 名称 | 大小 |\n| --- | ---: |\n| 数据库 | 1.2 GB |\n\n- 已上传\n- 用时 `48 秒`"
        fake.hub.add("backup", "日报", "共 3 项，看详情\n名称  大小\n数据库  1.2 GB\n已上传\n用时 48 秒", 4)
            .put("page", JSONObject().put("messageId", 9).put("title", "").put("blocks", org.json.JSONArray().put(JSONObject().put("type", "markdown").put("text", words))).put("buttons", org.json.JSONArray()))
        start()
        waitUntil { model.hub.sources != null }
        settle()
        rule.runOnIdle { model.enter(Module.notices) }
        waitFor("SSH 登录提醒 · 未知号码 · 未接来电")
        waitFor("SSH 登录提醒 · 验证码 582936")
        shot("text-list")

        open("☎ +44 7700 900123")
        waitFor("SIM1_示例卡 · iPhone")
        shot("text-call")
        tap("复制内容")
        assertEquals("复制的还是原文", "☎ +44 7700 900123\n通讯录名：未知号码\n通话时间：$now\n通话类型：未接来电\nSIM1_示例卡 · iPhone · $now", clipboard())
        rule.runOnIdle { model.hub.opened = null }

        open("📩 10010")
        shot("text-sms")
        tap("582 936")
        assertEquals("582936", clipboard())
        rule.runOnIdle { model.hub.opened = null }

        open("✅ 异地备份完成 · VPS")
        shot("text-report")
        rule.onNodeWithContentDescription("复制文件").performClick()
        settle()
        assertEquals("backup-0102.tar.gz", clipboard())
        rule.runOnIdle { model.hub.opened = null }

        open("日报")
        waitFor("看详情")
        assertEquals("标记不直接显示", 0, rule.onAllNodesWithText("**", substring = true).fetchSemanticsNodes().size)
        shot("text-markdown")
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun themes() = listOf("light", "dark")
    }
}
