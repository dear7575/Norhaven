package com.norhaven.app.ui

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.norhaven.app.AppModel
import com.norhaven.app.AssistantModel
import com.norhaven.app.ChatDraft
import com.norhaven.app.SettingsPage
import com.norhaven.app.data.AssistantChart
import com.norhaven.app.data.AssistantReply
import com.norhaven.app.data.AssistantTurn
import com.norhaven.app.data.ChatFile
import com.norhaven.app.data.ChatMode
import com.norhaven.app.data.ChatPlan
import com.norhaven.app.data.HubService
import com.norhaven.app.data.PlanStep
import com.norhaven.app.data.byteText
import com.norhaven.app.data.spaced
import com.norhaven.app.data.tokenText
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.launch

/** 顶栏下面还有一行模型名称。 */
private val MODEL_LINE = 30.dp

/** 和 AI 助手的对话：上面切换聊天和 Norhaven，左上角是对话列表，右上角开新对话。 */
@Composable
internal fun ChatPage(model: AppModel) {
    val assistant = model.assistant
    var drawer by rememberSaveable { mutableStateOf(false) }
    var choosing by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { assistant.load() }
    val home = assistant.home
    val haze = rememberHazeState()
    val top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + BAR_HEIGHT + MODEL_LINE
    var bar by remember { mutableStateOf(54.dp) }
    val density = LocalDensity.current
    CompositionLocalProvider(LocalGlass provides haze) {
        Box(Modifier.fillMaxSize().background(palette.desk)) {
            // 换一个对话时，位置重新算。
            key(assistant.talk.id) { Turns(model, top, bar) }
            Box(Modifier.fillMaxWidth()) {
                BarVeil(assistant.talk.turns.isNotEmpty(), palette.desk, fade = true)
                Column(Modifier.fillMaxWidth().statusBarsPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.fillMaxWidth().height(BAR_HEIGHT).padding(horizontal = 8.dp), Alignment.Center) {
                        RoundButton(Glyph.Menu, "对话列表", Modifier.align(Alignment.CenterStart)) { drawer = true }
                        if (home?.manage != false) ModeSwitch(assistant.mode, assistant::switch) else Label("聊天", Type.title)
                        RoundButton(Glyph.Compose, "新对话", Modifier.align(Alignment.CenterEnd), enabled = assistant.talk.turns.isNotEmpty(), onClick = assistant::renew)
                    }
                    if (home?.on == true && assistant.model.isNotEmpty()) Row(
                        Modifier.widthIn(max = 260.dp).height(MODEL_LINE).clip(CircleShape).tap(label = "换个模型") { choosing = true }.padding(horizontal = 12.dp),
                        Arrangement.spacedBy(3.dp), Alignment.CenterVertically,
                    ) {
                        Label(assistant.model, Type.facts, Modifier.weight(1f, false), palette.text3)
                        Glyph(Glyph.Down, 14.dp, tint = palette.faint)
                    }
                }
            }
            Column(Modifier.align(Alignment.BottomCenter).imePadding().aboveEdge().padding(horizontal = 16.dp).onSizeChanged { bar = with(density) { it.height.toDp() } }, Arrangement.spacedBy(8.dp)) {
                when {
                    home?.on == false -> AppButton("去打开 AI 助手", Modifier.fillMaxWidth(), ButtonKind.SOLID) { model.openSettings(SettingsPage.ASSISTANT) }
                    assistant.unable -> Card(radius = 16.dp) { SettingRow("这个模型不能用在 Norhaven", Glyph.Info, note = "它不会用工具，只能聊天", go = Go.NEXT) { choosing = true } }
                    else -> AskBar(assistant) { adding = true }
                }
            }
        }
    }
    ChatDrawer(model, drawer) { drawer = false }
    if (choosing) ModelPicker(assistant, assistant.model, "只换这次对话。没有列出来的可以在设置里手动填。", { choosing = false }) { assistant.useHere(it) }
    if (adding) AddSheet(model) { adding = false }
    assistant.limited?.let { limit ->
        ConfirmDialog("今天用到上限了", "已经用了 ${tokenText(limit.used.toLong())} token，你设的上限是 ${tokenText(limit.budget.toLong())}。继续的话，今天不再提醒。", "继续", { assistant.limited = null }) {
            assistant.goOver()
            null
        }
    }
}

