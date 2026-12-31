package com.norhaven.app.ui

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.norhaven.app.AppModel
import com.norhaven.app.RuleModel
import com.norhaven.app.data.Quiet
import com.norhaven.app.data.Rule
import com.norhaven.app.data.RulePart
import com.norhaven.app.data.RuleRun
import com.norhaven.app.data.Trial
import com.norhaven.app.data.fullTime
import com.norhaven.app.data.lastText
import com.norhaven.app.data.shortTime
import com.norhaven.app.data.spaced
import com.norhaven.app.data.tryRule
import kotlinx.coroutines.launch

/** 每半小时一个，用来选时间。 */
internal val HALF_HOURS = (0..47).map { "%02d:%02d".format(it / 2, it % 2 * 30) }.map { it to it }

private val LIMITS = listOf(1, 3, 10, 50).map { "$it" to "每天 $it 次" }
private const val RECENT = 8

/** 每种条件和要做的事用什么图标。 */
internal fun partIcon(type: String): Pair<ImageVector, Hue> = when (type) {
    RulePart.NODE -> Glyph.Server to Hue.GREEN
    RulePart.CONTAINER -> Glyph.Box to Hue.TEAL
    RulePart.SITE -> Glyph.Pulse to Hue.GREEN
    RulePart.CERT -> Glyph.Globe to Hue.PURPLE
    RulePart.RENEW -> Glyph.Pay to Hue.AMBER
    RulePart.RESET -> Glyph.Calendar to Hue.BLUE
    RulePart.TIME, RulePart.HOURS -> Glyph.History to Hue.BLUE
    RulePart.SCRIPT -> Glyph.Code to Hue.PURPLE
    else -> Glyph.Bell to Hue.BLUE
}

/** 自动处理：规则、最近的运行，和常用的几条。 */
@Composable
internal fun RulesPage(model: AppModel, onBack: () -> Unit) {
    val rules = model.rules
    val work = rememberCoroutineScope()
    var quiet by rememberSaveable { mutableStateOf(false) }
    val busy = rules.home?.runs?.any { it.busy } == true
    Repeat(busy, everyMs = if (busy) 2_000 else 15_000) { rules.load() }
    LaunchedEffect(Unit) { rules.loadChoices() }
    LaunchedEffect(rules.openRun) { rules.loadRun() }
    PageFrame("自动处理", onBack, action = { RoundButton(Glyph.Plus, "新建规则") { rules.edit(Rule()) } }) {
        val home = rules.home
        if (home == null) {
            item { rules.error?.let { EmptyState("读取失败", it, "重试") { work.launch { rules.load() } } } ?: Loading() }
            return@PageFrame
        }
        block(14.dp) {
            Group {
                home.items.forEach { rule ->
                    val note = if (rule.lost) "用到的模块已停用或移除" else if (!rule.on && rule.note.isNotEmpty()) "已停下：${rule.note}" else rule.summary
                    RuleRow(rule.name, note, Glyph.Bolt, Hue.AMBER, rule.on, if (rule.lost || (!rule.on && rule.note.isNotEmpty())) palette.warning else palette.text3, { on -> work.launch { rules.turn(rule, on) } }) { rules.edit(rule) }
                    Divider(60.dp)
                }
                RuleRow("夜里不响", "${home.quiet.from} 到 ${home.quiet.to}，只有离线才响", Glyph.Moon, Hue.PURPLE, home.quiet.on, palette.text3, { on -> work.launch { rules.quiet(home.quiet.copy(on = on)) } }) { quiet = true }
            }
        }
        if (home.runs.isNotEmpty()) block {
            Group("最近运行") {
                home.runs.take(maxOf(RECENT, home.runs.count { it.asking || it.confirming })).forEachIndexed { index, run ->
                    if (index > 0) Divider(14.dp)
                    val (text, color) = stateOf(run)
                    CardRow(run.name, "${shortTime(run.at)}，${doneText(run)}", onClick = { rules.openRun = run.id }) { Label(text, Type.value, color = color) }
                }
            }
        }
        val ready = PRESETS.mapNotNull { it(rules) }.filter { one -> home.items.none { it.name == one.second.name } }
        if (ready.isNotEmpty()) block {
            Group("常用的可以直接加") {
                ready.forEachIndexed { index, (icon, rule) ->
                    if (index > 0) Divider()
                    SettingRow(rule.name, icon, trailing = { Glyph(Glyph.Plus, 16.dp, tint = palette.faint) }) { rules.edit(rule) }
                }
            }
        }
    }
    if (quiet) rules.home?.let { QuietSheet(it.quiet, { quiet = false }) { value -> work.launch { rules.quiet(value) } } }
    rules.run?.let { RunSheet(model, it) { rules.openRun = null } }
}

