package com.norhaven.app

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import com.norhaven.app.data.DriveItem
import com.norhaven.app.ui.ClawTheme
import com.norhaven.app.ui.ShareSheet
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** 网盘：浏览、整理、上传下载、邮件附件，以及从别的 App 分享过来。 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
class DriveScreenTest(private val look: String) : ScreenCase(look) {
    private val drive get() = fake.hub.drive
    private val pack = "/本地硬盘/备份"

    @After
    fun stop() = Transfers.clear()

    private fun open(vararg spots: Spot) {
        fake.hub.addDrive()
        openPanel("openlist", "3 个存储", *spots)
    }

    private fun agree(button: String) {
        rule.onAllNodesWithText(button).onLast().performClick()
        settle()
    }

    private fun picked(name: String, size: Int = 3_000): Uri = Uri.parse("content://photos.example/$name").also { uri ->
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { ByteArray(size) { 7 }.inputStream() }
    }

    private fun sent(name: String) = waitUntil { Transfers.items.any { it.name == name && !it.live } }.also { settle() }

    @Test
    fun `登录、总览和首页`() {
        addModule("网盘", "用户名")
        type("https://drive.example.com", "http://openlist:5244")
        type("admin", "norhaven")
        type("密码", "right-password")
        shot("drive-login")
        press("登录")
        saved()
        assertEquals("openlist", fake.bodies.getValue("POST /api/hub/services/login").getString("kind"))
        rule.runOnIdle {
            model.settings = null
            model.enter(model.hub.services!!.first { it.kind == "openlist" })
        }
        waitFor("3 个存储")
        waitFor("412 / 960 GB")
        press("本地硬盘")
        press("备份")
        waitFor("录屏.mp4")
        shot("drive-folder")
        back()
        back()
        waitFor("本地硬盘 / 备份")
        shot("drive")
        filter("大小")
        assertEquals("size", model.store.driveSort)
        rule.runOnIdle { model.openHome() }
        find("对象存储")
        shot("drive-card")
    }

    @Test
    fun `文件能改名、移动、复制和删除`() {
        open(Spot("list", pack))
        press("说明.md")
        waitFor("存到手机")
        shot("drive-file")
        press("改名")
        type("说明.md", "2")
        submit("保存", "已改名")
        assertEquals("/本地硬盘/备份/说明.md", drive.bodies.getValue("rename").getString("path"))
        press("录屏.mp4")
        press("移动")
        waitFor("移动到")
        tap("上一级")
        press("账单")
        waitFor("本地硬盘 / 账单")
        shot("drive-pick")
        submit("移动到这里", "已移动")
        assertTrue("/本地硬盘/账单/录屏.mp4" in drive.files)
        gone("录屏.mp4")
        drive.later = true
        press("旅行照片.jpg")
        press("复制")
        tap("上一级")
        submit("复制到这里", "正在后台复制")
        press("旅行照片.jpg")
        press("删除")
        waitFor("不能恢复")
        agree("删除")
        waitFor("已删除 旅行照片.jpg")
        gone("旅行照片.jpg")
        assertTrue("$pack/旅行照片.jpg" !in drive.files)
    }

    @Test
    fun `删掉正在看的文件夹后退回上一级`() {
        open(Spot("list", "/本地硬盘"), Spot("list", pack))
        press("改名、移动或删除这个文件夹")
        press("删除")
        agree("删除")
        waitFor("已删除 备份")
        waitUntil { model.panel.pages.map { it.id } == listOf("/本地硬盘") }
        assertEquals("/本地硬盘", model.store.driveFolder("o1"))
    }

    @Test
    fun `搜索网盘，没有建立索引时说明原因`() {
        open()
        rule.runOnIdle { model.panel.drive.keyword = "说明" }
        waitFor("说明.md")
        waitFor("本地硬盘 / 备份")
        drive.indexed = false
        rule.runOnIdle { model.panel.drive.keyword = "录屏" }
        waitFor("还没有打开搜索")
        shot("drive-search")
    }