/** 上面的“聊天 | Norhaven”。 */
@Composable
private fun ModeSwitch(mode: ChatMode, onPick: (ChatMode) -> Unit) = Row(Modifier.height(40.dp).clip(CircleShape).background(if (palette.dark) palette.field else palette.text.copy(alpha = 0.055f)).padding(3.dp)) {
    ChatMode.entries.forEach { one ->
        val on = one == mode
        Box(
            Modifier.height(34.dp).then(if (on) Modifier.raised(CircleShape, palette.raised) else Modifier.clip(CircleShape)).tap(feel = Feel.TICK, role = Role.RadioButton, shade = false) { onPick(one) }.semantics { selected = on }.padding(horizontal = 16.dp),
            Alignment.Center,
        ) { Label(one.label, if (on) Type.button.copy(fontWeight = FontWeight.SemiBold) else Type.button, color = if (on) palette.text else palette.text2) }
    }
}

// ---------- 问答 ----------

@Composable
private fun Turns(model: AppModel, top: Dp, bar: Dp) {
    val assistant = model.assistant
    val talk = assistant.talk
    val turns = talk.turns
    val work = rememberCoroutineScope()
    val list = remember { LazyListState((turns.size - 1).coerceAtLeast(0)) }
    var tall by remember { mutableStateOf(0.dp) }
    val density = LocalDensity.current
    val end = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding().coerceAtLeast(10.dp) + bar + 16.dp
    // 点了“到底部”以后跟着往下走，手指一拖就停。
    var follow by remember { mutableStateOf(false) }
    val dragged by list.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(dragged) { if (dragged) follow = false }
    var asked by remember { mutableStateOf(turns.size to turns.lastOrNull()?.question) }
    // 新问的问题停在最上面，回答往下长，不用追着看。
    LaunchedEffect(turns.size, turns.lastOrNull()?.question) {
        val now = turns.size to turns.lastOrNull()?.question
        if (now != asked && turns.isNotEmpty()) {
            follow = false
            list.animateScrollToItem(turns.lastIndex)
        }
        asked = now
    }
    LaunchedEffect(follow) { if (follow) snapshotFlow { assistant.talk.turns.lastOrNull()?.reply }.collect { list.scrollBy(100_000f) } }
    Box(Modifier.fillMaxSize().imePadding().onSizeChanged { tall = with(density) { it.height.toDp() } }) {
        if (turns.isEmpty()) {
            LazyColumn(Modifier.fillMaxSize().behindGlass(), contentPadding = PaddingValues(top = top, bottom = end)) { item { Hello(model) } }
            return@Box
        }
        LazyColumn(Modifier.fillMaxSize().behindGlass().background(palette.desk), list, PaddingValues(top = top, bottom = end)) {
            itemsIndexed(turns) { index, turn ->
                val last = index == turns.lastIndex
                Column(Modifier.fillMaxWidth().then(if (last) Modifier.heightIn(min = (tall - top - end).coerceAtLeast(0.dp)) else Modifier)) {
                    if (index > 0 && index == talk.folded) Folded(talk.summary)
                    TurnView(model, turn, index, last)
                    if (last) assistant.heavy?.let { Heavy(assistant, it) }
                    if (last && talk.folded == turns.size) Folded(talk.summary)
                }
            }
        }
        if (list.canScrollForward && !follow) Box(Modifier.align(Alignment.BottomCenter).padding(bottom = end - 6.dp)) {
            RoundButton(Glyph.Down, "到底部") {
                follow = true
                work.launch { list.scrollBy(100_000f) }
            }
        }
    }
}

