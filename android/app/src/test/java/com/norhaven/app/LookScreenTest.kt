package com.norhaven.app

import android.app.Application
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import com.norhaven.app.data.Look
import com.norhaven.app.ui.Glyph
import com.norhaven.app.ui.Hue
import com.norhaven.app.ui.look
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config

/** 给脚本和模块选图标和颜色。 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
class LookScreenTest(theme: String) : ScreenCase(theme) {
    private fun saved(id: String) = fake.hub.sources.first { it.getString("id") == id }.let { it.getString("icon") to it.getString("hue") }

    private fun module(name: String) = model.modules.first { it.name == name }

    private fun openSettings(name: String) {
        waitUntil { model.hub.services != null && model.hub.sources != null }
        settle()
        rule.runOnIdle { model.configure(module(name)) }
        settle()
    }

    private fun choose(vararg labels: String) {
        press("图标和颜色")
        waitFor("恢复自动")
        labels.forEach { rule.onNodeWithContentDescription(it).performClick().assertIsSelected() }
    }

    @Test
    fun `脚本可以自己选图标和颜色，也能恢复自动`() {
        fake.hub.add("backup", "路由器重启完成", "用时 48 秒", 2)
        start()
        openSettings("备份脚本")
        assertEquals("没选时用服务器分的颜色", Glyph.Database to Hue.AMBER, module("备份脚本").look)
        shot("look-script")
        press("图标和颜色")
        waitFor("恢复自动")
        rule.onNodeWithContentDescription("琥珀色").assertIsSelected()
        rule.onNodeWithContentDescription("数据库").assertIsSelected()
        waitFor("路由器重启完成")
        rule.onNodeWithContentDescription("粉色").performClick().assertIsSelected()
        rule.onNodeWithContentDescription("地球").performClick().assertIsSelected()
        shot("look-pick")
        tap("保存")
        gone("恢复自动")
        assertEquals("globe" to "pink", saved("backup"))
        assertEquals(Glyph.Globe to Hue.PINK, module("备份脚本").look)
        rule.runOnIdle { model.settings = null }
        rule.runOnIdle { model.enter(Module.notices) }
        settle()
        shot("look-notices")
        openSettings("备份脚本")
        press("图标和颜色")
        waitFor("恢复自动")
        tap("恢复自动")
        gone("恢复自动")
        assertEquals("" to "", saved("backup"))
        assertEquals(Glyph.Database to Hue.AMBER, module("备份脚本").look)
    }

    @Test
    fun `Komari 也能选，原来的图标排在最前`() {
        start()
        waitUntil { model.hub.services != null && model.hub.sources != null }
        settle()
        rule.runOnIdle { model.enter(module("Komari")) }
        settle()
        dock(Tab.KOMARI_SET)
        settle()
        find("图标和颜色")
        choose("靛蓝")
        rule.onNodeWithContentDescription("原来的图标").assertIsSelected()
        shot("look-komari")
        tap("保存")
        gone("恢复自动")
        assertEquals("只换颜色，图标不变", "" to "indigo", saved("svc-k1"))
        assertEquals(Glyph.Server to Hue.INDIGO, module("Komari").look)
    }

    @Test
    fun `旧版服务器不能存，就不显示这一行`() {
        fake.hub.sources.forEach { one -> listOf("icon", "hue", "autoHue").forEach(one::remove) }
        start()
        openSettings("备份脚本")
        waitFor("修改名称")
        assertTrue(rule.onAllNodesWithText("图标和颜色").fetchSemanticsNodes().isEmpty())
        assertEquals("和以前一样按名称配", Glyph.Database to Hue.GREEN, module("备份脚本").look)
        assertEquals(null, model.hub.source("backup")?.look)
    }

    @Test
    fun `几个 Komari 合成一项时，用第一个选过的`() {
        start()
        waitUntil { model.hub.services != null && model.hub.sources != null }
        settle()
        val one = model.hub.services!!.first { it.isKomari }
        val two = one.copy(id = "k9", name = "备用")
        val source = model.hub.source("svc-k1")!!
        val picked = Look("bolt", "lime")
        fun merged(first: Look, second: Look) = Module.all(listOf(one, two), listOf(source.copy(look = first), source.copy(id = "svc-k9", look = second))).single().look
        assertEquals(Glyph.Bolt to Hue.LIME, merged(Look(), picked))
        assertEquals(Glyph.Server to Hue.GREEN, merged(Look(), Look()))
        assertEquals("不认识的当作没选，例如别的手机上的 App 更新", Glyph.Server to Hue.GREEN, merged(Look("rocket", "red"), Look()))
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun themes() = listOf("light", "dark")
    }
}