    @Test
    fun `上传，网盘自己接着传完才算好`() {
        open(Spot("list", pack))
        drive.steps = listOf(40, 80)
        rule.onNodeWithContentDescription("上传或新建").performClick()
        waitFor("照片和视频")
        shot("drive-upload")
        press("新建文件夹")
        type("例如 备份", "照片")
        submit("新建", "已新建 照片")
        assertTrue("$pack/照片" in drive.files)
        rule.runOnIdle { model.panel.drive.upload(pack, listOf(picked("a.jpg"), picked("b.jpg"))) }
        sent("b.jpg")
        assertEquals(listOf(TransferState.DONE, TransferState.DONE), Transfers.items.map { it.state })
        assertArrayEquals(ByteArray(3_000) { 7 }, drive.content["$pack/a.jpg"])
        find("a.jpg")
        assertEquals(listOf(pack), model.store.drivePlaces("o1"))
    }

    @Test
    fun `正在传的和没传成的`() {
        open()
        drive.steps = List(400) { 62 }
        rule.runOnIdle { model.panel.drive.upload(pack, listOf(picked("IMG_2041.jpg", 6_800_000), picked("IMG_2042.jpg"), picked("IMG_2043.jpg"))) }
        waitUntil { Transfers.items.any { it.state == TransferState.CLOUD && it.cloud > 0.5 } }
        waitFor("正在上传")
        shot("drive-sending")
        rule.runOnIdle { model.tab = Tab.TRANSFERS }
        waitFor("正在传 3 个")
        rule.onAllNodesWithContentDescription("取消 IMG_2042.jpg").onLast().performClick()
        waitFor("正在传 2 个")
        shot("drive-transfers")
        drive.failed = "空间不足"
        waitFor("没有传到网盘：空间不足")
        drive.failed = ""
        drive.steps = emptyList()
        sent("IMG_2043.jpg")
        rule.onAllNodesWithContentDescription("重试 IMG_2041.jpg", substring = true).onLast().performClick()
        waitUntil { Transfers.items.all { it.state == TransferState.DONE } }
        waitFor("传完 2 个")
        shot("drive-sent")
        tap("清空")
        waitFor("还没有传过文件")
    }

