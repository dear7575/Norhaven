package com.norhaven.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.norhaven.app.AppModel
import com.norhaven.app.SettingsPage
import com.norhaven.app.data.AssistantHome
import com.norhaven.app.data.ChatMode
import com.norhaven.app.data.HubService
import com.norhaven.app.data.ModelForm
import com.norhaven.app.data.UsageRow
import com.norhaven.app.data.assistantModels
import com.norhaven.app.data.fullTime
import com.norhaven.app.data.parsing
import com.norhaven.app.data.readable
import com.norhaven.app.data.shortTime
import com.norhaven.app.data.testModel
import com.norhaven.app.data.tokenText
import java.io.IOException
import java.time.LocalDate
import kotlinx.coroutines.launch

private val STYLES = listOf(AssistantHome.OPENAI to "OpenAI 兼容", AssistantHome.ANTHROPIC to "Anthropic")

// ---------- 设置 ----------

/** 开关、接口、两种模式和用量。 */
@Composable
internal fun AssistantPage(model: AppModel, onBack: () -> Unit) {
    val assistant = model.assistant
    val work = rememberCoroutineScope()
    var leaving by remember { mutableStateOf(false) }
    var forgetting by remember { mutableStateOf(false) }
    var choosing by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { assistant.load() }
    fun change(action: suspend () -> String?) {
        work.launch { action()?.let(model::show) }
    }
    val connect = { model.openSettings(SettingsPage.AI_MODEL) }
    PageFrame("AI 助手", onBack) {
        val home = assistant.home
        if (home == null) {
            item { assistant.error?.let { EmptyState("读取失败", it, "重试") { change { assistant.load().let { null } } } } ?: Loading() }
            return@PageFrame
        }
        val ready = home.model.isNotEmpty()
        block(14.dp) {
            Card {
                Row(Modifier.padding(start = 14.dp), Arrangement.spacedBy(0.dp), Alignment.CenterVertically) {
                    IconTile(Glyph.Spark, Hue.PURPLE, 34.dp)
                    // 还没选模型时先去选，选好会自动打开。
                    Box(Modifier.weight(1f)) { SwitchRow("打开 AI 助手", home.on, note = "关掉后不会发送任何内容") { on -> if (on && !ready) connect() else change { assistant.set("on" to on) } } }
                }
            }
        }
        block {
            Group("接口") {
                if (!ready) SettingRow("还没有连接", Glyph.Globe, note = "填自己的接口地址和密钥", go = Go.NEXT, onClick = connect) else {
                    SettingRow("接口地址", Glyph.Globe, value = home.host, go = Go.NEXT, onClick = connect)
                    Divider()
                    SettingRow("密钥", Glyph.Key, note = "只加密存在服务器上", value = if (home.hasKey) "已设置" else "没有填", go = Go.NEXT, onClick = connect)
                }
            }
        }
        if (ready) {
            block {
                Group("聊天") {
                    SettingRow("默认模型", Glyph.Spark, value = home.model, go = Go.NEXT) { choosing = true }
                    Divider()
                    SettingRow("提示词", Glyph.Edit, value = if (home.chatPrompt.isEmpty()) "没有" else "已填写", go = Go.NEXT) { assistant.prompt(ChatMode.CHAT) }
                }
            }
            block {
                Group("Norhaven") { SettingRow("Norhaven", Glyph.Bolt, note = "修改前先问你", value = if (!home.manage) "已关闭" else if (home.act) "可以操作" else "只能查看", go = Go.NEXT) { model.openSettings(SettingsPage.NORHAVEN) } }
            }
            block {
                Group {
                    SettingRow("用量", Glyph.Chart, value = "今天 ${tokenText(home.today.toLong())}", go = Go.NEXT) { model.openSettings(SettingsPage.USAGE) }
                    Divider()
                    SettingRow("发送记录", Glyph.File, note = "Norhaven 每次发了什么", value = "${home.records} 次", go = Go.NEXT) { model.openSettings(SettingsPage.SENT) }
                }
            }
        }
        if (assistant.heads?.isNotEmpty() == true || ready) block {
            Group {
                if (assistant.heads?.isNotEmpty() == true) SettingRow("清空全部对话", Glyph.Trash, tint = palette.danger, feel = Feel.HEAVY) { forgetting = true }
                if (assistant.heads?.isNotEmpty() == true && ready) Divider()
                if (ready) SettingRow("断开接口", Glyph.Leave, tint = palette.danger, feel = Feel.HEAVY) { leaving = true }
            }
        }
    }
    if (choosing) ModelPicker(assistant, assistant.home?.model.orEmpty(), "没有列出来的，点“接口地址”进去手动填。", { choosing = false }) { assistant.useAlways(ChatMode.CHAT, it) }
    if (forgetting) ConfirmDialog("清空全部对话？", "两个模式的对话都会删掉。它们只存在这台手机里，删了不能恢复。", "清空", { forgetting = false }) {
        assistant.forgetAll()
        null
    }
    if (leaving) ConfirmDialog("断开接口？", "会删除服务器上的接口地址和密钥，并关闭 AI 助手。对话还留在手机里。", "断开", { leaving = false }) { assistant.disconnect() }
}

