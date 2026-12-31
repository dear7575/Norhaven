package com.norhaven.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.norhaven.app.AppModel
import com.norhaven.app.AssistantModel
import com.norhaven.app.SettingsPage
import com.norhaven.app.data.AssistantChart
import com.norhaven.app.data.AssistantHome
import com.norhaven.app.data.AssistantRef
import com.norhaven.app.data.AssistantReply
import com.norhaven.app.data.AssistantTurn
import com.norhaven.app.data.ModelForm
import com.norhaven.app.data.SentRecord
import com.norhaven.app.data.assistantModels
import com.norhaven.app.data.fullTime
import com.norhaven.app.data.parsing
import com.norhaven.app.data.readable
import com.norhaven.app.data.shortTime
import com.norhaven.app.data.spaced
import com.norhaven.app.data.testModel
import java.io.IOException
import kotlinx.coroutines.launch

/** 能勾选的内容。 */
private val SEES = listOf(
    Triple("nodes", "节点和流量", Glyph.Server), Triple("renew", "续费和花费", Glyph.Calendar), Triple("sites", "站点、网址和容器", Glyph.Globe),
    Triple("notices", "通知", Glyph.Bell), Triple(AssistantHome.MAILS, "邮件正文", Glyph.Mail),
)
private val ASK_LIMITS = listOf(20, 50, 100, 200, 500).map { "$it" to "$it 次" }
private val STYLES = listOf(AssistantHome.OPENAI to "OpenAI 兼容", AssistantHome.ANTHROPIC to "Anthropic")

// ---------- 对话 ----------

/** 和 AI 助手的对话。 */
@Composable
internal fun ChatPage(model: AppModel, onBack: () -> Unit) {
    val assistant = model.assistant
    val list = rememberLazyListState()
    val turns = assistant.turns
    val work = rememberCoroutineScope()
    LaunchedEffect(Unit) { assistant.load() }
    // 停在最新的问题上，回答长时从头看起。
    LaunchedEffect(turns.size, turns.lastOrNull()?.reply) { if (turns.isNotEmpty()) list.animateScrollToItem(turns.size - 1) }
    Box(Modifier.fillMaxSize()) {
        PageFrame("AI 助手", onBack, list = list, bottom = 110.dp, action = { RoundButton(Glyph.Gear, "AI 助手的设置") { model.openSettings(SettingsPage.ASSISTANT) } }) {
            if (turns.isEmpty()) item { Examples(assistant) }
            itemsIndexed(turns) { index, turn -> TurnView(model, turn, index == turns.lastIndex) }
        }
        if (assistant.home?.on == false) Box(Modifier.align(Alignment.BottomCenter).aboveEdge().padding(horizontal = 16.dp)) {
            AppButton("去打开 AI 助手", Modifier.fillMaxWidth(), ButtonKind.SOLID) { model.openSettings(SettingsPage.ASSISTANT) }
        } else AskBar(assistant.asking, Modifier.align(Alignment.BottomCenter)) {
            assistant.ask(it)
            work.launch { if (assistant.turns.isNotEmpty()) list.scrollToItem(assistant.turns.size - 1) }
        }
    }
}

/** 还没有问过时，给几个能直接点的问题，只列勾选了内容的。 */
@Composable
private fun Examples(assistant: AssistantModel) {
    val sees = assistant.home?.let { it.sees intersect it.available }.orEmpty()
    val ready = listOf("nodes" to "这周哪台服务器最闲？", "renew" to "下个月要付多少钱？", "sites" to "最近哪些网址断过？", "notices" to "今天有哪些要紧的通知？", AssistantHome.MAILS to "最近的邮件里有要我处理的吗？").filter { it.first in sees }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp), Arrangement.spacedBy(10.dp)) {
        Label("它只能看你勾选的内容，不能替你操作。", Type.facts, Modifier.padding(horizontal = 6.dp), palette.text3, lines = 2)
        if (assistant.on && ready.isNotEmpty()) Card {
            ready.forEachIndexed { index, (_, text) ->
                if (index > 0) Divider(14.dp)
                SettingRow(text, go = Go.NEXT) { assistant.ask(text) }
            }
        }
    }
}