/** 一条规则：点左边修改，点右边开关。 */
@Composable
private fun RuleRow(title: String, note: String, icon: ImageVector, hue: Hue, on: Boolean, noteColor: Color, onSwitch: (Boolean) -> Unit, onClick: () -> Unit) = Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically) {
    val vibrate = rememberFeel()
    val source = remember { MutableInteractionSource() }
    Row(Modifier.weight(1f).tap(role = null, onClick = onClick).padding(start = 14.dp, top = 11.dp, bottom = 11.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        IconTile(icon, hue, 34.dp)
        Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
            Label(title, Type.row)
            Label(note, Type.facts.digits, color = noteColor, lines = 2)
        }
    }
    Box(
        Modifier.fillMaxHeight().toggleable(on, source, LocalIndication.current, role = Role.Switch) {
            vibrate(if (it) Feel.ON else Feel.OFF)
            onSwitch(it)
        }.semantics { contentDescription = spaced("打开", title) }.padding(horizontal = 14.dp),
        Alignment.Center,
    ) { SquareSwitch(on, source) }
}

@Composable
private fun stateOf(run: RuleRun): Pair<String, Color> = when {
    run.asking || run.confirming -> "去看看" to palette.control
    run.busy -> "进行中" to palette.text2
    run.state == "done" -> "成功" to palette.good
    run.state == "failed" -> "失败" to palette.danger
    run.state == "gone" -> "已恢复" to palette.text3
    run.state == "expired" -> "已过期" to palette.text3
    else -> "没有执行" to palette.text3
}

/** 这次做了什么：“已启动 pg-backup”“等你确认”。 */
private fun doneText(run: RuleRun): String {
    val done = run.steps.filter { it.state == "done" && it.label != "通知我" }
    return when {
        run.asking || run.confirming -> "等你确认"
        run.state == "failed" -> run.error
        run.state == "done" && done.isNotEmpty() -> "已${done.joinToString("、") { it.label }}"
        else -> run.reason
    }
}

@Composable
private fun QuietSheet(quiet: Quiet, onDismiss: () -> Unit, onChange: (Quiet) -> Unit) = Sheet("夜里不响", onDismiss) {
    Group(note = "这段时间里只有节点离线才响，其他通知照样收进通知栏。对登录的全部手机有效。") {
        SwitchRow("打开", quiet.on) { onChange(quiet.copy(on = it)) }
        Divider(14.dp)
        ChooseRow("从", HALF_HOURS.filter { it.first != quiet.to }, quiet.from) { onChange(quiet.copy(from = it)) }
        Divider(14.dp)
        ChooseRow("到", HALF_HOURS.filter { it.first != quiet.from }, quiet.to) { onChange(quiet.copy(to = it)) }
    }
}

