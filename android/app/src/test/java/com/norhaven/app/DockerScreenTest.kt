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

/** 容器管理和离线的经过。 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
class DockerScreenTest(theme: String) : ScreenCase(theme) {
    private val docker get() = fake.hub.containers

    private fun open(vararg spots: Spot) {
        fake.hub.addDocker()
        openPanel("docker", "7 个容器", *spots)
    }

    private fun absent(text: String) = assertTrue("不该有“$text”", rule.onAllNodesWithText(text).fetchSemanticsNodes().isEmpty())

    /** 确认框里的按钮和页面上的同名。 */
    private fun agree(button: String) {
        rule.onAllNodesWithText(button).onLast().performClick()
        settle()
    }

    @Test
    fun `不用填地址就能添加`() {
        openPage(SettingsPage.ADD, "可以")
        waitUntil { model.hub.services != null && model.hub.sources != null }
        settle()
        find("看各台机器上的 Docker 容器")
        rule.onNodeWithContentDescription("添加容器").performClick()
        waitUntil { model.hub.services!!.any { it.kind == "docker" } }
        settle()
        assertEquals("docker", fake.bodies.getValue("POST /api/hub/services/login").getString("kind"))
    }

    @Test
    fun `总览、列表、筛选和搜索`() {
        fake.hub.addDocker()
        start()
        waitFor("个新验证码")
        find("台机器")
        find("backup-job")
        shot("docker-card")
        rule.runOnIdle { model.enter(model.hub.services!!.first { it.kind == "docker" }) }
        waitFor("7 个容器")
        waitFor("1 个停了")
        waitFor("2 个可更新")
        settle()
        shot("docker")
        find("mailpit")
        shot("docker-list")
        filter("东京 02")
        absent("openlist · 香港 01")
        assertEquals("h2", model.panel.docker.host)
        clearFilter()
        rule.runOnIdle { model.panel.docker.keyword = "mysql" }
        gone("mailpit")
        rule.runOnIdle { model.panel.docker.keyword = "" }
        dock(Tab.MACHINES)
        waitFor("2 台机器")
        shot("docker-hosts")
        dock(Tab.DOCKER_SET)
        press("现在查一次")
        waitFor("正在查")
        shot("docker-set")
    }

    @Test
    fun `停了的看日志、再启动`() {
        open()
        rule.onNodeWithContentDescription("看 backup-job 的日志").performClick()
        waitFor("no space left on device")
        settle()
        shot("docker-logs")
        tap("只看错误 1")
        gone("backup started")
        back()
        press("backup-job")
        waitFor("已停止 2 小时")
        waitFor("退出码 1")
        shot("docker-stopped")
        press("启动")
        waitFor("已启动 backup-job")
        waitUntil { docker.find("backup-job").getString("state") == "running" }
        find("其他")
        press("停止")
        waitFor("用到它的服务会中断")
        shot("docker-stop")
        agree("停止")
        waitFor("已停止 backup-job")
        assertEquals("exited", docker.find("backup-job").getString("state"))
    }

    @Test
    fun `更新前说明后果，更新时看得到每一步`() {
        open(Spot("hosts", "h1/containers/openlist"))
        waitFor("近 24 小时内存")
        shot("docker-box")
        rule.onAllNodesWithText("更新").onLast().performClick()
        waitFor("自动换回现在这版")
        shot("docker-update")
        docker.moving = false
        agree("更新")
        waitFor("正在等那台机器来取")
        docker.moving = true
        waitFor("检查能不能用")
        waitFor("4.1.0 → 4.2.0")
        waitFor("已更新")
        settle()
        shot("docker-done")
        back()
        waitFor("现在 4.2.0")
        absent("更新")
    }

    @Test
    fun `更新到一半和换回旧版的样子`() {
        fake.hub.addDocker()
        val half = docker.updating("norhaven", 3)
        openPanel("docker", "7 个容器", Spot("task", half))
        waitFor("正在更新")
        waitFor("用原来的端口、数据和设置")
        shot("docker-updating")
        back()
        val failed = docker.updating("openlist", 3, "新版本启动后退出了，退出码 1", "已换回旧版本")
        rule.runOnIdle { model.panel.go("task", failed) }
        waitFor("没有成功")
        waitFor("已换回旧版本")
        waitFor("退出码 1")
        shot("docker-restored")
    }

    @Test
    fun `全部更新一个一个来，没有权限的机器不出现按钮`() {
        docker.find("mailpit").put("update", true)
        open()
        press("全部更新")
        waitFor("更新 2 个容器？")
        shot("docker-all")
        agree("全部更新")
        waitFor("这一批")
        shot("docker-batch")
        assertEquals(listOf("h1/norhaven", "h1/openlist"), docker.bodies.getValue("POST update-all").getJSONArray("items").let { list -> List(list.length()) { list.getString(it) } })
        // 两个都更新完要轮询十来次，分开等，电脑忙的时候才不会超时。
        waitUntil { docker.tasks.any { it.getString("state") == "done" } }
        waitUntil { docker.tasks.all { it.getString("state") == "done" } }
        waitFor("已更新")
        back()
        waitFor("1 个可更新")
        assertTrue(rule.onAllNodesWithContentDescription("更新 mailpit").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun `添加机器得到命令，权限写在命令里`() {
        open()
        rule.onNodeWithContentDescription("添加机器").performClick()
        waitFor("怎样保证安全")
        shot("docker-new")
        press("不对应")
        press("首尔 01")
        press("更新镜像")
        confirm("生成安装命令", "只显示这一次")
        shot("docker-command")
        assertEquals("首尔 01" to """["restart"]""", docker.bodies.getValue("POST hosts").run { getString("name") to getJSONArray("allow").toString() })
        press("复制命令")
        val command = clipboard()!!
        assertTrue(command, command.startsWith("curl -fsSL -H \"X-Docker-Token: docker-token-for-tests\" ${fake.url}/api/docker/install | sudo sh -s -- ") && command.endsWith(" docker-token-for-tests restart"))
        docker.hosts.last().put("ago", 3)
        waitFor("已经连上")
        press("已经连上")
        waitFor("不允许")
        shot("docker-host")
        press("名称")
        type("例如 香港 01", " 备用")
        confirm("保存", "已保存")
        press("移除机器")
        waitFor("自己卸载")
        agree("移除")
        waitUntil { docker.hosts.size == 2 }
    }

    @Test
    fun `机器连不上时说明是断开前的状态`() {
        docker.hosts[1].put("down", true).put("ago", 900)
        open()
        waitFor("小程序连不上，下面是断开前的状态")
        shot("docker-lost")
        press("mailpit")
        waitFor("这台机器连不上了")
        press("重启")
        absent("会断开一小会儿。")
    }

    @Test
    fun `离线的经过，受影响的点得进去`() {
        fake.hub.addSites()
        fake.hub.addDocker()
        fake.hub.addIncident()
        start()
        waitFor("个新验证码")
        rule.runOnIdle { model.hub.openIncident = 7 }
        waitFor("影响 2 个网址、1 个脚本、1 台机器的容器")
        settle()
        shot("incident")
        find("还没恢复")
        shot("incident-time")
        press("博客")
        waitUntil { model.panel.service?.kind == "sites" }
        settle()
    }

    @Test
    fun `通知和节点页都能看经过`() {
        fake.hub.addSites()
        fake.hub.addIncident()
        start()
        waitFor("个新验证码")
        switchTo("通知")
        press("东京 02 离线，影响 2 个网址")
        waitFor("看经过")
        shot("incident-notice")
        press("看经过")
        waitUntil { model.hub.openIncident == 7L }
        press("看节点")
        waitUntil { model.hub.openIncident == null && model.hub.openNode != null }
        press("看这次离线的经过")
        waitUntil { model.hub.openIncident == 7L }
        settle()
    }

    @Test
    fun `恢复以后只说一次`() {
        fake.hub.addIncident(over = true)
        start()
        waitFor("个新验证码")
        rule.runOnIdle { model.hub.openIncident = 7 }
        waitFor("离线了 10 分钟")
        absent("1 小时别提醒")
        shot("incident-over")
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun themes() = listOf("light", "dark")
    }
}
