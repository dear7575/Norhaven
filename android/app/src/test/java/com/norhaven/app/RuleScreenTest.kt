package com.norhaven.app

import android.app.Application
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import com.norhaven.app.data.About
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config

/** 自动处理：列表、编辑、试运行和从通知里确认。 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
class RuleScreenTest(theme: String) : ScreenCase(theme) {
    private val rules get() = fake.hub.rules

    private fun open(text: String = "夜里不响") {
        fake.hub.addDocker()
        fake.hub.addSites()
        fake.hub.addMenu()
        openPage(SettingsPage.RULES, text)
        waitUntil { model.rules.choices != null }
        settle()
    }

    private fun absent(text: String) = assertTrue("不该有“$text”", rule.onAllNodesWithText(text).fetchSemanticsNodes().isEmpty())

    private fun saved(route: String): JSONObject = fake.bodies.getValue(route)

    private fun create() {
        rule.onNodeWithContentDescription("新建规则").performClick()
        waitFor("选一个条件")
        settle()
    }

    private fun last(text: String) {
        waitFor(text)
        rule.onAllNodesWithText(text).onLast().performScrollToIfNeeded().performClick()
        settle()
    }

    /** 点开输入框，在面板里选一项。 */
    private fun choose(text: String, field: String = "请选择") {
        last(field)
        last(text)
    }

    @Test
    fun `列表、开关和夜里不响`() {
        rules.addRules()
        open("备份停了就再启动")
        find("已停下：登录已失效")
        shot("rules")
        find("等你确认")
        find("已启动 pg-backup")
        find("有新镜像就在半夜更新")
        shot("rules-more")
        rule.runOnIdle {}
        find("流量快用完就换线路")
        rule.onAllNodesWithContentDescription("打开流量快用完就换线路").onLast().performScrollToIfNeeded().performClick()
        settle()
        assertFalse(saved("PATCH /api/rules/a2").getBoolean("on"))
        assertFalse(model.rules.home!!.items.first { it.id == "a2" }.on)
        press("夜里不响")
        last("打开")
        choose("06:00", "07:00")
        shot("rules-quiet")
        assertTrue(rules.quiet.getBoolean("on"))
        assertEquals("06:00", rules.quiet.getString("to"))
    }

    @Test
    fun `没有模块时只能按时间，常用的不出现`() {
        fake.hub.services.clear()
        fake.hub.sources.clear()
        openPage(SettingsPage.RULES, "夜里不响")
        waitUntil { model.rules.choices != null }
        settle()
        absent("常用的可以直接加")
        create()
        last("选一个条件")
        waitFor("每天几点")
        absent("容器")
        absent("节点")
    }

    @Test
    fun `新建一条，先试运行再保存`() {
        open()
        create()
        last("选一个条件")
        shot("rule-kinds")
        last("网址")
        choose("博客")
        last("5 分钟")
        last("确定")
        waitFor("打不开 5 分钟")
        last("加一个条件")
        last("时间段")
        last("确定")
        last("选要做什么")
        last("操作容器")
        shot("rule-action")
        choose("blog")
        last("确定")
        last("再做一件事")
        last("通知我")
        last("确定")
        find("最多运行")
        shot("rule-edit")
        last("试运行")
        waitFor("现在不会触发")
        shot("rule-try")
        rule.onAllNodesWithContentDescription("关闭").onLast().performClick()
        settle()
        val tried = saved("POST /api/rules/try")
        assertEquals("ask", tried.getString("mode"))
        last("保存")
        waitFor("已保存")
        val body = saved("POST /api/rules")
        assertEquals("""{"type":"site","service":"w1","id":"1","name":"博客","seconds":300}""", body.getJSONObject("when").toString())
        assertEquals("""[{"type":"hours","from":"03:00","to":"05:00"}]""", body.getJSONArray("also").toString())
        assertEquals("restart", body.getJSONArray("then").getJSONObject(0).getString("action"))
        assertEquals("东京 02/blog", body.getJSONArray("then").getJSONObject(0).getString("id"))
        assertEquals("notify", body.getJSONArray("then").getJSONObject(1).getString("type"))
        assertEquals(SettingsPage.RULES, model.settings)
    }

    @Test
    fun `没有允许更新的容器不能选`() {
        open()
        create()
        last("选一个条件")
        last("每天几点")
        last("确定")
        last("选要做什么")
        last("操作容器")
        last("更新")
        last("请选择")
        waitFor("东京 02 · 运行中")
        absent("香港 01 · 停了")
    }

    @Test
    fun `脚本的按钮只选不按，确认的不能选`() {
        open()
        create()
        last("选一个条件")
        last("每天几点")
        last("确定")
        last("选要做什么")
        last("运行脚本")
        choose("登录脚本")
        waitFor("安全状态")
        fake.hub.presses.clear()
        last("安全状态")
        shot("rule-menu")
        assertTrue("选中的不会现在按", fake.hub.presses.isEmpty())
        rule.onNodeWithContentDescription("进入待登记").performScrollToIfNeeded().performClick()
        settle()
        assertEquals(listOf("pending"), fake.hub.presses.toList())
        waitFor("返回上一页")
        shot("rule-menu-next")
    }

    @Test
    fun `常用的先选好才能保存，也能改和删`() {
        rules.addRules()
        open("备份停了就再启动")
        press("网址打不开就重启容器")
        waitFor("新建规则")
        shot("rule-preset")
        assertFalse(model.rules.draft.ready)
        back()
        find("备份停了就再启动")
        rule.runOnIdle { model.rules.edit(model.rules.home!!.items.first()) }
        waitFor("修改规则")
        find("直接执行")
        tap("先问我")
        last("保存")
        waitFor("已保存")
        assertEquals("ask", saved("PUT /api/rules/a1").getString("mode"))
        assertEquals("", saved("PUT /api/rules/a1").getJSONArray("then").getJSONObject(0).getString("id"))
        rule.runOnIdle { model.rules.edit(model.rules.home!!.items.first()) }
        waitFor("修改规则")
        press("删除规则")
        last("删除")
        waitUntil { rules.items.none { it.getString("id") == "a1" } && model.settings == SettingsPage.RULES }
    }

    @Test
    fun `从通知打开，确认后执行`() {
        rules.addRules()
        fake.hub.addDocker()
        fake.hub.addRuleNotice()
        start()
        waitFor("个新验证码")
        rule.runOnIdle { model.openMail(About.RULE, "", "r1") }
        waitFor("24 小时内有效")
        settle()
        shot("rule-run")
        last("执行")
        waitUntil { rules.runs.first().getString("state") == "done" }
        waitUntil { model.rules.run?.state == "done" }
        settle()
        shot("rule-run-done")
    }

    @Test
    fun `停在确认那一步的，去脚本里自己按`() {
        rules.addRules()
        open("备份停了就再启动")
        rule.runOnIdle { model.rules.openRun = "r4" }
        waitFor("要你在脚本里确认")
        shot("rule-run-confirm")
        fake.hub.presses.clear()
        last("去脚本里确认")
        waitUntil { "page 5" in fake.hub.presses }
        assertNull(model.rules.openRun)
        assertNull(model.settings)
        assertTrue("不替用户确认", fake.hub.presses.none { "confirm" in it })
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun themes() = listOf("light", "dark")
    }
}
