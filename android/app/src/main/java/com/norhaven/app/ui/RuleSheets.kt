package com.norhaven.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.norhaven.app.AppModel
import com.norhaven.app.RuleModel
import com.norhaven.app.data.AlertKind
import com.norhaven.app.data.MenuButton
import com.norhaven.app.data.MenuPage
import com.norhaven.app.data.RuleChoices
import com.norhaven.app.data.RulePart
import com.norhaven.app.data.RuleStep
import com.norhaven.app.data.RuleTarget
import com.norhaven.app.data.spaced
import kotlinx.coroutines.launch

/** 正在填规则的哪一段。 */
enum class PartPlace(val title: String) { WHEN("如果"), ALSO("并且"), THEN("就") }

private val LASTS = listOf(0 to "马上", 300 to "5 分钟", 600 to "10 分钟", 1800 to "30 分钟").map { "${it.first}" to it.second }
private val NAMES = mapOf(
    RulePart.NODE to "节点", RulePart.CONTAINER to "容器", RulePart.SITE to "网址", RulePart.CERT to "证书", RulePart.RENEW to "续费", RulePart.TIME to "每天几点",
    RulePart.HOURS to "时间段", RulePart.RESET to "流量重置",
)
private val HINTS = mapOf(
    RulePart.NODE to "离线，或流量、硬盘用到多少", RulePart.CONTAINER to "停了、出了问题或有新镜像", RulePart.SITE to "打不开", RulePart.CERT to "还剩几天到期", RulePart.RENEW to "还剩几天到期",
    RulePart.TIME to "到时间就做", RulePart.HOURS to "只在这段时间里", RulePart.RESET to "离重置还有几天以上",
)

/** 可以选的种类；没有对应模块的不列出来。 */
private fun kindsOf(place: PartPlace, choices: RuleChoices, trigger: RulePart?): List<String> {
    fun has(type: String) = choices.of(type).isNotEmpty()
    return when (place) {
        PartPlace.WHEN -> listOf(RulePart.NODE, RulePart.CONTAINER, RulePart.SITE, RulePart.CERT, RulePart.RENEW).filter(::has) + RulePart.TIME
        PartPlace.ALSO -> listOf(RulePart.HOURS) + listOfNotNull(RulePart.RESET.takeIf { trigger?.type == RulePart.NODE }) + listOf(RulePart.NODE, RulePart.CONTAINER, RulePart.SITE).filter(::has)
        PartPlace.THEN -> listOf(RulePart.NOTIFY) + listOf(RulePart.CONTAINER, RulePart.CERT, RulePart.SCRIPT).filter(::has)
    }
}

private fun thenName(type: String) = when (type) {
    RulePart.NOTIFY -> "通知我" to "可以响铃，也可以静音"
    RulePart.CONTAINER -> "操作容器" to "重启、启动或更新"
    RulePart.CERT -> "续期证书" to "由反向代理重新申请"
    else -> "运行脚本" to "按脚本菜单里的一个按钮"
}

/** 选一个条件或一件要做的事：先选种类，再选是哪一个。 */
@Composable
internal fun PartSheet(model: AppModel, place: PartPlace, part: RulePart?, trigger: RulePart?, onDismiss: () -> Unit, onRemove: (() -> Unit)?, onDone: (RulePart) -> Unit) = FormSheet(place.title, onDismiss) {
    val rules = model.rules
    val work = rememberCoroutineScope()
    var value by remember { mutableStateOf(part) }
    val choices = rules.choices
    if (choices == null) {
        rules.choicesError?.let { EmptyState("读取失败", it, "重试") { work.launch { rules.loadChoices() } } } ?: Loading()
        return@FormSheet
    }
    val now = value
    if (now == null) {
        Card(radius = 16.dp) {
            kindsOf(place, choices, trigger).forEachIndexed { index, type ->
                if (index > 0) Divider(60.dp)
                val (icon, hue) = partIcon(type)
                val (name, hint) = if (place == PartPlace.THEN) thenName(type) else NAMES.getValue(type) to HINTS.getValue(type)
                CardRow(name, hint, { IconTile(icon, hue, 34.dp) }, onClick = { value = fresh(place, type, trigger) }) { Glyph(Glyph.Forward, 16.dp, tint = palette.faint) }
            }
        }
        if (choices.failed.isNotEmpty()) Label("${choices.failed.joinToString("、")}没有连上，里面的选不了。", Type.facts, Modifier.padding(horizontal = 6.dp), palette.warning, lines = 3)
        return@FormSheet
    }
    Form { PartForm(model, place, now, trigger, choices) { value = it } }
    AppButton("确定", Modifier.fillMaxWidth(), ButtonKind.SOLID, enabled = !now.open) { onDone(now) }
    if (part == null || place == PartPlace.WHEN) AppButton("换一种", Modifier.fillMaxWidth(), ButtonKind.PLAIN) { value = null }
    else if (onRemove != null) AppButton("去掉", Modifier.fillMaxWidth(), ButtonKind.DANGER, onClick = onRemove)
}