/** 一次运行：为什么触发、每一步怎么样；等确认的在这里执行。 */
@Composable
private fun RunSheet(model: AppModel, run: RuleRun, onDismiss: () -> Unit) = Sheet(run.name, onDismiss) {
    val rules = model.rules
    val work = rememberCoroutineScope()
    Group(note = if (run.asking) "24 小时内有效。" else if (run.confirming) "已经点到最后一步，要你在脚本里确认才会执行。" else null) {
        CardRow(run.reason, fullTime(run.at)) { if (!run.asking && !run.confirming) stateOf(run).let { (text, color) -> Label(text, Type.value, color = color) } }
        run.steps.forEach { step ->
            Divider(14.dp)
            val (text, color) = when (step.state) {
                "done" -> "完成" to palette.good
                "failed" -> "失败" to palette.danger
                "running" -> "进行中" to palette.text2
                "confirm" -> "等你确认" to palette.control
                "skipped" -> "没有做" to palette.text3
                else -> "" to palette.text3
            }
            SettingRow(step.label, note = step.note.takeIf { it.isNotEmpty() && step.state != "confirm" }, noteColor = if (step.state == "failed") palette.danger else null, value = text.ifEmpty { null }, valueColor = color)
        }
    }
    if (run.asking) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        AppButton("不用", Modifier.weight(1f), ButtonKind.PLAIN) {
            onDismiss()
            work.launch { rules.answer(run, "skip")?.let(model::show) }
        }
        Box(Modifier.weight(1f)) { SubmitButton("执行") { rules.answer(run, "go") } }
    }
    if (run.confirming) SubmitButton("去脚本里确认") {
        val script = model.hub.scripts.firstOrNull { it.id == run.script } ?: return@SubmitButton "这个脚本已停用或移除"
        rules.answer(run, "seen") ?: run {
            model.closeLayers()
            rules.openRun = null
            model.menu.open(script, run.message)
            null
        }
    }
}

// ---------- 编辑 ----------

