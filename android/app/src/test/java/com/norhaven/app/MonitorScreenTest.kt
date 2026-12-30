package com.norhaven.app

import android.app.Application
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config

/** 网址监测：添加模块、列表、详情、添加和暂停。 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
class MonitorScreenTest(theme: String) : ScreenCase(theme) {
    private val sites get() = fake.hub.watched

    private fun open(vararg spots: Spot) {
        fake.hub.addSites()
        openPanel("sites", "1 个打不开", *spots)
    }

    @Test
    fun `不用填地址就能添加，只能加一份`() {
        openPage(SettingsPage.ADD, "可以")
        waitUntil { model.hub.services != null && model.hub.sources != null }
        settle()
        find("网址监测")
        rule.onNodeWithContentDescription("添加网址监测").performClick()
        waitUntil { model.hub.services!!.any { it.kind == "sites" } }
        settle()
        val body = fake.bodies.getValue("POST /api/hub/services/login")
        assertEquals("sites" to "", body.getString("kind") to body.optString("baseUrl"))
        find("网址监测")
        assertTrue(rule.onAllNodesWithContentDescription("再加一个网址监测").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun `总览、列表和详情`() {
        fake.hub.addSites()
        start()
        waitFor("个新验证码")
        find("4/5")
        find("10 秒内没有回应")
        shot("sites-card")
        rule.runOnIdle { model.enter(model.hub.services!!.first { it.kind == "sites" }) }
        waitFor("1 个打不开")
        waitFor("142 ms")
        settle()
        shot("sites")
        press("网盘")
        waitFor("打不开已 6 分钟")
        shot("site-down")
        find("断开记录")
        waitFor("还没恢复")
        shot("site-breaks")
        press("监测")
        waitUntil { !sites.items[1].getBoolean("enabled") }
        waitFor("已暂停")
        back()
        press("相册")
        waitFor("近 24 小时响应时间")
        shot("site-up")
        press("立即检查")
        waitUntil { sites.bodies.containsKey("POST sites/5/check") }
        press("删除")
        waitFor("不能恢复")
        rule.onAllNodesWithText("删除").onLast().performClick()
        waitUntil { sites.items.size == 4 }
        gone("相册")
    }

    @Test
    fun `添加时先检查，打不开也可以坚持添加`() {
        open()
        rule.onNodeWithContentDescription("添加网址").performClick()
        waitFor("反向代理里还有 2 个没加")
        shot("site-add")
        type("https://", "https://bad.example.com")
        confirm("检查并添加", "找不到这个域名")
        assertEquals("没确认时不添加", 5, sites.items.size)
        shot("site-add-error")
        press("仍然添加")
        waitUntil { sites.items.size == 6 }
        assertEquals(60, sites.items.last().getInt("every"))
        waitUntil { model.panel.pages.isEmpty() }
        settle()
        rule.onNodeWithContentDescription("添加网址").performClick()
        press("反向代理里还有 2 个没加")
        waitFor("git.example.com")
        shot("site-candidates")
        rule.onNodeWithContentDescription("添加 wiki.example.com").performClick()
        waitUntil { sites.items.any { it.getString("name") == "wiki.example.com" } }
        gone("wiki.example.com")
    }

    @Test
    fun `修改网址，搜索和模块设置`() {
        open(Spot("sites", "3"))
        waitFor("能打开")
        rule.onAllNodesWithContentDescription("编辑").onLast().performClick()
        waitFor("多久检查一次")
        tap("5 分钟")
        press("更多")
        type("可以不填", "收件箱")
        shot("site-edit")
        confirm("保存", "已保存")
        assertEquals(300 to "收件箱", sites.items[2].run { getInt("every") to getString("keyword") })
        back()
        rule.runOnIdle { model.panel.monitor.keyword = "photo" }
        gone("博客")
        waitFor("相册")
        rule.runOnIdle { model.panel.monitor.keyword = "" }
        dock(Tab.WATCHED_SET)
        waitFor("名称")
        assertTrue("没有地址和密码可改", rule.onAllNodesWithText("名称、地址和密码").fetchSemanticsNodes().isEmpty())
        shot("sites-set")
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun themes() = listOf("light", "dark")
    }
}