/** 刚选好种类时的内容；一种只有一个可选时也不替用户选。 */
private fun fresh(place: PartPlace, type: String, trigger: RulePart?): RulePart = when (type) {
    RulePart.TIME, RulePart.HOURS, RulePart.RESET, RulePart.NOTIFY -> RulePart(type, days = 3)
    // 触发的是同一种时，默认就处理触发的那个。
    RulePart.CONTAINER, RulePart.CERT -> RulePart(type, service = if (place == PartPlace.THEN && trigger?.type == type) trigger.service else "", action = if (trigger?.state == "update") "update" else if (trigger?.state == "stopped" && trigger.type == type) "start" else "restart", open = place != PartPlace.THEN || trigger?.type != type)
    else -> RulePart(type, open = true)
}

@Composable
private fun PartForm(model: AppModel, place: PartPlace, part: RulePart, trigger: RulePart?, choices: RuleChoices, onChange: (RulePart) -> Unit) {
    val all = choices.of(part.type)
    val lasting = place == PartPlace.WHEN
    when (part.type) {
        RulePart.TIME -> Choose("每天", HALF_HOURS, part.at) { onChange(part.copy(at = it)) }
        RulePart.HOURS -> {
            Choose("从", HALF_HOURS.filter { it.first != part.to }, part.from) { onChange(part.copy(from = it)) }
            Choose("到", HALF_HOURS.filter { it.first != part.from }, part.to) { onChange(part.copy(to = it)) }
        }
        RulePart.RESET -> FieldGroup("离流量重置还有") { Segments(listOf(1, 3, 7, 14).map { "$it" to "$it 天以上" }, "${part.days}") { onChange(part.copy(days = it.toInt())) } }
        RulePart.NOTIFY -> FieldGroup("怎样提醒") { Segments(listOf("ring" to "响铃", "silent" to "静音"), part.level) { onChange(part.copy(level = it)) } }
        RulePart.NODE -> {
            Target("哪个节点", all, part, null, onChange)
            val kind = AlertKind.of(part.metric) ?: AlertKind.OFFLINE
            FieldGroup("什么情况") { Segments(listOf(AlertKind.OFFLINE to "离线", AlertKind.TRAFFIC to "流量", AlertKind.DISK to "硬盘", AlertKind.RAM to "内存", AlertKind.CPU to "CPU").map { it.first.metric to it.second }, part.metric) { onChange(part.copy(metric = it)) } }
            if (kind != AlertKind.OFFLINE) FieldGroup("到多少") { Segments(listOf(80, 85, 90, 95).map { "$it" to "$it%" }, "${part.limit}") { onChange(part.copy(limit = it.toInt())) } }
            if (lasting && kind != AlertKind.TRAFFIC && kind != AlertKind.DISK) Last(part, onChange)
        }
        RulePart.CONTAINER -> if (place == PartPlace.THEN) {
            val need = if (part.action == "update") "update" else "restart"
            FieldGroup("做什么") { Segments(RuleModel.ACTIONS, part.action) { onChange(part.copy(action = it)) } }
            Target("哪个容器", all.filter { need in it.allow }, part, "触发的那个".takeIf { trigger?.type == RulePart.CONTAINER }, onChange)
            if (all.none { need in it.allow }) Label("安装时没有允许这个操作，要用的话请重新生成安装命令。", Type.facts, color = palette.warning, lines = 3)
        } else {
            Target("哪个容器", all, part, "任何容器".takeIf { lasting }, onChange)
            FieldGroup("什么情况") { Segments(listOf("stopped" to "停了", "trouble" to "出了问题", "update" to "有新镜像"), part.state) { onChange(part.copy(state = it, seconds = if (it == "update") 0 else part.seconds)) } }
            if (lasting && part.state != "update") Last(part, onChange)
        }
        RulePart.SITE -> {
            Target("哪个网址", all, part, "任何网址".takeIf { lasting }, onChange)
            if (lasting) Last(part, onChange)
        }
        RulePart.CERT -> {
            Target("哪张证书", all, part, if (place == PartPlace.THEN) "触发的那个".takeIf { trigger?.type == RulePart.CERT } else "全部证书", onChange)
            if (place != PartPlace.THEN) Days(part, onChange)
        }
        RulePart.RENEW -> {
            Target("哪个项目", all, part, "全部项目", onChange)
            Days(part, onChange)
        }
        RulePart.SCRIPT -> {
            Target("哪个脚本", all, part, null) { onChange(it.copy(steps = emptyList(), open = true)) }
            if (part.id.isNotEmpty()) MenuPicker(model, part, onChange)
        }
    }
}

@Composable
private fun Last(part: RulePart, onChange: (RulePart) -> Unit) = FieldGroup("持续多久") { Segments(LASTS, "${part.seconds}") { onChange(part.copy(seconds = it.toInt())) } }