/** 新建或修改一条规则：如果……并且……就……。 */
@Composable
internal fun RulePage(model: AppModel, onBack: () -> Unit) {
    val rules = model.rules
    val rule = rules.draft
    val work = rememberCoroutineScope()
    // 正在改哪一项：when、also-0、then-1；最后一个加一是新加的。
    var editing by rememberSaveable { mutableStateOf("") }
    var naming by rememberSaveable { mutableStateOf(false) }
    var removing by rememberSaveable { mutableStateOf(false) }
    var trial by remember { mutableStateOf<Trial?>(null) }
    LaunchedEffect(Unit) { if (rules.choices == null) rules.loadChoices() }
    fun change(next: Rule) {
        rules.draft = next
    }
    Box(Modifier.fillMaxSize()) {
        PageFrame(if (rule.id.isEmpty()) "新建规则" else "修改规则", onBack, bottom = 110.dp) {
            block(14.dp) {
                Section("如果") {
                    if (rule.`when` == null) AddRow("选一个条件") { editing = "when" } else PartRow(RuleModel.whenText(rule.`when`), rule.`when`) { editing = "when" }
                }
            }
            if (rule.`when` != null) block {
                Section("并且", "可以不填") {
                    rule.also.forEachIndexed { index, part ->
                        PartRow(RuleModel.whenText(part), part) { editing = "also-$index" }
                        Divider(60.dp)
                    }
                    AddRow(if (rule.also.isEmpty()) "加一个条件" else "再加一个条件") { editing = "also-${rule.also.size}" }
                }
            }
            if (rule.`when` != null) block {
                Section("就") {
                    rule.then.forEachIndexed { index, part ->
                        PartRow(RuleModel.thenText(part, rule.`when`), part) { editing = "then-$index" }
                        Divider(60.dp)
                    }
                    AddRow(if (rule.then.isEmpty()) "选要做什么" else "再做一件事") { editing = "then-${rule.then.size}" }
                }
            }
            if (rule.then.isNotEmpty()) block {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (!rule.onlyNotify) {
                        Label("怎么执行", Type.facts, Modifier.padding(horizontal = 6.dp), palette.text3)
                        Segments(listOf("ask" to "先问我", "auto" to "直接执行"), if (rule.auto) "auto" else "ask") { change(rule.copy(auto = it == "auto")) }
                    }
                    Group(note = if (rule.onlyNotify) null else if (rule.auto) "脚本要确认的，仍然停下来等你按。删除类操作不能自动执行。" else "触发时先发通知，你点了才执行。看着没问题了再改成直接执行。") {
                        SettingRow("名称", value = rule.name.ifEmpty { "自动起名" }, go = Go.NEXT) { naming = true }
                        Divider(14.dp)
                        ChooseRow("最多运行", LIMITS, "${rule.limit}") { change(rule.copy(limit = it.toInt())) }
                        if (!rule.onlyNotify) {
                            Divider(14.dp)
                            ChooseRow("失败时", listOf("stop" to "停下并通知", "go" to "只通知"), if (rule.stop) "stop" else "go") { change(rule.copy(stop = it == "stop")) }
                        }
                    }
                }
            }
            if (rule.id.isNotEmpty()) block { Group { SettingRow("删除规则", Glyph.Trash, tint = palette.danger, feel = Feel.HEAVY) { removing = true } } }
        }
        val action = remember { mutableStateOf(false) }
        Row(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(palette.desk).navigationBarsPadding().padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 14.dp),
            Arrangement.spacedBy(10.dp), Alignment.Bottom,
        ) {
            Box(Modifier.weight(1f)) {
                SubmitButton("试运行", ButtonKind.PLAIN, rule.ready, action) { model.action { api -> trial = api.tryRule(rule) } }
            }
            Box(Modifier.weight(1f)) { SubmitButton("保存", enabled = rule.ready, busy = action, onDone = onBack) { rules.save() } }
        }
    }
    if (editing.isNotEmpty()) {
        val index = editing.substringAfter('-', "0").toInt()
        val list = if (editing.startsWith("also")) rule.also else rule.then
        PartSheet(
            model, if (editing == "when") PartPlace.WHEN else if (editing.startsWith("also")) PartPlace.ALSO else PartPlace.THEN, if (editing == "when") rule.`when` else list.getOrNull(index), rule.`when`, { editing = "" },
            onRemove = if (editing == "when" || index >= list.size) null else ({
                change(if (editing.startsWith("also")) rule.copy(also = list.filterIndexed { at, _ -> at != index }) else rule.copy(then = list.filterIndexed { at, _ -> at != index }))
                editing = ""
            }),
        ) { part ->
            change(
                when {
                    // 触发的换了一种，“触发的那个”就要重新选。
                    editing == "when" -> rule.copy(
                        `when` = part, also = rule.also.filter { it.type != RulePart.RESET || part.type == RulePart.NODE },
                        then = rule.then.map { if (it.id.isEmpty() && it.type in listOf(RulePart.CONTAINER, RulePart.CERT) && it.type != part.type) it.copy(open = true) else it },
                    )
                    editing.startsWith("also") -> rule.copy(also = if (index < list.size) list.mapIndexed { at, one -> if (at == index) part else one } else list + part)
                    else -> rule.copy(then = if (index < list.size) list.mapIndexed { at, one -> if (at == index) part else one } else list + part)
                },
            )
            editing = ""
        }
    }
    if (naming) NameSheet("名称", rule.name, "确定", { naming = false }, "例如 备份停了就再启动") {
        change(rules.draft.copy(name = it.trim()))
        null
    }
    if (removing) ConfirmDialog(spaced("删除", rule.name) + "？", "以后不再自动处理，运行记录保留。", "删除", { removing = false }) {
        rules.delete(rule).also { if (it == null) work.launch { onBack() } }
    }
    trial?.let { TrialSheet(it) { trial = null } }
}