/** Norhaven 模式：用哪个模型、能不能操作，以及哪些直接做、哪些先问。 */
@Composable
internal fun NorhavenPage(model: AppModel, onBack: () -> Unit) {
    val assistant = model.assistant
    val work = rememberCoroutineScope()
    var choosing by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { assistant.load() }
    fun change(vararg changes: Pair<String, Any>) {
        work.launch { assistant.set(*changes)?.let(model::show) }
    }
    PageFrame("Norhaven", onBack) {
        val home = assistant.home ?: return@PageFrame item { Loading() }
        val name = home.modelOf(ChatMode.NORHAVEN)
        block(14.dp) {
            Group(note = "关掉后，AI 助手里只有聊天。") { SwitchRow("使用 Norhaven 模式", home.manage, Glyph.Bolt) { change("manage" to it) } }
        }
        if (!home.manage) return@PageFrame
        block {
            Card {
                val unable = home.tools[name] == false
                SettingRow("默认模型", Glyph.Spark, note = if (unable) "它不会用工具，请换一个" else null, noteColor = palette.warning, value = name, go = Go.NEXT) { choosing = true }
                Divider()
                SwitchRow("可以操作", home.act, Glyph.Finger, note = "关掉后只能查看") { change("act" to it) }
                Divider()
                SettingRow("提示词", Glyph.Edit, value = if (home.managePrompt.isEmpty()) "默认" else "改过", go = Go.NEXT) { assistant.prompt(ChatMode.NORHAVEN) }
            }
        }
        val kinds = model.hub.services.orEmpty().filter { it.enabled }.map { it.kind }.toSet()
        block {
            val seen = listOf("komari" to "节点", "docker" to "容器", HubService.MAIL to "邮件", "mailpit" to "邮件", "npm" to "站点和证书", "substore" to "订阅", "renewlet" to "续费", "openlist" to "网盘", "sites" to "网址").filter { it.first in kinds }.map { it.second }.distinct()
            Options("直接做", null, { SettingRow("查看", note = (listOf("通知") + seen).joinToString("、")) }, { SettingRow("标为已读") })
        }
        if (home.act) block {
            Options("先问你", null, { SettingRow("修改和执行", note = "重启、更新、续期、改设置") }, { SettingRow("发出去的", note = "邮件先给你看全文") }, { SettingRow("删除", note = "单独列出来，和别的一起时默认不勾") })
        }
        block { Options("不能做", null, { SettingRow("查看密码和密钥", note = "登录信息只在服务器里") }, { SettingRow("登录或添加服务", note = "要自己在 App 里做") }) }
        block { Group(note = "验证码和 IP 会发给模型，密码、密钥和 Token 会先遮住。") { SettingRow("操作记录", Glyph.History, note = "它做过的修改", go = Go.NEXT) { model.openSettings(SettingsPage.AI_ACTIONS) } } }
    }
    if (choosing) ModelPicker(assistant, assistant.home?.modelOf(ChatMode.NORHAVEN).orEmpty(), "要会用工具的模型，选了会先试一下。", { choosing = false }) { assistant.useAlways(ChatMode.NORHAVEN, it) }
}