@Composable
private fun TurnView(model: AppModel, turn: AssistantTurn, last: Boolean) = Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 14.dp), Arrangement.spacedBy(12.dp)) {
    Box(Modifier.align(Alignment.End).widthIn(max = 300.dp).clip(RoundedCornerShape(18.dp, 18.dp, 4.dp, 18.dp)).background(palette.solid).padding(horizontal = 14.dp, vertical = 10.dp)) {
        Text(turn.question, color = palette.solidText, style = Type.body)
    }
    val reply = turn.reply
    when {
        reply != null -> ReplyView(model, reply)
        turn.error != null -> Column(Modifier.padding(horizontal = 4.dp), Arrangement.spacedBy(8.dp)) {
            Label(turn.error, Type.body, color = palette.danger, lines = 6)
            if (last) AppButton("重试", compact = true, onClick = model.assistant::retry)
        }
        else -> Row(Modifier.padding(horizontal = 4.dp), Arrangement.spacedBy(9.dp), Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(15.dp), palette.text3, 2.dp)
            Label("正在看", Type.body, color = palette.text3)
        }
    }
}

/** 一次回答：文字、图、来自哪些模块，和能打开的几项。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReplyView(model: AppModel, reply: AssistantReply) = Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
    SelectionContainer(Modifier.padding(horizontal = 4.dp)) { Text(rich(reply.answer), color = palette.text, style = Type.body.copy(lineHeight = 25.sp)) }
    reply.chart?.let { ChartCard(it) }
    if (reply.failed.isNotEmpty()) Label("没有连上：${reply.failed.joinToString("、")}", Type.facts, Modifier.padding(horizontal = 4.dp), palette.warning, lines = 2)
    if (reply.refs.isEmpty()) return@Column
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        reply.refs.distinctBy { it.service }.forEach { ref ->
            Row(Modifier.clip(RoundedCornerShape(8.dp)).background(if (palette.dark) palette.field else palette.text.copy(alpha = 0.05f)).padding(horizontal = 9.dp, vertical = 5.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
                Glyph(SERVICES[ref.serviceKind]?.icon ?: Glyph.Info, 14.dp, tint = palette.text3)
                Label(ref.serviceName, Type.facts, color = palette.text3)
            }
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        reply.refs.forEach { ref -> AppButton(spaced("看", ref.name), compact = true) { model.assistant.open(ref) } }
        reply.refs.firstOrNull { it.type == AssistantModel.RENEW }?.let { ref: AssistantRef -> AppButton("到期前提醒我", compact = true) { model.assistant.remind(ref) } }
    }
}

/** 只认加粗和分条，其他符号照原样显示。 */
private fun rich(text: String): AnnotatedString = buildAnnotatedString {
    text.lines().forEachIndexed { index, line ->
        if (index > 0) append('\n')
        val item = Regex("^\\s*[-*•]\\s+(.*)$").find(line)
        if (item != null) append("•  ")
        (item?.groupValues?.get(1) ?: line).split("**").forEachIndexed { at, part -> if (at % 2 == 1) withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(part) } else append(part) }
    }
}

/** 几项的数字比较，提到的那项用蓝色。 */
@Composable
private fun ChartCard(chart: AssistantChart) = Card(padding = androidx.compose.foundation.layout.PaddingValues(14.dp)) {
    val top = chart.rows.maxOf { it.value }.coerceAtLeast(0.0001)
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        chart.rows.forEach { bar ->
            val value = "${bar.value.toBigDecimal().stripTrailingZeros().toPlainString()}${chart.unit}"
            Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                Label(bar.name, Type.value, Modifier.width(96.dp))
                Box(Modifier.weight(1f)) {
                    Box(Modifier.fillMaxWidth((bar.value / top).toFloat().coerceIn(0.02f, 1f)).height(9.dp).clip(RoundedCornerShape(3.dp)).background(if (bar.on) palette.switchOn else palette.switchOn.copy(alpha = 0.35f)))
                }
                Box(Modifier.width(52.dp), Alignment.CenterEnd) { Label(value, Type.value.digits, color = palette.text2) }
            }
        }
        Label(chart.title, Type.facts, color = palette.text3)
    }
}

