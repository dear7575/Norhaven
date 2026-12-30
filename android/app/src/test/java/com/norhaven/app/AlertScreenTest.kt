package com.norhaven.app

import android.app.Application
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config

/** 节点的告警规则、暂停提醒，以及节点和续费、站点的关联。 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
class AlertScreenTest(theme: String) : ScreenCase(theme) {
    private fun openNode(id: String) {
        start()
        waitFor("个新验证码")
        waitUntil { model.hub.nodes.isNotEmpty() }
        rule.runOnIdle { model.hub.openNode = model.hub.nodes.first { it.id == id } }
        settle()
    }

    private fun nodeSetup(id: String) = fake.own.setup.getJSONArray("nodes").let { list -> (0 until list.length()).map(list::getJSONObject).first { it.getString("node") == id } }

    @Test
    fun `告警规则对全部节点有效，正在发生的排在最上面`() {
        fake.hub.fire("n7", "disk", 91, 7_200)
        fake.hub.fire("n1", "offline", null, 190)
        start()
        waitFor("伦敦 01 硬盘 91%")
        shot("alert-home")
        rule.runOnIdle { model.alerts.open("k1") }
        waitFor("正在告警")
        waitFor("超过 85%")
        shot("alert-rules")
        tap("内存")
        tap("提醒")
        waitFor("超过多少")
        shot("alert-rule")
        tap("90%")
        submit("保存", "已保存")
        val saved = fake.own.setup.getJSONObject("rules")
        assertEquals("{\"limit\":90,\"on\":true,\"seconds\":600}", saved.getJSONObject("ram").let { "{\"limit\":${it.getInt("limit")},\"on\":${it.getBoolean("on")},\"seconds\":${it.getInt("seconds")}}" })
        assertEquals("其他规则不变", 85, saved.getJSONObject("disk").getInt("limit"))
        gone("超过多少")
        press("恢复后也通知")
        waitUntil { !fake.own.setup.getBoolean("recover") }
    }

    @Test
    fun `节点可以单独设规则、暂停提醒和改提醒方式`() {
        fake.hub.fire("n7", "disk", 91, 7_200)
        openNode("n7")
        find("暂停提醒")
        shot("node-alerts")
        press("暂停提醒")
        waitFor("这次恢复前")
        shot("node-pause")
        tap("1 小时")
        waitUntil { nodeSetup("n7").getLong("paused") > 0 }
        settle()
        press("暂停提醒")
        tap("现在就恢复提醒")
        waitUntil { nodeSetup("n7").getLong("paused") == 0L }
        press("提醒方式")
        waitFor("和其他节点一样")
        tap("静音")
        waitUntil { nodeSetup("n7").getString("level") == "silent" }
        settle()
        press("规则")
        waitFor("没有单独设置的跟着其他节点一起变")
        // 前面的“85%”是硬盘的。
        tap("超过 85%")
        waitFor("只影响伦敦 01")
        tap("95%")
        submit("保存", "已保存")
        waitFor("单独设置")
        assertEquals(95, nodeSetup("n7").getJSONObject("rules").getJSONObject("disk").getInt("limit"))
        assertEquals("其他节点不受影响", 85, fake.own.setup.getJSONObject("rules").getJSONObject("disk").getInt("limit"))
        gone("超过多少")
        shot("node-rules")
        press("和其他节点一样")
        waitUntil { nodeSetup("n7").getJSONObject("rules").length() == 0 }
    }

    @Test
    fun `关联先给出可能的，确认后才显示在节点页`() {
        fake.hub.addNpm()
        fake.hub.addRenewlet()
        fake.own.addLinks()
        openNode("n2")
        find("找到 2 个可能的")
        assertTrue("没确认的不当成已关联", rule.onAllNodesWithText("香港 VPS").fetchSemanticsNodes().isEmpty())
        press("添加关联")
        waitFor("名称相近")
        waitFor("转发到这台的地址")
        shot("link-sheet")
        tap("登录脚本")
        press("保存")
        waitUntil { fake.own.links.count { it.getString("node") == "k1/n2" } == 3 }
        find("调整关联")
        waitFor("明天到期")
        shot("node-links")
        // 说明反向代理装在这台后，转发到本机地址的站点也归到这里。
        rule.runOnIdle { fake.own.home = "k1/n2" }
        press("调整关联")
        waitFor("装在哪台")
        press("保存")
        find("app.example.com")
    }

    @Test
    fun `续费项目里能看到到期后会受影响的服务器和站点`() {
        fake.hub.addNpm()
        fake.hub.addRenewlet()
        fake.own.addLinks()
        val id = fake.hub.renewlet.items.first().getString("id")
        fake.own.links.first { it.getString("kind") == "renew" }.put("target", id).put("node", "k1/n2").put("suggested", "")
        fake.own.links.filter { it.getString("kind") == "site" }.forEach { it.put("node", "k1/n2").put("suggested", "") }
        openPanel("renewlet", "30 天内", Spot("item", id))
        find("到期后会受影响")
        find("3 个站点")
        shot("renew-affected")
        press("香港 01")
        waitUntil { model.hub.openNode?.id == "n2" }
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun themes() = listOf("light", "dark")
    }
}