/** 查看和修改一个模式的提示词。 */
@Composable
internal fun PromptPage(model: AppModel, onBack: () -> Unit) {
    val assistant = model.assistant
    val home = assistant.home ?: return PageFrame("提示词", onBack) {}
    val mode = remember { assistant.prompting }
    val norhaven = mode == ChatMode.NORHAVEN
    val saved = if (norhaven) home.managePrompt.ifEmpty { home.defaultPrompt } else home.chatPrompt
    var text by rememberSaveable { mutableStateOf(saved) }
    var leaving by remember { mutableStateOf(false) }
    val changed = text.trim() != saved.trim()
    BackHandler(changed) { leaving = true }
    PageFrame(if (norhaven) "Norhaven 的提示词" else "聊天的提示词", { if (changed) leaving = true else onBack() }, action = if (norhaven && text.trim() != home.defaultPrompt.trim()) ({ TextAction("默认") { text = home.defaultPrompt } }) else null) {
        block(14.dp) {
            Group(note = if (norhaven) "说话的方式和习惯写在这里。密码和密钥不会给它，修改前先问你，这两样由服务器管着，改了提示词也不会变。" else "每次聊天都会先告诉模型，例如怎么称呼你、用什么语气。不填也可以。", padding = CardPadding) {
                Field(text, { text = it.take(MAX_PROMPT) }, if (norhaven) "Norhaven 是谁、怎么说话" else "例如 回答简短一些，代码用 Python", singleLine = false, minHeight = 260.dp, style = Type.value.copy(lineHeight = 22.sp))
            }
        }
        block(16.dp) { SubmitButton("保存", enabled = changed, onDone = onBack) { assistant.set((if (norhaven) "managePrompt" else "chatPrompt") to text.trim()) } }
    }
    if (leaving) ConfirmDialog("不保存就离开？", "刚才改的内容会丢掉。", "离开", { leaving = false }) {
        onBack()
        null
    }
}

// ---------- 用量 ----------

private val TURNS = listOf(3, 5, 10, 20, 50).map { "$it" to "$it 轮" }
private val REMINDS = listOf(10_000, 30_000, 50_000, 100_000, 200_000).map { "$it" to "${tokenText(it.toLong())} token" }
private val BUDGETS = listOf("0" to "不限") + listOf(50_000, 100_000, 200_000, 500_000, 1_000_000, 5_000_000).map { "$it" to "${tokenText(it.toLong())} token" }
private val USED_FOR = listOf(Triple("chat", "聊天", Glyph.Spark), Triple("norhaven", "Norhaven", Glyph.Bolt), Triple("mail", "邮件总结", Glyph.Mail), Triple("test", "测试模型", Glyph.Tune))

