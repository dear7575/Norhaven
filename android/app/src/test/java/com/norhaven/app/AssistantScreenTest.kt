package com.norhaven.app

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import com.norhaven.app.data.AssistantReply
import com.norhaven.app.data.AssistantTurn
import com.norhaven.app.data.ChatMode
import com.norhaven.app.data.PlanStep
import com.norhaven.app.data.RulePart
import com.norhaven.app.data.Store
import com.norhaven.app.data.Talk
import com.norhaven.app.data.Talks
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** AI 助手：连接接口、两种模式的对话、发文件、确认后执行、用量和各种设置。 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
class AssistantScreenTest(theme: String) : ScreenCase(theme) {
    private val assistant get() = fake.hub.assistant

    private fun count(text: String) = rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().size

    private fun absent(text: String) = assertTrue("不该有“$text”", count(text) == 0)

    private fun last(text: String) {
        waitFor(text)
        rule.onAllNodesWithText(text).onLast().performScrollToIfNeeded().performClick()
        settle()
    }

    private fun icon(name: String) {
        waitUntil { rule.onAllNodesWithContentDescription(name).fetchSemanticsNodes().isNotEmpty() }
        rule.onAllNodesWithContentDescription(name).onLast().performScrollToIfNeeded().performClick()
        settle()
    }

    private fun answered() = waitUntil { model.assistant.talk.run { turns.isNotEmpty() && !busy } }.also { settle() }

    private fun ask(text: String) {
        type("问点什么", text)
        rule.waitForIdle()
        icon("发送")
    }

    private fun chat(mode: ChatMode = ChatMode.CHAT) {
        assistant.connect()
        openPage(SettingsPage.CHAT, "想聊什么？")
        waitUntil { model.assistant.heads != null }
        if (mode == ChatMode.NORHAVEN) last("Norhaven").also { waitFor("要我做什么？") }
    }

    /** 存在手机里的对话。 */
    private fun kept() = Talks(app, Store(app)).let { talks -> runBlocking { talks.heads().map { talks.read(it.id)!! } } }

    private fun picture(name: String): Uri = Uri.parse("content://photos.example/$name").also { uri ->
        val image = Bitmap.createBitmap(3000, 1500, Bitmap.Config.ARGB_8888).also { Canvas(it).drawColor(0xFF26405F.toInt()) }
        val bytes = ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { bytes.inputStream() }
    }

    private fun document(name: String, size: Int = 3_000): Uri = Uri.parse("content://files.example/$name").also { uri -> shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { ByteArray(size) { 65 }.inputStream() } }