/** 还没有问过时的开头。 */
@Composable
private fun Hello(model: AppModel) {
    val assistant = model.assistant
    val norhaven = assistant.mode == ChatMode.NORHAVEN
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = if (norhaven) 34.dp else 110.dp), Arrangement.spacedBy(10.dp), Alignment.CenterHorizontally) {
        if (!norhaven) IconTile(Glyph.Spark, Hue.PURPLE, 52.dp)
        Label(if (norhaven) "要我做什么？" else "想聊什么？", Type.hello.copy(fontSize = 21.sp, lineHeight = 28.sp), Modifier.padding(top = 6.dp))
        val note = if (!norhaven) "问题、图片和文件都可以" else if (assistant.home?.act == false) "现在只能查看，可以在设置里打开操作" else "App 里能做的都可以"
        Label(note, Type.value, Modifier.padding(bottom = 14.dp), palette.text3, lines = 2)
        if (norhaven && assistant.on) samples(model).forEach { sample ->
            Card(radius = 18.dp) {
                Row(
                    Modifier.fillMaxWidth().tap { if (sample.whole) assistant.say(sample.text) else assistant.words = sample.text }.padding(horizontal = 11.dp, vertical = 9.dp),
                    Arrangement.spacedBy(13.dp), Alignment.CenterVertically,
                ) {
                    IconTile(sample.icon, sample.hue, 34.dp)
                    Label(sample.text, Type.row)
                }
            }
        }
    }
}

/** 一句现成的话；[whole] 为假时先放进输入框，补完再发。 */
private class Sample(val text: String, val icon: ImageVector, val hue: Hue, val whole: Boolean = true)

/** 只列添加了的模块能做的。 */
private fun samples(model: AppModel): List<Sample> {
    val kinds = model.hub.services.orEmpty().filter { it.enabled && it.viewable }.map { it.kind }.toSet()
    val act = model.assistant.home?.act != false
    return listOfNotNull(
        Sample("昨晚有什么通知", Glyph.Bell, Hue.RED),
        Sample("更新有新版本的容器", Glyph.Box, Hue.TEAL).takeIf { "docker" in kinds && act },
        Sample("帮我回复最新那封邮件", Glyph.Mail, Hue.BLUE).takeIf { HubService.MAIL in kinds && act },
        Sample("下个月要续费哪些", Glyph.Calendar, Hue.PURPLE).takeIf { "renewlet" in kinds },
        Sample("哪台服务器最忙", Glyph.Server, Hue.GREEN).takeIf { "komari" in kinds },
        Sample("加一个反向代理：", Glyph.Globe, Hue.PURPLE, whole = false).takeIf { "npm" in kinds && act },
        Sample("最近哪些网址断过", Glyph.Pulse, Hue.GREEN).takeIf { "sites" in kinds },
        Sample("网盘里最近多了什么", Glyph.Folder, Hue.BLUE).takeIf { "openlist" in kinds },
    ).take(6)
}

/** 从这里往前的已经压缩成摘要，点开能看。 */
@Composable
private fun Folded(summary: String) {
    var open by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).tap { open = !open }.padding(vertical = 8.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
            Box(Modifier.weight(1f).height(0.5.dp).background(palette.line))
            Label("前面的已压缩", Type.facts, color = palette.text3)
            Box(Modifier.weight(1f).height(0.5.dp).background(palette.line))
        }
        if (open) Card(padding = PaddingValues(14.dp)) { Text(summary, color = palette.text2, style = Type.value.copy(lineHeight = 21.sp)) }
    }
}

/** 带的内容多了，提醒一下。 */
@Composable
private fun Heavy(assistant: AssistantModel, tokens: Int) = Card(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), 18.dp, PaddingValues(14.dp)) {
    Label("这次对话有点长了", Type.row)
    Label("每问一句都要带上前面约 ${tokenText(tokens.toLong())} token", Type.facts, Modifier.padding(top = 2.dp), palette.text3, lines = 2)
    Row(Modifier.padding(top = 12.dp), Arrangement.spacedBy(10.dp)) {
        AppButton("压缩前面的", Modifier.weight(1f), ButtonKind.SUBTLE, busy = assistant.compacting, onClick = assistant::compact)
        AppButton("开新对话", Modifier.weight(1f), ButtonKind.SOLID, enabled = !assistant.compacting, onClick = assistant::renew)
    }
}

