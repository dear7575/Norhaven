package com.norhaven.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.norhaven.app.AppModel
import com.norhaven.app.Spot
import com.norhaven.app.data.MonitorDetail
import com.norhaven.app.data.MonitorHome
import com.norhaven.app.data.Monitored
import com.norhaven.app.data.shareText
import com.norhaven.app.data.shortTime
import com.norhaven.app.data.spanText
import com.norhaven.app.data.spaced
import com.norhaven.app.data.text
import com.norhaven.app.data.toMonitorDetail
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

private fun spanOf(seconds: Long?) = spanText(Duration.ofSeconds(seconds ?: 0))

private fun stateText(site: Monitored) = when {
    !site.enabled -> "已暂停"
    site.down -> "打不开已 ${spanOf(site.seconds)}"
    site.state.isEmpty() -> "正在等第一次检查"
    else -> "能打开"
}

@Composable
private fun stateColor(site: Monitored) = if (!site.enabled || site.state.isEmpty()) palette.faint else if (site.down) palette.danger else palette.good

/** 每一格是一段时间打不开的比例：绿的都能打开，红的多半打不开，灰的没有检查。 */
@Composable
private fun UpBars(shares: List<Double?>, label: String, height: Dp, modifier: Modifier = Modifier) {
    val colors = palette
    // 文字用的警告色填成色块太暗。
    val amber = if (colors.dark) colors.warning else Color(0xFFE5A50A)
    val bad = shares.count { it != null && it > 0 }
    Canvas(modifier.fillMaxWidth().height(height).semantics { contentDescription = if (bad == 0) "$label 都能打开" else "$label 有 $bad 段打不开过" }) {
        val cell = size.width / shares.size
        val bar = (cell - 2.dp.toPx()).coerceAtLeast(1f)
        shares.forEachIndexed { index, share ->
            val color = if (share == null) colors.track else if (share == 0.0) colors.good else if (share < 0.5) amber else colors.danger
            drawRoundRect(color, Offset(cell * index + (cell - bar) / 2, 0f), Size(bar, size.height), CornerRadius(minOf(bar / 2, 2.dp.toPx())))
        }
    }
}

/** 总览、列表顶上的三个数字。 */
@Composable
fun MonitorFigures(home: MonitorHome, top: Dp = 14.dp) = Figures(
    Figure("${home.active.size - home.down}/${home.active.size}", "能打开", color = if (home.down > 0) palette.danger else null), Figure(shareText(home.share).removeSuffix("%"), "近 30 天", if (home.share == null) "" else "%"),
    Figure(home.average?.toString() ?: "—", "平均响应", if (home.average == null) "" else "ms"), top = top,
)

/** 总览卡片里的一行。 */
@Composable
fun MonitorLine(site: Monitored, onClick: () -> Unit) = CardRow(site.name, if (site.down) site.error else site.url.substringAfter("://"), { IconTile(Glyph.Pulse, Hue.GREEN, 34.dp, stateColor(site)) }, onClick = onClick) {
    Label(if (site.down) spanOf(site.seconds) else site.ms?.let { "$it ms" } ?: "—", Type.value.digits, color = if (site.down) palette.danger else palette.text2)
}

/** 监测的全部网址，打不开的在前。 */
@Composable
fun MonitorList(root: Root) {
    val model = root.model
    val monitor = model.panel.monitor
    RootPage(root) {
        val home = monitor.home
        if (!state(home != null, monitor.error, model.panel) || home == null) return@RootPage
        if (home.items.isEmpty()) {
            item { EmptyState("还没有网址", "由 Norhaven 服务器定时打开，打不开时提醒。", "添加网址") { model.panel.go("new") } }
            return@RootPage
        }
        if (monitor.keyword.isBlank()) item(key = "figures") {
            Headline(if (home.active.isEmpty()) "都已暂停" else if (home.down > 0) "${home.down} 个打不开" else "都能打开")
            InCard { MonitorFigures(home) }
        }
        if (monitor.shown.isEmpty()) item { EmptyState("没有找到") }
        cardItems(monitor.shown, { it.id }, 14.dp) { SiteRow(it) { model.panel.go("sites", it.id) } }
    }
}