@Composable
private fun AskBar(busy: Boolean, modifier: Modifier, onSend: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    val ready = text.isNotBlank() && !busy
    Row(
        modifier.imePadding().aboveEdge().padding(horizontal = 16.dp).fillMaxWidth().glass(RoundedCornerShape(27.dp), 10.dp).padding(start = 18.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        Arrangement.spacedBy(10.dp), Alignment.Bottom,
    ) {
        BasicTextField(
            text, { text = it.take(2000) }, Modifier.weight(1f).heightIn(min = 42.dp, max = 140.dp).semantics { contentDescription = "问点什么" },
            textStyle = Type.body.copy(color = palette.text), cursorBrush = SolidColor(palette.control),
            decorationBox = { inner ->
                Box(Modifier.padding(vertical = 9.5.dp), Alignment.CenterStart) {
                    if (text.isEmpty()) Label("问点什么", Type.body, color = palette.faint)
                    inner()
                }
            },
        )
        val press = rememberPress(0.92f)
        Box(press.shrink.size(42.dp).alpha(if (ready) 1f else 0.4f).clip(CircleShape).background(palette.solid).tap(press, enabled = ready) {
            onSend(text)
            text = ""
        }, Alignment.Center) { Glyph(Glyph.Up, 20.dp, "发送", palette.solidText) }
    }
}

// ---------- 设置 ----------

/** 开关、用哪个模型、能看到什么和发送记录。 */
@Composable
internal fun AssistantPage(model: AppModel, onBack: () -> Unit) {
    val assistant = model.assistant
    val work = rememberCoroutineScope()
    var leaving by remember { mutableStateOf(false) }
    var forgetting by remember { mutableStateOf(false) }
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
                    Box(Modifier.weight(1f)) { SwitchRow("打开 AI 助手", home.on, note = "默认关闭，关掉后不会发送任何内容") { on -> if (on && !ready) connect() else change { assistant.turn(on) } } }
                }
            }
        }
        block {
            Group("用哪个模型") {
                if (!ready) SettingRow("还没有连接", Glyph.Spark, note = "填自己的接口地址和密钥", go = Go.NEXT, onClick = connect) else {
                    SettingRow("接口地址", Glyph.Globe, value = home.host, go = Go.NEXT, onClick = connect)
                    Divider()
                    SettingRow("模型", Glyph.Spark, value = home.model, go = Go.NEXT, onClick = connect)
                    Divider()
                    SettingRow("密钥", Glyph.Key, note = "只加密存在服务器上", value = if (home.hasKey) "已设置" else "没有填", go = Go.NEXT, onClick = connect)
                }
            }
        }
        block {
            Group("它能看到什么", "没有勾的不会发出去，验证码、密码和 IP 会先去掉。每次发了什么都能在下面查到。") {
                val shown = SEES.filter { it.first in home.available }
                shown.forEachIndexed { index, (id, title, icon) ->
                    if (index > 0) Divider()
                    SwitchRow(title, id in home.sees, icon) { on -> change { assistant.see(id, on) } }
                }
            }
        }
        block {
            Group {
                SettingRow("发送记录", Glyph.File, note = "能看到每次发了什么", value = "${home.records} 次", go = Go.NEXT) { model.openSettings(SettingsPage.SENT) }
                Divider()
                ChooseRow("每天最多问", (ASK_LIMITS + ("${home.limit}" to "${home.limit} 次")).distinctBy { it.first }, "${home.limit}", Glyph.Tune) { change { assistant.limit(it.toInt()) } }
            }
        }
        if (assistant.turns.isNotEmpty() || ready) block {
            Group {
                if (assistant.turns.isNotEmpty()) SettingRow("清空对话", Glyph.Trash, tint = palette.danger, feel = Feel.HEAVY) { forgetting = true }
                if (assistant.turns.isNotEmpty() && ready) Divider()
                if (ready) SettingRow("断开模型", Glyph.Leave, tint = palette.danger, feel = Feel.HEAVY) { leaving = true }
            }
        }
    }
    if (forgetting) ConfirmDialog("清空对话？", "对话只存在这台手机里，清空后不能恢复。", "清空", { forgetting = false }) {
        assistant.forget()
        null
    }
    if (leaving) ConfirmDialog("断开模型？", "会删除服务器上的接口地址和密钥，并关闭 AI 助手。", "断开", { leaving = false }) { assistant.disconnect() }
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
    PageFrame("连接模型", onBack) {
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
                        true to "可以用，%.1f 秒答完".format(parsing { api.testModel(form) })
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
                item { EmptyState("还没有发送过", "每次提问发了什么，都会记在这里，保留 30 天。") }
                return@loaded
            }
            block(14.dp) {
                Group(note = "保存在你自己的服务器上，保留 30 天。") {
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

/** 长邮件上面的“总结”；勾选了邮件正文才有。 */
@Composable
internal fun SummaryCard(model: AppModel, id: Long, subject: String, text: String) {
    val assistant = model.assistant
    val done = assistant.summaries[id]
    if (!assistant.readsMail || text.length < LONG_MAIL && done == null) return
    val work = rememberCoroutineScope()
    var busy by remember(id) { mutableStateOf(false) }
    var error by remember(id) { mutableStateOf<String?>(null) }
    Card(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp), 18.dp) {
        if (done != null) Column(Modifier.padding(14.dp), Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Glyph(Glyph.Spark, 15.dp, tint = palette.text3)
                Label("总结", Type.section, color = palette.text3)
            }
            SelectionContainer { Text(rich(done.answer), color = palette.text, style = Type.body) }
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