@Composable
private fun TurnView(model: AppModel, turn: AssistantTurn, index: Int, last: Boolean) = Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 16.dp), Arrangement.spacedBy(12.dp)) {
    val assistant = model.assistant
    val busy = assistant.talk.busy
    Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp), Alignment.End) {
        SentFiles(assistant, turn.files)
        if (turn.question.isNotEmpty()) Question(turn.question, if (busy) null else ({ assistant.edit(index) })) { model.copy(turn.question, "已复制") }
    }
    val reply = turn.reply
    if (reply != null) ReplyView(model, reply, index, last)
    val doing = assistant.doing[assistant.talk.id]
    if (turn.error != null) Column(Modifier.padding(horizontal = 4.dp), Arrangement.spacedBy(8.dp)) {
        Label(turn.error, Type.body, color = palette.danger, lines = 8)
        if (last && !busy) AppButton("重试", compact = true, onClick = assistant::again)
    } else if (last && turn.waiting && reply?.plan?.state != PlanStep.RUNNING && (doing != null || reply == null || reply.answer.isEmpty())) Row(Modifier.padding(horizontal = 4.dp), Arrangement.spacedBy(9.dp), Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(15.dp), palette.text3, 2.dp)
        Label(doing ?: "正在想", Type.body, color = palette.text3)
    }
}

/** 自己的问题；点一下能复制，或者改了重新问。 */
@Composable
private fun Question(text: String, onEdit: (() -> Unit)?, onCopy: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    var whole by remember(text) { mutableStateOf(text.length < 600) }
    Box {
        Column(Modifier.widthIn(max = 310.dp).clip(RoundedCornerShape(18.dp, 18.dp, 4.dp, 18.dp)).background(palette.solid).tap(label = "复制或修改", role = null) { menu = true }.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Text(if (whole) text else text.take(500) + "…", color = palette.solidText, style = Type.body)
            if (!whole) Label("看全部", Type.facts, Modifier.padding(top = 6.dp).tap(shade = false) { whole = true }, palette.solidText.copy(alpha = 0.7f))
        }
        DropdownMenu(menu, { menu = false }, shape = RoundedCornerShape(14.dp), containerColor = palette.raised, border = BorderStroke(0.5.dp, palette.line)) {
            listOfNotNull(Triple("复制", Glyph.Copy, onCopy), onEdit?.let { Triple("修改", Glyph.Edit, it) }).forEach { (name, icon, action) ->
                DropdownMenuItem({ Label(name, Type.row.copy(fontSize = 14.5.sp)) }, leadingIcon = { Glyph(icon, 16.dp, tint = palette.text) }, onClick = {
                    menu = false
                    action()
                })
            }
        }
    }
}