@Composable
private fun SiteRow(site: Monitored, onClick: () -> Unit) = Column(Modifier.fillMaxWidth().tap(role = null, onClick = onClick).padding(horizontal = 14.dp, vertical = 11.dp), Arrangement.spacedBy(8.dp)) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Dot(stateColor(site))
        Label(site.name, Type.row, Modifier.weight(1f), if (site.enabled) palette.text else palette.text3)
        Label(if (site.enabled && !site.down) site.ms?.let { "$it ms" } ?: "—" else stateText(site), Type.value.digits, color = if (site.enabled && site.down) palette.danger else palette.text2)
    }
    UpBars(site.hours, "近 24 小时", 14.dp)
    Label(if (site.down) site.error else site.url.substringAfter("://"), Type.facts, color = palette.text3)
}

@Composable
fun MonitorPage(model: AppModel, spot: Spot) {
    val back = model.panel::back
    when (spot.page) {
        "new" -> SiteFormPage(model, null, back)
        "edit" -> SiteFormPage(model, model.panel.monitor.home?.items?.firstOrNull { it.id == spot.id }, back)
        "candidates" -> CandidatesPage(model, back)
        else -> SiteDetailPage(model, spot.id.orEmpty(), back)
    }
}

@Composable
private fun SiteDetailPage(model: AppModel, id: String, onBack: () -> Unit) {
    val panel = model.panel
    val work = rememberCoroutineScope()
    val load = rememberLoad(id, panel.version) { (panel.read("sites/$id") as JSONObject).toMonitorDetail() }
    var deleting by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    LaunchedEffect(id) {
        while (true) {
            delay(60_000)
            load.again()
        }
    }
    val name = load.data?.site?.name ?: panel.monitor.home?.items?.firstOrNull { it.id == id }?.name.orEmpty()
    PageFrame(name, onBack, action = if (load.data != null) ({ RoundButton(Glyph.Edit, "编辑") { panel.go("edit", id) } }) else null) {
        loaded(load) { detail ->
            val site = detail.site
            block(14.dp) { StateCard(site) }
            block(12.dp) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    AppButton("立即检查", Modifier.weight(1f), ButtonKind.SOLID, Glyph.Sync, busy = checking, enabled = site.enabled) {
                        work.launch {
                            checking = true
                            panel.send("POST", "sites/$id/check") { load.data = (it as? JSONObject)?.toMonitorDetail() ?: load.data }?.let(model::show)
                            checking = false
                        }
                    }
                    if (panel.isWeb(site.url)) rememberOpenUrl(model).let { open -> AppButton("打开网页", Modifier.weight(1f), ButtonKind.PLAIN, Glyph.Outside) { open(site.url) } }
                }
            }
            block { DaysCard(detail) }
            if (detail.speeds.any { it != null }) block { SpeedCard(detail) }
            block { BreakGroup(detail) }
            block {
                Facts(null, listOfNotNull(
                    Fact("检查间隔", "${site.every / 60} 分钟"), site.certDays?.let { Fact("证书", if (it < 0) "已过期" else "还剩 $it 天", if (it <= 14) palette.warning else null) },
                    site.keyword.ifEmpty { null }?.let { Fact("网页里要有", it) }, if (panel.isWeb(site.url)) Fact("多慢算异常", "${site.slow / 1000} 秒") else null,
                ))
            }
            block { Group { SwitchRow("监测", site.enabled, Glyph.Pulse) { on -> work.launch { panel.send("PUT", "sites/$id", JSONObject().put("enabled", on), if (on) "已恢复监测" else "已暂停")?.let(model::show) } } } }
            block(12.dp) { AppButton("删除", Modifier.fillMaxWidth(), ButtonKind.DANGER, Glyph.Trash, feel = Feel.HEAVY) { deleting = true } }
        }
    }
    if (deleting) ConfirmDialog(spaced("删除", name) + "？", "以前的检查记录也会删除，不能恢复。", "删除", { deleting = false }) { panel.send("DELETE", "sites/$id", done = spaced("已删除", name)).also { if (it == null) onBack() } }
}