    @Test
    fun `手机直接下载，连不上才问要不要转发`() {
        freshSharing()
        open(Spot("list", pack))
        val item = DriveItem("说明.md", pack, false, 3_100, null, "text")
        fake.githubDown = true
        rule.runOnIdle { Transfers.download(app, "o1", item, view = true) }
        waitFor("改由服务器转发？")
        assertTrue(fake.requests.none { it.startsWith("GET /api/hub/services/o1/content") })
        shot("drive-relay")
        agree("转发")
        waitUntil { Transfers.items.single().state == TransferState.DONE }
        settle()
        assertTrue(fake.requests.any { it.startsWith("GET /api/hub/services/o1/content") })
        val opened = shadowOf(app).nextStartedActivity ?: shadowOf(rule.activity).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, opened.action)
        assertEquals(4_000L, File(app.cacheDir, "open/说明.md").length())
        assertTrue("不能把登录信息带给网盘：${fake.githubTokens}", fake.githubTokens.isEmpty())
    }

    @Test
    fun `没有写入权限时只能下载`() {
        drive.write = false
        open(Spot("list", pack))
        assertTrue(rule.onAllNodesWithContentDescription("上传或新建").fetchSemanticsNodes().isEmpty())
        press("说明.md")
        waitFor("存到手机")
        assertTrue(rule.onAllNodesWithText("改名").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun `自动存附件的发件人`() {
        open()
        dock(Tab.DRIVE_SET)
        press("自动存附件的发件人")
        waitFor("billing@example.com")
        shot("drive-saves")
        rule.onNodeWithContentDescription("移除 billing@example.com").performClick()
        agree("移除")
        waitFor("还没有发件人")
        assertTrue(drive.saves.isEmpty())
    }

    @Test
    fun `总览的搜索也找网盘里的文件`() {
        fake.hub.addDrive()
        start()
        waitFor("个新验证码")
        rule.onNodeWithContentDescription("搜索").performClick()
        rule.runOnIdle { model.search.search("说明") }
        waitUntil { model.search.groups.any { it.module.kind == "openlist" } }
        press("说明.md")
        waitFor("存到手机")
        assertEquals(listOf(pack), model.panel.pages.map { it.id })
    }

    @Test
    fun `下拉栏按钮和暂停提醒的设置`() {
        openPage(SettingsPage.TILES, "显示最新的一个，点一下复制")
        waitFor("暂停提醒")
        shot("tiles")
        back()
        rule.runOnIdle { model.openSettings(SettingsPage.NOTIFY) }
        waitFor("暂停提醒 1 小时")
        tap("暂停提醒 1 小时")
        waitFor("到 ")
        assertTrue(model.store.pausedUntil() != null)
        shot("pause")
    }

    // ---------- 邮件附件 ----------

    @Test
    fun `Mailpit 的附件存进网盘，以后也自动存`() {
        fake.hub.addDrive()
        fake.hub.addMailpit()
        openPanel("mailpit", "今天收到")
        press("您的包裹已到达驿站")
        waitFor("取件说明.pdf")
        press("存到网盘")
        waitFor("以后这个发件人的附件都存这里")
        press("选一个文件夹")
        waitFor("最上层")
        press("本地硬盘")
        press("账单")
        waitFor("本地硬盘 / 账单")
        agree("放在这里")
        press("以后这个发件人的附件都存这里")
        shot("keep")
        submit("存 1 个文件", "已存 1 个文件")
        val sent = drive.bodies.getValue("save")
        assertEquals(listOf("p1", "a3", "/本地硬盘/账单", "[\"2\"]"), listOf(sent.getString("service"), sent.getString("message"), sent.getString("folder"), "${sent.getJSONArray("names")}"))
        assertEquals("express@parcel.example", drive.saves.last().getString("sender"))
    }

    @Test
    fun `ClawEmail 的附件能存，但不能自动存`() {
        fake.attachments = JSONArray("""[{"provider_part_id":"2","filename":"账单-12月.pdf","size":254000,"content_type":"application/pdf"},{"provider_part_id":"3","filename":"发票.pdf","size":98000,"content_type":"application/pdf"}]""")
        fake.hub.addDrive()
        start()
        openMail()
        waitUntil { model.mail.inbox.items.isNotEmpty() }
        val mail = model.mail.inbox.items.first().id
        rule.runOnIdle {
            model.store.usePlace("o1", "/备份")
            model.store.usePlace("o1", "/账单/2026")
            model.mail.open(mail)
        }
        waitFor("账单-12月.pdf")
        press("存到网盘")
        waitFor("上次存在这里")
        rule.onAllNodesWithText("发票.pdf").onLast().performClick()
        settle()
        shot("keep-mail")
        assertTrue(rule.onAllNodesWithText("以后这个发件人的附件都存这里").fetchSemanticsNodes().isEmpty())
        submit("存 1 个文件", "已存 1 个文件")
        val sent = drive.bodies.getValue("save")
        assertEquals(listOf(FakeHub.MAIL, "$mail", "/账单/2026", "[\"2\"]"), listOf(sent.getString("service"), sent.getString("message"), sent.getString("folder"), "${sent.getJSONArray("names")}"))
    }

    // ---------- 分享 ----------

    /** 界面更新了才算交给 App；只看内容、不看界面的等待不会让它更新。 */
    private fun give(to: ShareTo, shared: Shared) {
        rule.runOnIdle { model.shared = to to shared }
        rule.waitForIdle()
    }

    @Test
    fun `分享来的文件选好位置才上传`() {
        fake.hub.addDrive()
        start()
        waitFor("个新验证码")
        give(ShareTo.DRIVE, Shared(files = listOf(picked("合同.pdf"))))
        waitFor("放在哪里")
        settle()
        assertTrue(Transfers.items.isEmpty())
        press("选一个文件夹")
        waitFor("最上层")
        press("本地硬盘")
        press("账单")
        waitFor("本地硬盘 / 账单")
        agree("放在这里")
        shot("share-drive")
        submit("传 1 个文件", "开始上传到")
        sent("合同.pdf")
        assertTrue("/本地硬盘/账单/合同.pdf" in drive.files)
        give(ShareTo.BOOKMARK, Shared("https://status.example.com/?a=1&b=2", "状态 <页面>"))
        waitFor("上次存在这里")
        submit("存书签", "开始上传到")
        waitUntil { drive.content.keys.any { it.endsWith(".html") } }
        val page = drive.content.entries.first { it.key.endsWith(".html") }
        assertEquals("/本地硬盘/账单/状态  页面.html", page.key)
        assertTrue(String(page.value).contains("href=\"https://status.example.com/?a=1&amp;b=2\""))
    }

    @Test
    fun `分享来的链接填进各个模块`() {
        fake.hub.addSites()
        fake.hub.addSubStore()
        fake.hub.addRenewlet()
        start()
        waitFor("个新验证码")
        val page = Shared("示例状态页 https://status.example.com/a", "")
        give(ShareTo.SITE, page)
        waitFor("检查并添加")
        waitFor("https://status.example.com/a")
        waitFor("示例状态页")
        shot("share-site")
        give(ShareTo.RENEW, page)
        waitFor("示例状态页")
        find("https://status.example.com/a")
        give(ShareTo.SUB, Shared("https://sub.example.com/sub?token=abc"))
        waitFor("https://sub.example.com/sub?token=abc")
        waitFor("新增订阅")
        give(ShareTo.MAIL, page)
        waitUntil { model.mail.draft.body == page.text }
        assertEquals("示例状态页", model.mail.draft.subject)
        settle()
        shot("share-mail")
        // 没写完的不会被盖掉。
        give(ShareTo.MAIL, Shared("另一段文字"))
        waitUntil { model.mail.draft.body == "${page.text}\n\n另一段文字" }
        assertNull(model.panel.given)
        assertTrue(fake.requests.none { it.startsWith("POST /api/hub/services/w1") })
    }

    @Test
    fun `锁着时先解锁`() {
        fake.hub.addSites()
        start()
        waitFor("个新验证码")
        rule.runOnIdle { model.locked = true }
        give(ShareTo.SITE, Shared("https://status.example.com"))
        settle()
        assertTrue(model.shared != null && model.panel.service == null)
        rule.runOnIdle { model.locked = false }
        waitFor("检查并添加")
    }

    @Test
    fun `分享面板只列添加了的模块`() {
        val picked = mutableListOf<ShareTo>()
        var shared by mutableStateOf(Shared("https://status.example.com"))
        var kinds by mutableStateOf(setOf("sites", "renewlet", "clawemail", "openlist"))
        rule.setContent { ClawTheme(look == "dark") { ShareSheet(shared, true, kinds, {}) { picked += it } } }
        waitFor("想拿它做什么")
        waitFor("网页链接")
        assertTrue(rule.onAllNodesWithText("加进 Sub-Store").fetchSemanticsNodes().isEmpty())
        shot("share")
        rule.onAllNodesWithText("加进网址监测").onLast().performClick()
        assertEquals(listOf(ShareTo.SITE), picked)
        shared = Shared("一段文字")
        waitFor("写成邮件")
        kinds = emptySet()
        waitFor("没有能用上的模块")
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun themes() = listOf("light", "dark")
    }
}