/** 用了多少：每天的柱状图、哪个模型用得最多、用在哪里，和几项省着用的设置。 */
@Composable
internal fun UsagePage(model: AppModel, onBack: () -> Unit) {
    val assistant = model.assistant
    val work = rememberCoroutineScope()
    var days by rememberSaveable { mutableStateOf(7) }
    val load = rememberLoad { assistant.usage(31) }
    PageFrame("用量", onBack) {
        loaded(load) { usage ->
            val month = usage.rows.filter { it.day.withDayOfMonth(1) == usage.today.withDayOfMonth(1) }
            block(14.dp) {
                Card {
                    fun figure(count: Long, label: String) = tokenText(count).let { Figure(it.substringBefore(' '), label, it.substringAfter(' ', "")) }
                    Figures(figure(usage.rows.filter { it.day == usage.today }.sumOf { it.tokens }, "今天"), figure(month.sumOf { it.tokens }, "本月"), Figure("${month.filter { it.kind == "chat" || it.kind == "norhaven" }.sumOf { it.times }}", "本月提问"))
                }
            }
            if (usage.rows.isNotEmpty()) {
                val shown = usage.rows.filter { it.day > usage.today.minusDays(days.toLong()) }
                block(12.dp) { Segments(listOf("7" to "最近 7 天", "30" to "最近 30 天"), "$days") { days = it.toInt() } }
                block(12.dp) { Card(padding = CardPadding) { TokenBars(List(days) { usage.today.minusDays((days - 1 - it).toLong()) }.map { day -> day to shown.filter { it.day == day }.sumOf { it.tokens } }) } }
                block { ByModel(shown) }
                block {
                    Group("用在哪里") {
                        USED_FOR.map { it to shown.filter { row -> row.kind == it.first }.sumOf { row -> row.tokens } }.filter { it.second > 0 || it.first.first != "test" }.forEachIndexed { index, (use, count) ->
                            if (index > 0) Divider()
                            SettingRow(use.second, use.third, value = tokenText(count))
                        }
                    }
                }
            }
        }
        val home = assistant.home ?: return@PageFrame
        fun change(name: String, value: String) {
            work.launch { assistant.set(name to value.toInt())?.let(model::show) }
        }
        fun with(list: List<Pair<String, String>>, now: Int, text: String) = (list + ("$now" to text)).distinctBy { it.first }
        block {
            Group("省着用", "再往前的自动压缩成摘要。到了每天的上限会停下，问你要不要继续。\n数字由模型接口提供，接口没有给时按字数估算。") {
                ChooseRow("带上前面几轮", with(TURNS, home.turns, "${home.turns} 轮"), "${home.turns}") { change("turns", it) }
                Divider(14.dp)
                ChooseRow("对话长了提醒我", with(REMINDS, home.remind, "${tokenText(home.remind.toLong())} token"), "${home.remind}") { change("remind", it) }
                Divider(14.dp)
                ChooseRow("每天最多用", with(BUDGETS, home.budget, "${tokenText(home.budget.toLong())} token"), "${home.budget}") { change("budget", it) }
            }
        }
    }
}

/** 每天用了多少，点一根看那天的数字。 */
@Composable
private fun TokenBars(days: List<Pair<LocalDate, Long>>) {
    var picked by remember(days.size) { mutableStateOf(days.lastIndex) }
    val top = days.maxOf { it.second }.coerceAtLeast(1)
    val (day, count) = days[picked.coerceIn(days.indices)]
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Label("${tokenText(count)} token", Type.row.digits, Modifier.alignByBaseline())
            Label(if (picked == days.lastIndex) "今天" else "${day.monthValue} 月 ${day.dayOfMonth} 日", Type.facts.digits, Modifier.alignByBaseline(), palette.text3)
        }
        Row(Modifier.fillMaxWidth().height(110.dp), Arrangement.spacedBy(if (days.size > 10) 2.dp else 8.dp), Alignment.Bottom) {
            days.forEachIndexed { index, (day, tokens) ->
                val share = (tokens.toFloat() / top).coerceIn(0f, 1f)
                Box(Modifier.weight(1f).fillMaxHeight().tap(feel = Feel.TICK, shade = false) { picked = index }.semantics { contentDescription = "${day.monthValue} 月 ${day.dayOfMonth} 日，${tokenText(tokens)} token" }, Alignment.BottomCenter) {
                    Box(
                        Modifier.widthIn(max = 26.dp).fillMaxWidth().then(if (tokens == 0L) Modifier.height(2.dp) else Modifier.fillMaxHeight(share.coerceAtLeast(0.03f)))
                            .clip(RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp)).background(if (tokens == 0L) palette.track else palette.switchOn.copy(alpha = if (index == picked) 1f else 0.45f)),
                    )
                }
            }
        }
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
            listOf(days.first(), days.last()).forEachIndexed { index, (day, _) -> Label(if (index == 1) "今天" else "${day.monthValue}/${day.dayOfMonth}", Type.facts.digits, color = palette.text3) }
        }
    }
}