@Composable
private fun StateCard(site: Monitored) = Card(padding = PaddingValues(14.dp)) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        IconTile(Glyph.Pulse, Hue.GREEN, 50.dp, stateColor(site))
        Column(Modifier.weight(1f), Arrangement.spacedBy(3.dp)) {
            Label(stateText(site), Type.row.copy(fontSize = 17.sp).digits, color = if (site.enabled && site.down) palette.danger else palette.text)
            Label(if (site.down) site.error else site.url, Type.facts, color = if (site.down) palette.text2 else palette.text3, lines = 3)
            if (site.enabled) site.ago?.let { Label("上次检查 ${shortTime(Instant.now().minusSeconds(it))}", Type.facts.digits, color = palette.text3) }
        }
        if (site.enabled && !site.down && site.ms != null) Label("${site.ms} ms", Type.row.digits)
    }
}

@Composable
private fun DaysCard(detail: MonitorDetail) = Group("近 30 天") {
    Figures(Figure(shareText(detail.site.share).removeSuffix("%"), "可用率", if (detail.site.share == null) "" else "%"), Figure("${detail.breaks.size}", "打不开", "次"), (if (detail.downSeconds > 0) spanOf(detail.downSeconds) else "0 分钟").let { Figure(it.substringBefore(' '), "累计", it.substringAfter(' ')) })
    UpBars(detail.days, "近 30 天", 26.dp, Modifier.padding(start = 14.dp, end = 14.dp))
    Row(Modifier.padding(start = 14.dp, end = 14.dp, top = 6.dp, bottom = 13.dp)) {
        Label("30 天前", Type.facts, Modifier.weight(1f), palette.text3)
        Label("今天", Type.facts, color = palette.text3)
    }
}

@Composable
private fun SpeedCard(detail: MonitorDetail) = Group("近 24 小时响应时间", padding = PaddingValues(14.dp)) {
    val known = detail.speeds.filterNotNull()
    val colors = palette
    val peak = known.max().coerceAtLeast(1)
    Label("平均 ${known.average().toInt()} ms，最慢 $peak ms", Type.facts.digits, color = colors.text2)
    HourBars(detail.speeds.map { it?.toDouble() }, "近 24 小时响应时间，平均 ${known.average().toInt()} 毫秒")
}

/** 近 24 小时，每小时一根；没有数据的只留一条底线。 */
@Composable
fun HourBars(values: List<Double?>, label: String) {
    val colors = palette
    val peak = values.filterNotNull().maxOrNull()?.takeIf { it > 0 } ?: 1.0
    Canvas(Modifier.fillMaxWidth().padding(top = 10.dp).height(64.dp).semantics { contentDescription = label }) {
        val cell = size.width / values.size
        val bar = (cell - 3.dp.toPx()).coerceAtLeast(1f)
        values.forEachIndexed { index, value ->
            val tall = if (value == null) 2.dp.toPx() else (size.height * value / peak).toFloat().coerceAtLeast(3.dp.toPx())
            drawRoundRect(if (value == null) colors.track else colors.switchOn, Offset(cell * index + (cell - bar) / 2, size.height - tall), Size(bar, tall), CornerRadius(minOf(bar / 2, 3.dp.toPx())))
        }
    }
}

@Composable
private fun BreakGroup(detail: MonitorDetail) = Group("断开记录") {
    if (detail.breaks.isEmpty()) Label("30 天内没有断开过", Type.facts, Modifier.padding(14.dp), palette.text3)
    detail.breaks.take(20).forEachIndexed { index, one ->
        if (index > 0) Divider(14.dp)
        SettingRow(one.error.ifEmpty { "打不开" }, note = shortTime(one.at), value = if (one.over) spanOf(one.seconds) else "还没恢复", valueColor = if (one.over) palette.text2 else palette.danger)
    }
}