/** 问题上面的图片和文件；点一下再带上一次。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SentFiles(assistant: AssistantModel, files: List<ChatFile>) {
    if (files.isEmpty()) return
    val pictures = files.filter { it.thumb != null }
    if (pictures.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        pictures.forEach { file -> Thumb(file.thumb, Modifier.then(if (pictures.size == 1) Modifier.widthIn(max = 200.dp).heightIn(max = 240.dp) else Modifier.size(96.dp)).clip(RoundedCornerShape(16.dp)).tap(label = "再带上一次") { assistant.attach(file) }, file.name, pictures.size > 1) }
    }
    files.filter { it.thumb == null }.forEach { file ->
        Card(Modifier.widthIn(max = 280.dp).tap(label = "再带上一次") { assistant.attach(file) }, 16.dp) { CardRow(file.name, listOfNotNull(file.name.substringAfterLast('.', "").uppercase().takeIf { it.length in 1..5 }, byteText(file.size.toDouble())).joinToString("，"), { FileTile(kindOf(file.name)) }) }
    }
}

@Composable
private fun Thumb(data: String?, modifier: Modifier, name: String, crop: Boolean = true) {
    val image = remember(data) { data?.let { runCatching { Base64.decode(it, Base64.NO_WRAP).let { bytes -> BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.asImageBitmap() }.getOrNull() } }
    if (image != null) Image(image, name, modifier, contentScale = if (crop) ContentScale.Crop else ContentScale.Fit)
    else Box(modifier.background(palette.field), Alignment.Center) { Glyph(Glyph.Picture, 20.dp, name, palette.text3) }
}

/** 一次回答：做了什么、文字、要确认的单子、图，和能打开的几项。 */
@Composable
private fun ReplyView(model: AppModel, reply: AssistantReply, index: Int, last: Boolean) {
    val assistant = model.assistant
    val busy = assistant.talk.busy
    reply.did.forEach { did ->
        Row(Modifier.padding(horizontal = 4.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            Box(Modifier.size(20.dp).clip(CircleShape).background(palette.good), Alignment.Center) { Glyph(Glyph.Check, 13.dp, tint = androidx.compose.ui.graphics.Color.White) }
            Label("已${spaced(did.title, did.target)}".trim(), Type.value, color = palette.good, lines = 2)
        }
    }
    if (reply.answer.isNotEmpty()) Markdown(reply.answer, { model.copy(it, "已复制") }, Modifier.padding(horizontal = 4.dp))
    reply.plan?.let { PlanCard(model, it, index, last && !busy) }
    reply.chart?.let { ChartCard(it) }
    if (reply.refs.isNotEmpty()) RefCard(model, reply)
    if (reply.failed.isNotEmpty()) Label("没有连上：${reply.failed.joinToString("、")}", Type.facts, Modifier.padding(horizontal = 4.dp), palette.warning, lines = 2)
    if (reply.stopped || reply.cut) Row(Modifier.padding(horizontal = 4.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
        Label(if (reply.stopped) "已停下" else "太长了，没有写完", Type.facts, color = palette.text3)
        if (last && !busy && reply.answer.isNotEmpty()) AppButton("接着写", compact = true) { assistant.say("接着写") }
    }
    // 还没写完时没有下面这一行。
    if (reply.model.isEmpty()) return
    Row(Modifier.fillMaxWidth().offset(x = (-6).dp), verticalAlignment = Alignment.CenterVertically) {
        if (reply.answer.isNotEmpty()) SmallButton(Glyph.Copy, "复制") { model.copy(reply.answer, "已复制") }
        // 已经执行过的不能重来，免得做两遍。
        if (last && !busy && (reply.plan == null || reply.plan.state in setOf(PlanStep.WAITING, PlanStep.SKIPPED))) SmallButton(Glyph.Sync, "重新回答", assistant::again)
        Spacer(Modifier.weight(1f))
        if (reply.tokens > 0) Label("这次${if (reply.guessed) "约" else ""} ${tokenText(reply.tokens.toLong())} token", Type.facts.digits, Modifier.offset(x = 2.dp), palette.text3)
    }
}

@Composable
private fun SmallButton(icon: ImageVector, name: String, onClick: () -> Unit) = Box(Modifier.size(38.dp).clip(CircleShape).tap(onClick = onClick), Alignment.Center) { Glyph(icon, 17.dp, name, palette.text3) }

/** 回答里提到的几项，点了打开。 */
@Composable
private fun RefCard(model: AppModel, reply: AssistantReply) = Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    Card(radius = 18.dp) {
        reply.refs.forEachIndexed { index, ref ->
            if (index > 0) Divider(60.dp)
            val look = SERVICES[ref.serviceKind]
            CardRow(ref.name, ref.serviceName, { IconTile(if (ref.type == AssistantModel.NOTICE) Glyph.Bell else look?.icon ?: Glyph.Info, if (ref.type == AssistantModel.NOTICE) Hue.RED else look?.hue ?: Hue.GRAY, 34.dp) }, onClick = { model.assistant.open(ref) }) { Glyph(Glyph.Forward, 16.dp, tint = palette.faint) }
        }
    }
    reply.refs.firstOrNull { it.type == AssistantModel.RENEW }?.let { ref -> AppButton(if (reply.refs.size == 1) "到期前提醒我" else "${ref.name} 到期前提醒我", compact = true) { model.assistant.remind(ref) } }
}

/** 几项的数字比较，提到的那项用蓝色。 */
@Composable
private fun ChartCard(chart: AssistantChart) = Card(padding = PaddingValues(14.dp)) {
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

// ---------- 确认后执行 ----------

/** 要用户确认的单子：一件事写全内容，几件事可以挑着做；删除和别的在一起时先不勾。 */
@Composable
private fun PlanCard(model: AppModel, plan: ChatPlan, index: Int, able: Boolean) {
    val single = plan.steps.singleOrNull()
    val mixed = plan.steps.any { it.danger } && plan.steps.any { !it.danger }
    var picked by rememberSaveable(plan.id) { mutableStateOf(plan.steps.filter { !(it.danger && mixed) }.map { it.id }) }
    var open by rememberSaveable(plan.id) { mutableStateOf<String?>(null) }
    val waiting = plan.state == PlanStep.WAITING
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Card(radius = 18.dp) {
            plan.steps.forEachIndexed { at, step ->
                if (at > 0) Divider(60.dp)
                val on = step.id in picked
                val shown = single != null || open == step.id
                Column(Modifier.then(if (single != null) Modifier else Modifier.tap(role = null, label = "看内容") { open = if (shown) null else step.id })) {
                    CardRow(step.title, listOfNotNull(step.target.ifEmpty { null }, "删了不能恢复".takeIf { step.danger && waiting }).joinToString("，").ifEmpty { step.module }, { StepTile(model, step) }) {
                        when {
                            waiting && single == null -> Box(Modifier.size(40.dp).clip(CircleShape).tap(feel = Feel.TICK, role = Role.Checkbox, enabled = able) { picked = if (on) picked - step.id else picked + step.id }.semantics { selected = on; contentDescription = "选择${step.title}" }, Alignment.Center) { Tick(on) }
                            step.state == PlanStep.RUNNING || plan.state == PlanStep.RUNNING && single != null -> CircularProgressIndicator(Modifier.size(16.dp), palette.text3, 2.dp)
                            step.state == PlanStep.DONE -> Glyph(Glyph.Check, 18.dp, "已完成", palette.good)
                            step.state == PlanStep.FAILED -> Label("失败", Type.value, color = palette.danger)
                            step.state == PlanStep.SKIPPED || plan.state != PlanStep.RUNNING && !waiting -> Label("没有做", Type.value, color = palette.text3)
                        }
                    }
                    if (step.note.isNotEmpty()) Label(step.note, Type.facts, Modifier.padding(start = 60.dp, end = 14.dp, bottom = 10.dp), if (step.state == PlanStep.FAILED) palette.danger else palette.text3, lines = 6)
                    if (shown) StepFacts(step)
                }
            }
            if (plan.result.isNotEmpty()) Label(plan.result, Type.facts, Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp), if (plan.state == PlanStep.FAILED) palette.danger else palette.text3, lines = 5)
            if (waiting && able) Row(Modifier.padding(start = 14.dp, end = 14.dp, top = 6.dp, bottom = 14.dp), Arrangement.spacedBy(10.dp)) {
                AppButton("不用", Modifier.weight(1f), ButtonKind.SUBTLE) { model.assistant.decline(index) }
                val count = picked.size
                val danger = plan.steps.any { it.danger && it.id in picked }
                AppButton(if (single == null) "执行 $count 步" else if (single.text.isNotEmpty()) "发送" else if (single.danger) "删除" else "执行", Modifier.weight(1f), if (danger) ButtonKind.DANGER else ButtonKind.SOLID, enabled = count > 0, feel = Feel.HEAVY) {
                    model.assistant.confirm(index, plan.steps.map { it.id }.filter { it in picked })
                }
            }
        }
        if (waiting && able && single == null) Label("一步一步来，哪步失败就停下告诉你。", Type.facts, Modifier.padding(horizontal = 6.dp), palette.text3)
        if (waiting && !able && !model.assistant.talk.busy) Label("没有确认，已经过去了", Type.facts, Modifier.padding(horizontal = 6.dp), palette.text3)
    }
}