/** 各个模型用了多少，用得最多的在最上面。 */
@Composable
private fun ByModel(rows: List<UsageRow>) {
    val all = rows.sumOf { it.tokens }
    val models = rows.groupBy { it.model }.map { (name, list) -> name to list.sumOf { it.tokens } }.filter { it.second > 0 }.sortedByDescending { it.second }
    if (models.isEmpty()) return
    var whole by rememberSaveable { mutableStateOf(false) }
    Group("用了哪些模型") {
        val most = models.first().second.toDouble()
        (if (whole) models else models.take(5)).forEachIndexed { index, (name, count) ->
            if (index > 0) Divider(14.dp)
            Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.padding(horizontal = 14.dp, vertical = 11.dp), Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                    Label(name, Type.row, Modifier.weight(1f))
                    Label(tokenText(count), Type.value.digits, color = palette.text)
                    Box(Modifier.width(38.dp), Alignment.CenterEnd) { Label(percent(count.toDouble() / all), Type.value.digits, color = palette.text3) }
                }
                ProgressBar(count / most, 7.dp)
            }
        }
        if (!whole && models.size > 5) {
            Divider(14.dp)
            SettingRow("还有 ${models.size - 5} 个") { whole = true }
        }
    }
}

// ---------- 操作记录 ----------

/** AI 助手做过的修改。 */
@Composable
internal fun AiActionsPage(model: AppModel, onBack: () -> Unit) {
    val load = rememberLoad { model.assistant.actions() }
    PageFrame("操作记录", onBack) {
        loaded(load) { actions ->
            if (actions.isEmpty()) item { EmptyState("还没有记录", "你确认后由它做的修改，都会记在这里。") }
            else block(14.dp) {
                Group(note = "保留 90 天。只记录做了什么，不记录填写的内容。") {
                    actions.forEachIndexed { index, (module, action) ->
                        if (index > 0) Divider(14.dp)
                        SettingRow(action.action, note = listOf(listOf(module, action.target).filter { it.isNotEmpty() }.joinToString("，"), action.error).filter { it.isNotEmpty() }.joinToString("\n").ifEmpty { null }, value = shortTime(action.at), trailing = { if (action.error.isNotEmpty()) Label("失败", Type.value, color = palette.danger) })
                    }
                }
            }
        }
    }
}

// ---------- 连接模型 ----------

/** 填接口和密钥，获取列表后选一个，也可以手动填写。 */
@Composable
internal fun AiModelPage(model: AppModel, onBack: () -> Unit) {
    val home = model.assistant.home ?: AssistantHome()
    var style by rememberSaveable { mutableStateOf(home.style) }
    var url by rememberSaveable { mutableStateOf(home.url) }
    // 密钥不放进系统会保存的状态里。有的很长，不截断；复制时夹带的空格和换行去掉。
    var key by remember { mutableStateOf("") }
    var picked by rememberSaveable { mutableStateOf(home.model) }
    var found by remember { mutableStateOf<List<String>?>(null) }
    var failed by rememberSaveable { mutableStateOf<String?>(null) }
    var choosing by remember { mutableStateOf(false) }
    var naming by rememberSaveable { mutableStateOf(false) }
    val same = url.trim().trimEnd('/') == home.url
    val kept = home.hasKey && same
    val form = ModelForm(style, url, key.trim().ifEmpty { if (kept) null else "" }, picked)
    PageFrame("连接接口", onBack) {
        if (!home.encryption) block(14.dp) { Label("请先在服务器上设置 CREDENTIAL_ENCRYPTION_KEY，再填写密钥。", Type.facts, Modifier.padding(horizontal = 6.dp), palette.danger, lines = 3) }
        block(14.dp) {
            Form("密钥只加密存在服务器上，手机不保存。") {
                Segments(STYLES, style) { style = it }
                FieldGroup("接口地址") {
                    Field(url, { text ->
                        url = text.take(500)
                        if ("anthropic" in url) style = AssistantHome.ANTHROPIC
                    }, "例如 https://api.example.com/v1", keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri))
                }
                FieldGroup("密钥") { SecretField(key, { text -> key = text.filterNot(Char::isWhitespace) }, if (kept) "已设置，不改就留空" else "接口给的 API Key") }
            }
        }
        block(16.dp) {
            SubmitButton("获取模型", enabled = url.isNotBlank() && home.encryption) {
                val api = model.api() ?: return@SubmitButton "请先登录"
                try {
                    found = parsing { api.assistantModels(form) }
                    failed = null
                    choosing = true
                } catch (error: IOException) {
                    found = null
                    failed = error.readable()
                }
                null
            }
        }
        block {
            Group("模型") {
                val list = found
                SettingRow(
                    picked.ifEmpty { if (failed != null) "没有获取到列表" else "还没有选" }, Glyph.Spark,
                    note = failed ?: if (picked.isNotEmpty()) null else "先获取，再从列表里选", noteColor = if (failed != null) palette.danger else null,
                    go = if (list != null) Go.NEXT else null, onClick = if (list != null) ({ choosing = true }) else null,
                )
                Divider()
                Row(Modifier.fillMaxWidth().tap { naming = true }.padding(horizontal = 14.dp, vertical = 12.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                    Box(Modifier.width(24.dp), Alignment.Center) { Glyph(Glyph.Plus, 18.dp, tint = palette.control) }
                    Label("手动填写名称", Type.row, color = palette.control)
                }
            }
        }
        if (picked.isNotEmpty() && url.isNotBlank()) block(16.dp) { UseModel(model, form, onBack) }
    }
    if (choosing) ModelSheet(model, form, found.orEmpty(), { picked = it }, { choosing = false }) {
        choosing = false
        onBack()
    }
    if (naming) FormSheet("模型名称", { naming = false }) { busy ->
        var name by remember { mutableStateOf(picked) }
        Field(name, { name = it.take(200) }, "和接口文档里写的一样")
        SubmitButton("确定", enabled = name.isNotBlank(), busy = busy, onDone = { naming = false }) {
            picked = name.trim()
            null
        }
    }
}