/** 添加或修改；[old] 为空时是添加。 */
@Composable
private fun SiteFormPage(model: AppModel, old: Monitored?, onBack: () -> Unit) {
    val panel = model.panel
    val given = remember { if (old == null) panel.takeGiven() else null }
    var url by rememberSaveable { mutableStateOf(old?.url ?: given?.link.orEmpty()) }
    var name by rememberSaveable { mutableStateOf(old?.name ?: given?.name?.takeIf { it != given.host }.orEmpty()) }
    var every by rememberSaveable { mutableStateOf("${old?.every ?: 60}") }
    var keyword by rememberSaveable { mutableStateOf(old?.keyword.orEmpty()) }
    var slow by rememberSaveable { mutableStateOf("${old?.slow ?: 5000}") }
    var more by rememberSaveable { mutableStateOf(old != null && (old.keyword.isNotEmpty() || old.slow != 5000)) }
    // 检查时打不开的原因；用户可以坚持添加。
    var problem by rememberSaveable(url) { mutableStateOf<String?>(null) }
    if (old == null) LaunchedEffect(Unit) { panel.monitor.loadCandidates() }
    suspend fun save(force: Boolean): String? {
        val body = JSONObject().put("url", url.trim()).put("name", name.trim()).put("every", every.toInt()).put("keyword", keyword.trim()).put("slow", slow.toInt())
        if (old != null) return panel.send("PUT", "sites/${old.id}", body, "已保存").also { if (it == null) onBack() }
        var failed: String? = null
        var added = ""
        val error = panel.send("POST", "sites", body.put("force", force)) { reply ->
            val found = reply as JSONObject
            failed = if (found.has("id")) null else found.text("error")
            added = found.text("name").orEmpty()
        }
        if (error != null) return error
        if (failed != null) return "现在打不开：$failed".also { problem = failed }
        model.show(spaced("已添加", added))
        onBack()
        return null
    }
    PageFrame(if (old == null) "添加网址" else "编辑", onBack) {
        item {
            Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp), Arrangement.spacedBy(16.dp)) {
                FieldGroup("地址") { Field(url, { url = it.trim() }, "https://", keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri)) }
                FieldGroup("名称") { Field(name, { name = it.take(40) }, "不写时用网页的标题") }
                Label("也能填 IP:端口，只检查连不连得上。", Type.facts, color = palette.text3)
                FieldGroup("多久检查一次") { Segments(listOf("60" to "1 分钟", "300" to "5 分钟", "1800" to "30 分钟"), every) { every = it } }
                if (!more) Card { SettingRow("更多", Glyph.Tune, note = "网页里要有的字、多慢算异常", go = Go.NEXT) { more = true } } else {
                    FieldGroup("网页里要有这几个字") { Field(keyword, { keyword = it.take(100) }, "可以不填") }
                    FieldGroup("多慢算异常") { Segments(listOf("2000" to "2 秒", "5000" to "5 秒", "10000" to "10 秒"), slow) { slow = it } }
                }
                SubmitButton(if (old == null) "检查并添加" else "保存", enabled = url.isNotBlank()) { save(false) }
                if (problem != null) SubmitButton("仍然添加", ButtonKind.PLAIN) { save(true) }
                val count = panel.monitor.candidates.size
                if (old == null && count > 0) Card { SettingRow("反向代理里还有 $count 个没加", Glyph.Globe, go = Go.NEXT) { panel.go("candidates") } }
            }
        }
    }
}

/** 从反向代理里挑要监测的。 */
@Composable
private fun CandidatesPage(model: AppModel, onBack: () -> Unit) {
    val panel = model.panel
    val work = rememberCoroutineScope()
    var busy by remember { mutableStateOf("") }
    val items = panel.monitor.candidates
    suspend fun add(name: String, url: String): String? {
        busy = url
        // 打不开的也加上，正好提醒。
        return panel.send("POST", "sites", JSONObject().put("url", url).put("name", name).put("force", true)).also {
            busy = ""
            panel.monitor.loadCandidates()
        }
    }
    PageFrame("反向代理里的站点", onBack) {
        if (items.isEmpty()) {
            item { EmptyState("都已经添加了") }
            return@PageFrame
        }
        block(14.dp) {
            Group {
                items.forEachIndexed { index, (name, url) ->
                    if (index > 0) Divider(14.dp)
                    CardRow(name, "") { AppButton("添加", compact = true, busy = busy == url, enabled = busy.isEmpty(), description = spaced("添加", name)) { work.launch { (add(name, url) ?: spaced("已添加", name)).let(model::show) } } }
                }
            }
        }
        if (items.size > 1) block {
            AppButton("全部添加", Modifier.fillMaxWidth(), enabled = busy.isEmpty()) {
                work.launch {
                    val failed = items.firstNotNullOfOrNull { (name, url) -> add(name, url) }
                    model.show(failed ?: "已添加 ${items.size} 个")
                }
            }
        }
    }
}

@Composable
fun MonitorSettings(root: Root) = root.model.let { model ->
    RootPage(root) {
        block(8.dp) { ModuleHead(model, model.module) }
        serviceGroups(model, model.module)
    }
}