@Composable
private fun Days(part: RulePart, onChange: (RulePart) -> Unit) = FieldGroup("还剩几天") { Segments(listOf(3, 7, 14, 30).map { "$it" to "$it 天" }, "${part.days}") { onChange(part.copy(days = it.toInt())) } }

/** 选是哪一个；[any] 不为空时可以选全部或触发的那个，接了几个同类模块时每个模块一项。 */
@Composable
private fun Target(title: String, targets: List<RuleTarget>, part: RulePart, any: String?, onChange: (RulePart) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val services = targets.map { it.service to it.serviceName }.distinct()
    val whole = if (any == null) emptyList() else if (any == "触发的那个" || services.size < 2) listOf(Choice("${services.firstOrNull()?.first.orEmpty()}|", any, null)) else services.map { (id, name) -> Choice("$id|", any, name) }
    val options = whole + targets.map { Choice("${it.service}|${it.id}", it.name, listOf(it.note, it.serviceName.takeIf { services.size > 1 }.orEmpty()).filter { note -> note.isNotEmpty() }.joinToString(" · ").ifEmpty { null }) }
    val shown = if (part.open && part.id.isEmpty()) "请选择" else part.name.ifEmpty { any ?: "请选择" }
    FieldGroup(title) { PickField(shown) { open = true } }
    if (open) ChoiceSheet(title, null, options, if (part.open && part.id.isEmpty()) "" else "${part.service}|${part.id}", { open = false }) { picked ->
        open = false
        val (service, id) = (picked ?: return@ChoiceSheet).split('|', limit = 2)
        onChange(part.copy(service = service, id = id, name = targets.firstOrNull { it.service == service && it.id == id }?.name.orEmpty(), open = false))
    }
}

/** 脚本里要用户自己按的：确认和删除类。 */
private val BY_HAND = Regex("确认|确定|是的|删除|清空|卸载|重装|格式化|\\bconfirm|\\byes\\b|\\bdelete\\b|\\bremove\\b|\\bwipe\\b", RegexOption.IGNORE_CASE)

/** 打开脚本的菜单，选要按哪个按钮；只有点“进去”才会在脚本里打开下一页，选中的不会现在按。 */
@Composable
private fun MenuPicker(model: AppModel, part: RulePart, onChange: (RulePart) -> Unit) {
    var choosing by remember(part.id) { mutableStateOf(part.steps.isEmpty()) }
    var pages by remember(part.id) { mutableStateOf<List<Pair<MenuPage, List<RuleStep>>>>(emptyList()) }
    var error by remember(part.id) { mutableStateOf<String?>(null) }
    var busy by remember(part.id) { mutableStateOf<String?>(null) }
    var tries by rememberSaveable { mutableStateOf(0) }
    val work = rememberCoroutineScope()
    if (!choosing) return FieldGroup("按哪个按钮") { PickField(part.steps.joinToString(" › ") { it.label }) { choosing = true } }
    LaunchedEffect(part.id, tries) {
        error = model.action { api -> api.openMenu(part.id).page?.let { pages = listOf(it to emptyList()) } }
    }
    fun step(button: MenuButton) = RuleStep(button.text.trim(), button.data.orEmpty())
    FieldGroup("按哪个按钮") {
        val (page, path) = pages.lastOrNull() ?: return@FieldGroup error?.let { EmptyState("没有打开菜单", it, "重试") { tries++ } } ?: Loading()
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (path.isNotEmpty()) Label(path.joinToString(" › ") { it.label }, Type.facts, color = palette.text3)
            Card {
                val buttons = page.buttons.flatten().filter { it.data != null && !it.isRefresh && !it.isHome && !it.isCancel && !it.isPager }
                buttons.forEachIndexed { index, button ->
                    if (index > 0) Divider(14.dp)
                    val byHand = BY_HAND.containsMatchIn(button.text)
                    val picked = part.steps == path + step(button)
                    SettingRow(
                        button.label, note = if (byHand) "要你自己按" else null, enabled = !byHand,
                        trailing = {
                            if (!byHand && !button.isAction && !button.isRisky) AppButton("进去", compact = true, kind = ButtonKind.SUBTLE, busy = busy == button.data, description = spaced("进入", button.label)) {
                                work.launch {
                                    busy = button.data
                                    model.action { api -> api.pressMenu(part.id, page.messageId, button.data.orEmpty()).page?.let { pages = pages + (it to path + step(button)) } }?.let(model::show)
                                    busy = null
                                }
                            }
                            if (!byHand) Radio(picked)
                        },
                    ) { onChange(part.copy(steps = path + step(button), open = false)) }
                }
                if (buttons.isEmpty()) EmptyState("这一页没有按钮")
            }
            if (pages.size > 1) TextAction("返回上一页") { pages = pages.dropLast(1) }
            Label("选中的不会现在按。点“进去”会在脚本里打开下一页。", Type.facts, color = palette.text3, lines = 2)
        }
    }
}