    // ---------- 连接 ----------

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
        waitFor("可以用，1.2 秒答完。两个模式都能用。")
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
        assertTrue("分享面板马上能用", Store(app).assistant)
        shot("ai-settings")
    }

    @Test
    fun `取不到列表时手动填，不改密钥就不传`() {
        assistant.connect()
        assistant.broken = "这个接口不提供模型列表"
        openPage(SettingsPage.AI_MODEL, "连接接口")
        last("获取模型")
        waitFor("这个接口不提供模型列表")
        last("手动填写名称")
        type("和接口文档里写的一样", "x-")
        last("确定")
        last("测试一下")
        waitFor("这个接口不提供模型列表")
        last("就用这个")
        waitFor("已保存")
        assertTrue(assistant.model.contains("x-"))
        assertFalse("没有改密钥时不传", fake.bodies.getValue("PUT /api/assistant/model").has("key"))
    }

    // ---------- 聊天 ----------

    @Test
    fun `聊天，断开了接着收，接着问带上前面的`() {
        assistant.chunk = 3
        chat()
        shot("ai-chat-empty")
        ask("这个报错是什么意思？怎么修？")
        answered()
        waitFor("数据库写不进去")
        waitFor("这次 6 千 token")
        shot("ai-chat")
        assertEquals("断开几次也不漏不重复", FakeAssistant.CODE, model.assistant.talk.turns.single().reply!!.answer)
        icon("复制代码")
        assertEquals("df -h\ndocker system df", clipboard())
        assertEquals("chat", assistant.asked[0].getString("mode"))
        assistant.chunk = Int.MAX_VALUE
        ask("哪几项比上个月贵了")
        answered()
        waitFor("流量在 12 月 18 日超出了套餐。")
        shot("ai-chat-table")
        val history = assistant.asked[1].getJSONArray("history")
        assertEquals("这个报错是什么意思？怎么修？", history.getJSONObject(0).getString("question"))
        assertEquals(FakeAssistant.CODE, history.getJSONObject(0).getString("answer"))
        val saved = kept().single()
        assertEquals("名称是第一个问题", "这个报错是什么意思？怎么修？", saved.title)
        assertEquals(2, saved.turns.size)
        assertTrue("存的是加密过的", File(app.noBackupFilesDir, "talks").listFiles()!!.none { "报错" in it.readText() })
    }

    @Test
    fun `停下、重试、修改和重新回答`() {
        assistant.endless = true
        chat()
        ask("写一篇长的")
        waitFor("一二三四五")
        shot("ai-chat-writing")
        icon("停下")
        answered()
        waitFor("已停下")
        assertTrue(model.assistant.talk.turns.single().reply!!.stopped)
        assistant.broken = "模型接口没有响应"
        ask("在吗")
        waitFor("模型接口没有响应")
        settle()
        shot("ai-chat-error")
        assistant.broken = null
        last("重试")
        answered()
        waitFor("收到：在吗")
        assertEquals(2, model.assistant.talk.turns.size)
        icon("重新回答")
        answered()
        assertEquals("重新回答不会多一轮", 2, model.assistant.talk.turns.size)
        last("在吗")
        last("修改")
        waitFor("修改后重新问，后面的会去掉")
        assertEquals("在吗", model.assistant.words)
        icon("不改了")
        assertEquals("", model.assistant.words)
        rule.runOnIdle { model.assistant.edit(0) }
        rule.runOnIdle { model.assistant.words = "改过的问题" }
        icon("发送")
        answered()
        waitFor("收到：改过的问题")
        assertEquals("后面的都去掉", 1, model.assistant.talk.turns.size)
        assertEquals("改过的问题", kept().single().title)
    }

    @Test
    fun `发图片、文件和网盘里的`() {
        fake.hub.addDrive()
        chat()
        icon("添加图片和文件")
        waitFor("网盘")
        shot("ai-add")
        rule.runOnIdle { model.assistant.attach(listOf(picture("截图.png"), document("12 月账单.pdf"), document("太大.zip", 21 * 1024 * 1024))) }
        waitUntil { model.assistant.drafts.size == 3 && model.assistant.drafts.none { it.file == null && it.error == null } }
        icon("关闭")
        settle()
        shot("ai-chat-files")
        assertEquals("图片缩小成 JPG，PDF 照原样", listOf("截图.jpg", "12 月账单.pdf"), model.assistant.drafts.mapNotNull { it.file?.name })
        val (shot, bill) = model.assistant.drafts.mapNotNull { it.file?.id }
        assertTrue(assistant.files.getValue(shot).second < 200_000)
        assertEquals(3_000, assistant.files.getValue(bill).second)
        assertEquals("一个文件最大 20 MB", model.assistant.drafts.last().error)
        assertFalse("有没传上去的不能发", model.assistant.ready)
        icon("去掉 太大.zip")
        ask("帮我看看")
        answered()
        val both = """["$shot","$bill"]"""
        assertEquals(both, assistant.asked[0].getJSONArray("files").toString())
        shot("ai-chat-sent-files")
        ask("第二页呢")
        answered()
        assertEquals("紧接着的一问还带着", both, assistant.asked[1].getJSONArray("history").getJSONObject(0).getJSONArray("files").toString())
        icon("添加图片和文件")
        last("网盘")
        waitFor("从网盘选")
        last("本地硬盘")
        last("备份")
        shot("ai-drive")
        last("说明.md")
        waitUntil { model.assistant.drafts.singleOrNull()?.file?.name == "说明.md" }
        assertEquals("o1 /本地硬盘/备份/说明.md", fake.bodies.getValue("POST /api/assistant/files/drive").run { "${getString("service")} ${getString("path")}" })
        ask("谢谢")
        answered()
        val old = assistant.asked[2].getJSONArray("history").getJSONObject(0)
        assertEquals("再往后只带名称", """[] ["截图.jpg","12 月账单.pdf"]""", "${old.getJSONArray("files")} ${old.getJSONArray("names")}")
    }

    @Test
    fun `对话列表：分组、查找、打开、删除和新开`() {
        val talks = Talks(app, Store(app))
        fun talk(id: String, mode: ChatMode, title: String, days: Long, answer: String) = Talk(id, mode, title, Instant.now().minusSeconds(days * 86_400), listOf(AssistantTurn(title, AssistantReply(answer, model = "m", input = 5_800, output = 200))))
        val all = listOf(talk("a", ChatMode.CHAT, "数据库容器一直重启", 0, "磁盘满了"), talk("b", ChatMode.CHAT, "写一个备份脚本", 3, "用 rsync 就行"), talk("c", ChatMode.CHAT, "路由器怎么设置", 30, "先登录后台"), talk("d", ChatMode.NORHAVEN, "昨晚有什么通知", 1, "一共 14 条"))
        runBlocking { all.forEachIndexed { index, one -> talks.save(one, all.take(index + 1).map { it.head }) } }
        chat()
        icon("对话列表")
        waitFor("最近 7 天")
        waitFor("更早")
        absent("昨晚有什么通知")
        shot("ai-drawer")
        type("搜索", "rsync")
        waitUntil { count("路由器怎么设置") == 0 }
        last("写一个备份脚本")
        waitFor("用 rsync 就行")
        assertEquals("b", model.assistant.talk.id)
        icon("对话列表")
        waitUntil { count("路由器怎么设置") > 0 }
        rule.onAllNodesWithText("路由器怎么设置").onLast().performTouchInput { swipeLeft(right, left - 400f) }
        waitUntil { model.undo != null }
        gone("路由器怎么设置")
        rule.runOnIdle { model.finishUndo() }
        waitUntil { model.assistant.heads?.size == 3 }
        settle()
        assertFalse("c" in kept().map { it.id })
        rule.runOnIdle { runBlocking { model.assistant.openTalk(all[3].head) } }
        settle()
        waitFor("一共 14 条")
        assertEquals(ChatMode.NORHAVEN, model.assistant.mode)
        rule.onNodeWithContentDescription("关闭对话列表").performSemanticsAction(SemanticsActions.OnClick)
        settle()
        icon("新对话")
        waitFor("要我做什么？")
        rule.runOnIdle { model.leaveSettings() }
        rule.runOnIdle { model.assistant.enter() }
        settle()
        assertEquals("每次打开先到聊天", ChatMode.CHAT, model.assistant.mode)
        assertEquals("隔了几天，开新的", 0, model.assistant.talk.turns.size)
    }

    @Test
    fun `退出过 App 也能接着收，服务器没有了就说明`() {
        val talks = Talks(app, Store(app))
        assistant.start(listOf(org.json.JSONObject().put("type", "text").put("text", "前半句，"), org.json.JSONObject("""{"type":"done","answer":"前半句，后半句。","model":"m","input":10,"output":5}""")))
        val half = Talk("a", ChatMode.CHAT, "没收完的", Instant.now(), listOf(AssistantTurn("没收完的", run = "run1")))
        val lost = Talk("b", ChatMode.CHAT, "找不到的", Instant.now(), listOf(AssistantTurn("找不到的", run = "run9")))
        runBlocking {
            talks.save(half, listOf(half.head))
            talks.save(lost, listOf(lost.head, half.head))
        }
        chat()
        rule.runOnIdle { runBlocking { model.assistant.openTalk(half.head) } }
        waitFor("前半句，后半句。")
        rule.runOnIdle { runBlocking { model.assistant.openTalk(lost.head) } }
        waitFor("没有收到完整的回答，请重新问")
        last("重试")
        answered()
        waitFor("收到：找不到的")
    }

    @Test
    fun `4_5 的对话挪过来，退出登录全部删掉`() {
        Store(app).chat = """[{"question":"哪台最闲？","reply":{"answer":"香港 01"}}]"""
        chat()
        waitUntil { model.assistant.heads?.size == 1 }
        val old = kept().single()
        assertEquals(ChatMode.NORHAVEN, old.mode)
        assertEquals("香港 01", old.turns.single().reply!!.answer)
        assertNull(Store(app).chat)
        rule.runOnIdle { model.assistant.clear() }
        waitUntil { !File(app.noBackupFilesDir, "talks").exists() }
        assertTrue(kept().isEmpty())
    }

    // ---------- 省 token ----------

    @Test
    fun `到了上限先问，长了可以压缩`() {
        assistant.full = true
        assistant.remind = 5
        chat()
        ask("在吗")
        waitFor("今天用到上限了")
        shot("ai-limit")
        last("继续")
        answered()
        waitFor("收到：在吗")
        assertTrue(assistant.asked.last().getBoolean("over"))
        ask("还在吗")
        answered()
        assertTrue("今天不再问", assistant.asked.last().getBoolean("over"))
        waitFor("这次对话有点长了")
        shot("ai-long")
        last("压缩前面的")
        waitFor("前面的已压缩")
        settle()
        shot("ai-folded")
        ask("好的")
        answered()
        val sent = assistant.asked.last()
        assertEquals("用户在整理服务器，已经清理过旧镜像。", sent.getString("summary"))
        assertEquals("压缩过的不再带", 0, sent.getJSONArray("history").length())
        assertEquals(2, kept().single().folded)
    }

    @Test
    fun `换模型只换这次对话`() {
        chat()
        last("model-a-mini")
        waitFor("换个模型")
        settle()
        shot("ai-pick")
        last("model-b-pro")
        ask("在吗")
        answered()
        assertEquals("model-b-pro", assistant.asked.last().getString("model"))
        assertEquals("默认的没有变", "model-a-mini", assistant.model)
        icon("新对话")
        ask("在吗")
        answered()
        assertEquals("", assistant.asked.last().getString("model"))
        // Norhaven 模式要会用工具的。
        rule.runOnIdle { model.assistant.switch(ChatMode.NORHAVEN) }
        last("model-a-mini")
        last("model-c-chat")
        waitFor("这个模型不会用工具，只能聊天，请换一个")
        assertEquals("model-a-mini", model.assistant.model)
    }

    // ---------- Norhaven ----------

    @Test
    fun `Norhaven：看图，打开提到的节点`() {
        fake.hub.addRenewlet()
        chat(ChatMode.NORHAVEN)
        waitFor("下个月要续费哪些")
        absent("更新有新版本的容器")
        shot("ai-norhaven-empty")
        ask("哪台最闲？")
        answered()
        waitFor("没有连上：NPM")
        waitFor("这次 3.4 万 token")
        settle()
        shot("ai-norhaven")
        assertEquals("norhaven", assistant.asked[0].getString("mode"))
        last("香港 VPS 到期前提醒我")
        waitUntil { model.settings == SettingsPage.RULE }
        assertEquals(RulePart.RENEW, model.rules.draft?.`when`?.type)
        assertEquals("vps", model.rules.draft?.`when`?.id)
        assertTrue("只是填好，没有保存", fake.hub.rules.items.isEmpty())
        rule.runOnIdle { model.openSettings(SettingsPage.CHAT) }
        settle()
        last("香港 01")
        waitUntil { model.hub.openNode?.name == "香港 01" }
        assertNull(model.settings)
    }

    @Test
    fun `现成的话点了直接问`() {
        fake.hub.addNpm()
        chat(ChatMode.NORHAVEN)
        waitFor("加一个反向代理")
        absent("：")
        shot("ai-samples")
        last("加一个反向代理")
        answered()
        assertEquals("加一个反向代理", assistant.asked.single().getString("text"))
        assertEquals("", model.assistant.words)
    }

    @Test
    fun `几件事挑着做，删除默认不勾，失败就停`() {
        assistant.failing = "s2"
        chat(ChatMode.NORHAVEN)
        ask("东京 02 不续了，帮我收拾一下")
        answered()
        waitFor("执行 2 步")
        shot("ai-plan")
        assertTrue("没有确认就不执行", assistant.confirmed.isEmpty())
        icon("选择删除节点")
        waitFor("执行 3 步")
        last("执行 3 步")
        answered()
        waitFor("后面 1 件没有做")
        assertEquals(listOf(listOf("s1", "s2", "s3")), assistant.confirmed)
        shot("ai-plan-failed")
        val plan = kept().single().turns.single().reply!!.plan!!
        assertEquals(listOf(PlanStep.DONE, PlanStep.FAILED, PlanStep.WAITING), plan.steps.map { it.state })
        absent("执行 3 步")
        ask("那后来呢")
        answered()
        assertEquals("已完成：停止容器 files；失败：停用站点 files.example.com（连不上反向代理）；没有做：删除节点 东京 02", assistant.asked.last().getJSONArray("history").getJSONObject(0).getString("note"))
    }

    @Test
    fun `直接做的打勾，一件事写全，邮件先看全文`() {
        chat(ChatMode.NORHAVEN)
        ask("其余的标成已读，东京 02 今天别再提醒")
        answered()
        waitFor("已标为已读 12 条通知")
        waitFor("今天 24:00")
        shot("ai-plan-one")
        last("不用")
        waitFor("没有做")
        assertTrue(assistant.confirmed.isEmpty())
        ask("回复最新那封邮件")
        answered()
        waitFor("维护时间收到，周二凌晨可以。")
        shot("ai-plan-mail")
        last("发送")
        answered()
        assertEquals(listOf(listOf("s1")), assistant.confirmed)
        assertEquals(PlanStep.DONE, model.assistant.talk.turns.last().reply!!.plan!!.state)
    }

    // ---------- 设置 ----------

    @Test
    fun `Norhaven 的设置和提示词`() {
        assistant.connect()
        openPage(SettingsPage.ASSISTANT, "默认模型")
        last("Norhaven")
        waitFor("使用 Norhaven 模式")
        shot("ai-manage")
        last("可以操作")
        assertFalse(assistant.act)
        absent("修改和执行")
        last("默认模型")
        last("model-b-pro")
        waitUntil { assistant.manageModel == "model-b-pro" }
        settle()
        last("提示词")
        waitFor("你是 Norhaven AI 助手")
        shot("ai-prompt")
        type("Norhaven 是谁、怎么说话", "多说一点。")
        last("保存")
        waitUntil { "多说一点。" in assistant.managePrompt }
        settle()
        last("提示词")
        last("默认")
        last("保存")
        waitUntil { assistant.managePrompt.isEmpty() }
        settle()
        last("使用 Norhaven 模式")
        assertFalse(assistant.manage)
        rule.runOnIdle { model.assistant.enter() }
        waitFor("想聊什么？")
        assertEquals("只剩聊天，没有切换", 0, rule.onAllNodesWithText("Norhaven").fetchSemanticsNodes().count { it.boundsInRoot.top < 120 })
    }

    @Test
    fun `用量看得出哪个模型用得最多`() {
        assistant.connect()
        openPage(SettingsPage.USAGE, "用了哪些模型")
        shot("ai-usage")
        last("最近 30 天")
        shot("ai-usage-month")
        find("邮件总结")
        press("带上前面几轮")
        last("5 轮")
        assertEquals(5, assistant.turns)
        press("每天最多用")
        last("20 万 token")
        assertEquals(200_000, assistant.budget)
        find("数字由模型接口提供")
        shot("ai-usage-end")
    }

    @Test
    fun `聊天的提示词、操作记录、清空和断开`() {
        assistant.connect()
        openPage(SettingsPage.ASSISTANT, "默认模型")
        last("提示词")
        type("例如 回答简短一些，代码用 Python", "回答简短一些")
        rule.runOnIdle { (rule.activity as androidx.activity.ComponentActivity).onBackPressedDispatcher.onBackPressed() }
        waitFor("不保存就离开？")
        last("取消")
        last("保存")
        waitUntil { assistant.chatPrompt == "回答简短一些" }
        settle()
        rule.runOnIdle { model.openSettings(SettingsPage.AI_ACTIONS) }
        waitFor("停止容器")
        shot("ai-actions")
        back()
        press("断开接口")
        shot("ai-leave")
        last("断开")
        waitFor("已断开")
        assertFalse(assistant.on)
        assertFalse(assistant.hasKey)
        rule.runOnIdle { model.openSettings(SettingsPage.CHAT) }
        waitFor("去打开 AI 助手")
        assertTrue(rule.onAllNodesWithContentDescription("问点什么").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun `发送记录能看全文，也能清空`() {
        assistant.connect()
        assistant.record("哪台最闲？", "问题：哪台最闲？\n[节点]\nn1 东京 02 离线\nn2 香港 01 在线", FakeAssistant.LAZY)
        openPage(SettingsPage.SENT, "哪台最闲？")
        shot("ai-log")
        press("哪台最闲？")
        waitFor("n1 东京 02 离线")
        shot("ai-log-one")
        rule.runOnIdle { model.assistant.openRecord = null }
        settle()
        icon("清空")
        last("清空")
        waitFor("还没有发送过")
    }

    // ---------- 从别处用 ----------

    @Test
    fun `总结长邮件`() {
        assistant.connect()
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

    @Test
    fun `分享过来的带进新聊天`() {
        chat()
        ask("在吗")
        answered()
        rule.runOnIdle { model.shared = ShareTo.AI to Shared("看看这个", files = listOf(picture("截图.png"))) }
        waitUntil { model.assistant.drafts.singleOrNull()?.file != null }
        settle()
        assertEquals("看看这个", model.assistant.words)
        assertEquals("新开一个，不接在后面", 0, model.assistant.talk.turns.size)
        assertEquals("要自己点发送", 1, assistant.asked.size)
        shot("ai-shared")
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun themes() = listOf("light", "dark")
    }
}