@Composable
private fun StepTile(model: AppModel, step: PlanStep) {
    val look = model.hub.services.orEmpty().firstOrNull { it.name == step.module }?.look
    if (step.danger) IconTile(Glyph.Trash, Hue.RED, 34.dp) else IconTile(look?.icon ?: Glyph.Bolt, look?.hue ?: Hue.TEAL, 34.dp)
}

/** 要改的每一项，发出去的写全文。 */
@Composable
private fun StepFacts(step: PlanStep) {
    val facts = listOfNotNull(("对象" to step.target).takeIf { step.target.length > 26 }) + step.details
    if (facts.isEmpty() && step.text.isEmpty()) return
    Column(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 12.dp).clip(RoundedCornerShape(12.dp)).background(palette.field).padding(12.dp), Arrangement.spacedBy(8.dp)) {
        facts.forEach { (name, value) ->
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Label(name, Type.facts, Modifier.width(76.dp), palette.text3, lines = 2)
                Text(value, Modifier.weight(1f), palette.text, style = Type.facts)
            }
        }
        if (step.text.isNotEmpty()) Text(step.text, color = palette.text, style = Type.value.copy(lineHeight = 21.sp))
    }
}

// ---------- 输入框 ----------

@Composable
private fun AskBar(assistant: AssistantModel, onAdd: () -> Unit) {
    val busy = assistant.talk.busy
    val ready = assistant.ready
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(assistant.editing) { if (assistant.editing != null) runCatching { focus.requestFocus() } }
    BackHandler(assistant.editing != null) { assistant.stopEditing() }
    Column(Modifier.fillMaxWidth().glass(RoundedCornerShape(27.dp), 10.dp)) {
        if (assistant.editing != null) Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Label("修改后重新问，后面的会去掉", Type.facts, Modifier.weight(1f), palette.text3)
            SmallButton(Glyph.Close, "不改了", assistant::stopEditing)
        }
        if (assistant.drafts.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()).padding(start = 14.dp, end = 14.dp, top = 12.dp), Arrangement.spacedBy(8.dp)) {
            assistant.drafts.forEach { draft -> key(draft.key) { DraftTile(draft) { assistant.drop(draft) } } }
        }
        Row(Modifier.padding(6.dp), Arrangement.spacedBy(4.dp), Alignment.Bottom) {
            Box(Modifier.size(42.dp).clip(CircleShape).tap(onClick = onAdd), Alignment.Center) { Glyph(Glyph.Plus, 21.dp, "添加图片和文件", palette.text2) }
            BasicTextField(
                assistant.words, { assistant.words = it.take(MAX_WORDS) }, Modifier.weight(1f).heightIn(min = 42.dp, max = 150.dp).focusRequester(focus).semantics { contentDescription = "问点什么" },
                textStyle = Type.body.copy(color = palette.text), cursorBrush = SolidColor(palette.control),
                decorationBox = { inner ->
                    Box(Modifier.padding(vertical = 9.5.dp), Alignment.CenterStart) {
                        if (assistant.words.isEmpty()) Label("问点什么", Type.body, color = palette.faint)
                        inner()
                    }
                },
            )
            val press = rememberPress(0.92f)
            Box(press.shrink.size(42.dp).alpha(if (ready || busy) 1f else 0.4f).clip(CircleShape).background(palette.solid).tap(press, enabled = ready || busy) {
                if (busy) assistant.stop() else {
                    keyboard?.hide()
                    assistant.send()
                }
            }, Alignment.Center) {
                if (busy) Box(Modifier.size(13.dp).clip(RoundedCornerShape(3.dp)).background(palette.solidText).semantics { contentDescription = "停下" }) else Glyph(Glyph.Up, 20.dp, "发送", palette.solidText)
            }
        }
    }
}