/** 测试和使用选好的模型；测试只问一句话，不带自己的内容。 */
@Composable
private fun UseModel(model: AppModel, form: ModelForm, onDone: () -> Unit) {
    val work = rememberCoroutineScope()
    var testing by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    // 换了模型或接口，上次的结果就不算了。
    var result by remember(form) { mutableStateOf<Pair<Boolean, String>?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        result?.let { (good, text) -> Label(text, Type.facts.digits, Modifier.padding(horizontal = 6.dp), if (good) palette.good else palette.danger, lines = 5) }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            AppButton("测试一下", Modifier.weight(1f), ButtonKind.PLAIN, busy = testing, enabled = form.model.isNotEmpty() && !saving) {
                val api = model.api() ?: return@AppButton
                work.launch {
                    testing = true
                    result = try {
                        val tried = parsing { api.testModel(form) }
                        true to "可以用，%.1f 秒答完。".format(tried.seconds) + if (tried.tools) "两个模式都能用。" else "它不会用工具，只能聊天。"
                    } catch (error: IOException) {
                        false to error.readable()
                    }
                    testing = false
                }
            }
            AppButton("就用这个", Modifier.weight(1f), ButtonKind.SOLID, busy = saving, enabled = form.model.isNotEmpty() && !testing) {
                work.launch {
                    saving = true
                    val error = model.assistant.use(form)
                    saving = false
                    if (error == null) onDone() else result = false to error
                }
            }
        }
    }
}

@Composable
private fun ModelSheet(model: AppModel, form: ModelForm, names: List<String>, onPick: (String) -> Unit, onDismiss: () -> Unit, onDone: () -> Unit) = Sheet("选择模型", onDismiss) {
    var word by rememberSaveable { mutableStateOf("") }
    val shown = names.filter { it.contains(word.trim(), true) }
    Column(Modifier.imePadding(), Arrangement.spacedBy(10.dp)) {
        if (names.size > 8) Field(word, { word = it }, "搜索 ${names.size} 个模型", minHeight = 42.dp, leading = Glyph.Search, clearable = true)
        if (shown.isEmpty()) EmptyState(if (names.isEmpty()) "列表是空的" else "没有找到", "可以关掉这里，手动填写名称。") else Card(radius = 16.dp) {
            LazyColumn(Modifier.heightIn(max = 340.dp), rememberLazyListState((names.indexOf(form.model) - 2).coerceAtLeast(0))) {
                itemsIndexed(shown, key = { _, it -> it }) { index, name ->
                    if (index > 0) Divider(14.dp)
                    ChoiceRow(name, null, null, name == form.model) { onPick(name) }
                }
            }
        }
        UseModel(model, form, onDone)
    }
}

// ---------- 发送记录 ----------

