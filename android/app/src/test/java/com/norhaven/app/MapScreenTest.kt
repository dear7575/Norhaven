package com.norhaven.app

import android.app.Application
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.norhaven.app.data.NodeHistory
import com.norhaven.app.data.Places
import com.norhaven.app.data.Store
import com.norhaven.app.ui.hoursOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/** 节点地图和大屏。 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
class MapScreenTest(theme: String) : ScreenCase(theme) {
    private fun open() {
        start()
        waitFor("个新验证码")
        switchTo("Komari")
        dock(Tab.MAP)
        waitFor("个地区")
        settle()
    }

    private fun last(text: String) {
        waitFor(text)
        rule.onAllNodesWithText(text).onLast().performScrollToIfNeeded().performClick()
        settle()
    }

    private fun absent(text: String) = assertTrue("不该有“$text”", rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isEmpty())

    private fun wall(text: String) {
        start()
        waitFor("个新验证码")
        settle()
        rule.runOnIdle { model.wall = true }
        waitFor(text)
        settle()
    }

    @Test
    fun `地图，换线路，点一台看详情`() {
        open()
        waitFor("7 个地区")
        shot("map")
        filter("上海电信", "map-lines")
        assertEquals("上海电信", model.mapLine)
        assertEquals("下次打开还是这条线路", "上海电信", Store(app).mapLine)
        shot("map-line")
        val map = rule.onNodeWithContentDescription("节点地图", substring = true)
        val spot = Places.country("SG")!!
        map.performTouchInput { click(Offset(Places.x(spot.lon) * width, Places.y(spot.lat) * width)) }
        waitFor("看节点")
        settle()
        shot("map-node")
        last("看节点")
        waitUntil { model.hub.openNode?.name == "新加坡 01" }
    }

    @Test
    fun `离线的节点，改我在哪`() {
        open()
        find("日本，离线 3 分钟")
        press("东京 02")
        waitFor("最后在线")
        shot("map-offline")
        rule.onNodeWithContentDescription("关闭").performClick()
        settle()
        press("我在哪")
        last("广州")
        assertEquals("广州", Store(app).mapHome)
        assertEquals("广州", model.mapHome)
    }

    @Test
    fun `不知道在哪的只在列表里`() {
        fake.hub.nodes.forEach { it.put("region", "") }
        start()
        waitFor("个新验证码")
        switchTo("Komari")
        dock(Tab.MAP)
        waitFor("还不知道节点在哪")
        find("台不知道在哪")
        find("法兰克福 01")
    }

    @Test
    fun `按名称认出城市，按小时平均`() {
        fun node(name: String, region: String) = com.norhaven.app.data.Node("k", "1", name, region, "", "", 1, true, null, 0, null, null, 0, null, 0, null, null, null, null, emptyList(), 0, 0, null)
        assertEquals("洛杉矶", Places.of(node("LA-9929", "US"))?.name)
        assertEquals("洛杉矶", Places.of(node("洛杉矶 01", "us"))?.name)
        assertEquals("缩写在别的词里不算", "美国", Places.of(node("Atlas", "US"))?.name)
        assertEquals("国家对不上时不按名称猜", "日本", Places.of(node("LA relay", "JP"))?.name)
        assertEquals("英国", Places.of(node("x", "UK"))?.name)
        assertNull(Places.of(node("x", "")))
        assertEquals("上海", Places.home("没有这个地方").name)
        assertTrue("陆地没有出界", Places.dots.all { (x, y) -> x in 0f..1f && y in 0f..Places.HEIGHT })
        val start = Instant.ofEpochSecond(0)
        val history = NodeHistory(start, start.plusSeconds(86_400), emptyList(), listOf(start.plusSeconds(60) to 40.0, start.plusSeconds(120) to 60.0, start.plusSeconds(86_400) to 9.0), emptyList())
        val hours = hoursOf(history, "")
        assertEquals(50.0, hours[0]!!, 0.01)
        assertNull(hours[1])
        assertEquals(9.0, hours[23]!!, 0.01)
    }

    @Test
    @Config(qualifiers = "zh-rCN-w844dp-h390dp-land-xhdpi")
    fun `大屏平时和出事时`() {
        fake.hub.addSites()
        fake.hub.addDocker()
        fake.hub.addRenewlet()
        fake.hub.addIncident()
        wall("东京 02 离线")
        waitFor("影响")
        settle()
        shot("wall-alarm")
        last("知道了")
        waitFor("要处理")
        waitUntil { model.board.facts.size >= 3 }
        settle()
        shot("wall")
        absent("知道了")
        rule.onNodeWithContentDescription("节点地图", substring = true).performTouchInput { click(Offset(4f, 4f)) }
        rule.onNodeWithContentDescription("节点地图", substring = true)
        rule.activity.onBackPressedDispatcher.let { back -> rule.runOnIdle { back.onBackPressed() } }
        waitFor("个新验证码")
        assertFalse(model.wall)
    }

    @Test
    @Config(qualifiers = "zh-rCN-w844dp-h390dp-land-xhdpi")
    fun `1 小时别提醒，恢复后再离线又变红`() {
        wall("东京 02 离线")
        last("1 小时别提醒")
        waitFor("要处理")
        assertEquals(3600, fake.bodies.values.first { it.has("seconds") }.getInt("seconds"))
        val node = fake.hub.nodes.first { it.getString("name") == "东京 02" }
        node.put("online", true)
        rule.runOnIdle { model.hub.loadServices() }
        waitUntil { model.hub.nodes.all { it.online } }
        settle()
        node.put("online", false)
        rule.runOnIdle { model.hub.loadServices() }
        waitFor("知道了")
    }

    @Test
    fun `从总览进大屏，竖着也能看`() {
        fake.hub.nodes.forEach { it.put("online", true) }
        start()
        waitFor("个新验证码")
        press("大屏")
        assertTrue(model.wall)
        waitFor("要处理")
        settle()
        shot("wall-tall")
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun themes() = listOf("light", "dark")
    }
}