@Composable
private fun Section(title: String, note: String? = null, content: @Composable () -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Row(Modifier.padding(horizontal = 6.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        Label(title, Type.row.copy(fontWeight = FontWeight.SemiBold))
        if (note != null) Label(note, Type.facts, color = palette.text3)
    }
    Card { content() }
}

@Composable
private fun PartRow(text: Pair<String, String>, part: RulePart, onClick: () -> Unit) {
    val (icon, hue) = partIcon(part.type)
    CardRow(text.first, text.second, { IconTile(icon, hue, 34.dp) }, titleColor = if (part.open) palette.warning else palette.text, onClick = onClick) { Glyph(Glyph.Down, 13.dp, tint = palette.text3) }
}

@Composable
private fun AddRow(text: String, onClick: () -> Unit) = SettingRow(text, Glyph.Plus, tint = palette.control, onClick = onClick)

/** 试运行的结果，什么都没有执行。 */
@Composable
private fun TrialSheet(trial: Trial, onDismiss: () -> Unit) = Sheet("试运行", onDismiss) {
    val last = lastText(trial.seconds)
    Label(
        if (!trial.met) "现在不会触发" else if (last != null) "满足 $last 后触发" else "现在就会触发",
        Type.title, Modifier.padding(horizontal = 6.dp), if (trial.met) palette.good else palette.text,
    )
    Group {
        trial.checks.forEachIndexed { index, check ->
            if (index > 0) Divider()
            SettingRow(check.text, if (check.met == true) Glyph.Check else if (check.met == null) Glyph.Info else Glyph.Close, note = check.note, tint = null)
        }
    }
    Group("触发后会", if (trial.ask) "先发通知问你，你点了才执行。这次什么都没有做。" else "这次什么都没有做。") { Points(*trial.plan.toTypedArray()) }
}

// ---------- 常用的 ----------

/** 常用的几条；没有对应模块的不出现，要选的先空着。 */
private val PRESETS: List<(RuleModel) -> Pair<ImageVector, Rule>?> = listOf(
    preset(Glyph.Box, RulePart.CONTAINER) { service ->
        Rule(name = "有新镜像就在半夜更新", `when` = RulePart(RulePart.CONTAINER, service, state = "update"), also = listOf(RulePart(RulePart.HOURS)), then = listOf(RulePart(RulePart.CONTAINER, service, action = "update"), RulePart(RulePart.NOTIFY, level = "silent")), limit = 10)
    },
    preset(Glyph.Play, RulePart.CONTAINER) { service ->
        Rule(name = "容器停了就再启动", `when` = RulePart(RulePart.CONTAINER, service, seconds = 300, open = true), then = listOf(RulePart(RulePart.CONTAINER, service, action = "start"), RulePart(RulePart.NOTIFY)), limit = 3)
    },
    preset(Glyph.Globe, RulePart.SITE) { service ->
        Rule(name = "网址打不开就重启容器", `when` = RulePart(RulePart.SITE, service, seconds = 300, open = true), then = listOf(RulePart(RulePart.CONTAINER, open = true), RulePart(RulePart.NOTIFY)), limit = 3)
    },
    preset(Glyph.Shield, RulePart.CERT) { service ->
        Rule(name = "证书剩 7 天就续期", `when` = RulePart(RulePart.CERT, service), then = listOf(RulePart(RulePart.CERT, service)), limit = 10)
    },
    preset(Glyph.Calendar, RulePart.RENEW) { service ->
        Rule(name = "续费前 7 天提醒我取消", `when` = RulePart(RulePart.RENEW, service, open = true), then = listOf(RulePart(RulePart.NOTIFY)), limit = 10)
    },
)

private fun preset(icon: ImageVector, type: String, build: (String) -> Rule): (RuleModel) -> Pair<ImageVector, Rule>? = { rules ->
    val choices = rules.choices
    val service = choices?.of(type)?.firstOrNull()?.service
    val rule = service?.let(build)
    // 要重启容器的，得先有容器。
    if (rule == null || rule.then.any { it.type == RulePart.CONTAINER } && choices.of(RulePart.CONTAINER).isEmpty()) null else icon to rule
}