/** 最近 30 天每次发出去的内容。 */
@Composable
internal fun SentPage(model: AppModel, onBack: () -> Unit) {
    val assistant = model.assistant
    var clearing by remember { mutableStateOf(false) }
    var version by remember { mutableStateOf(0) }
    val load = rememberLoad(version) { assistant.records() }
    PageFrame("发送记录", onBack, action = { if (load.data?.isNotEmpty() == true) RoundButton(Glyph.Trash, "清空") { clearing = true } }) {
        loaded(load) { records ->
            if (records.isEmpty()) {
                item { EmptyState("还没有发送过", "Norhaven 每次发了什么，都会记在这里，保留 30 天。聊天的不记。") }
                return@loaded
            }
            block(14.dp) {
                Group(note = "Norhaven 每次发了什么，保存在你自己的服务器上，保留 30 天。聊天的不记。") {
                    records.forEachIndexed { index, one ->
                        if (index > 0) Divider(14.dp)
                        CardRow(one.title, "${shortTime(one.at)}，${one.size} 字，发到 ${one.host}", onClick = { assistant.openRecord = one.id }) {
                            if (one.error.isNotEmpty()) Label("失败", Type.value, color = palette.danger)
                        }
                    }
                }
            }
        }
    }
    assistant.openRecord?.let { id -> RecordSheet(model, id) { assistant.openRecord = null } }
    if (clearing) ConfirmDialog("清空发送记录？", "清空后不能恢复。", "清空", { clearing = false }) { assistant.clearRecords().also { if (it == null) version++ } }
}

@Composable
private fun RecordSheet(model: AppModel, id: Long, onDismiss: () -> Unit) = Sheet("发了什么", onDismiss) {
    val load = rememberLoad(id) { model.assistant.record(id) ?: throw com.norhaven.app.data.ApiException(0, "请先登录") }
    LazyColumn(Modifier.heightIn(max = 620.dp)) {
        loaded(load) { record ->
            item {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Label("${fullTime(record.at)}，${record.model}", Type.facts.digits, Modifier.padding(horizontal = 6.dp), palette.text3, lines = 2)
                    LongText("发出去的全部内容", record.sent, Glyph.Up)
                    LongText(if (record.error.isEmpty()) "回答" else "没有回答", record.error.ifEmpty { record.answer }, Glyph.Spark)
                }
            }
        }
    }
}

@Composable
private fun LongText(title: String, text: String, icon: ImageVector) = Card(radius = 16.dp, padding = androidx.compose.foundation.layout.PaddingValues(14.dp)) {
    Row(Modifier.padding(bottom = 8.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
        Glyph(icon, 15.dp, tint = palette.text3)
        Label(title, Type.section, color = palette.text3)
    }
    // 很长时分成几段，一段太长会卡。
    SelectionContainer { Column { text.chunked(4000).forEach { Text(it, color = palette.text2, style = Type.facts) } } }
}

// ---------- 总结邮件 ----------

/** 长邮件上面的“总结”；打开了 AI 助手才有。 */
@Composable
internal fun SummaryCard(model: AppModel, id: Long, subject: String, text: String) {
    val assistant = model.assistant
    val done = assistant.summaries[id]
    if (!assistant.on || text.length < LONG_MAIL && done == null) return
    val work = rememberCoroutineScope()
    var busy by remember(id) { mutableStateOf(false) }
    var error by remember(id) { mutableStateOf<String?>(null) }
    Card(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp), 18.dp) {
        if (done != null) Column(Modifier.padding(14.dp), Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Glyph(Glyph.Spark, 15.dp, tint = palette.text3)
                Label("总结", Type.section, color = palette.text3)
            }
            Markdown(done, { model.copy(it, "已复制") })
        } else SettingRow(if (busy) "正在总结" else "总结这封邮件", Glyph.Spark, note = error, noteColor = palette.danger, trailing = { if (busy) CircularProgressIndicator(Modifier.size(15.dp), palette.text3, 2.dp) }) {
            if (!busy) work.launch {
                busy = true
                error = assistant.summarize(id, subject, text)
                busy = false
            }
        }
    }
}

private const val LONG_MAIL = 400
private const val MAX_PROMPT = 20_000