/** 准备发出去的一个；传不上去的用红字说明，删掉才能发。 */
@Composable
private fun DraftTile(draft: ChatDraft, onDrop: () -> Unit) = Box {
    val shape = RoundedCornerShape(12.dp)
    if (draft.thumb != null || draft.kind == "image") Box(Modifier.padding(top = 5.dp, end = 5.dp).size(58.dp).clip(shape)) {
        Thumb(draft.thumb, Modifier.fillMaxSize(), draft.name)
        if (draft.file == null) Box(Modifier.fillMaxSize().background(palette.scrim).padding(3.dp), Alignment.Center) {
            if (draft.error == null) CircularProgressIndicator(Modifier.size(18.dp), androidx.compose.ui.graphics.Color.White, 2.dp) else Label(draft.error, Type.tag, color = androidx.compose.ui.graphics.Color.White, lines = 4)
        }
    } else Row(Modifier.padding(top = 5.dp, end = 5.dp).height(58.dp).widthIn(max = 220.dp).clip(shape).background(palette.field).padding(start = 9.dp, end = 14.dp), Arrangement.spacedBy(9.dp), Alignment.CenterVertically) {
        FileTile(kindOf(draft.name))
        Column(Modifier.weight(1f, false), Arrangement.spacedBy(2.dp)) {
            Label(draft.name, Type.value)
            Label(draft.error ?: draft.file?.let { byteText(it.size.toDouble()) } ?: "正在读取", Type.facts, color = if (draft.error != null) palette.danger else palette.text3, lines = 2)
        }
    }
    Box(Modifier.align(Alignment.TopEnd).size(21.dp).clip(CircleShape).background(palette.solid).tap(onClick = onDrop), Alignment.Center) { Glyph(Glyph.Close, 11.dp, "去掉 ${draft.name}", palette.solidText) }
}

private const val MAX_WORDS = 50_000
