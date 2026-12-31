package com.norhaven.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.norhaven.app.AppModel
import com.norhaven.app.Spot
import com.norhaven.app.Tab
import com.norhaven.app.data.BoxDetail
import com.norhaven.app.data.DockerHome
import com.norhaven.app.data.DockerHost
import com.norhaven.app.data.DockerTask
import com.norhaven.app.data.LogLine
import com.norhaven.app.data.byteText
import com.norhaven.app.data.installCommand
import com.norhaven.app.data.parsing
import com.norhaven.app.data.readable
import com.norhaven.app.data.shortTime
import com.norhaven.app.data.spaced
import com.norhaven.app.data.spanText
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import com.norhaven.app.data.Box as Container

private fun since(at: Instant?) = at?.let { spanText(Duration.between(it, Instant.now())) }

private fun stateText(box: Container) = when (box.state) {
    "running" -> if (box.trouble == "sick") "运行不正常" else "运行中${since(box.startedAt)?.let { " $it" }.orEmpty()}"
    "restarting" -> "反复重启"
    "created" -> "还没启动过"
    "paused" -> "已暂停"
    else -> "已停止${since(box.finishedAt)?.let { " $it" }.orEmpty()}"
}

@Composable
private fun stateColor(box: Container) = if (box.trouble.isNotEmpty()) palette.danger else if (box.running) palette.good else palette.faint

/** “处理器 1.2%”和“内存 180 MB”，停了的没有。 */
private fun usage(box: Container) = listOfNotNull(box.cpu?.let { "处理器 ${"%.1f".format(it).removeSuffix(".0")}%" }, box.memory?.let { "内存 ${byteText(it.toDouble())}" })

/** 出问题的那一行里写什么：“2 小时前退出，香港 01”。 */
fun troubleNote(box: Container): String {
    val what = if (box.trouble == "exit") since(box.finishedAt)?.let { "${it}前退出" } else null
    return listOf(what ?: box.note, box.hostName).filter { it.isNotEmpty() }.joinToString("，")
}

@Composable
fun BoxTile(box: Container?, size: androidx.compose.ui.unit.Dp = 34.dp) = IconTile(Glyph.Box, Hue.TEAL, size, box?.let { stateColor(it) }?.takeIf { it != palette.good })

/** 总览、列表顶上的三个数字。 */
@Composable
fun DockerFigures(home: DockerHome, top: androidx.compose.ui.unit.Dp = 14.dp) =
    Figures(Figure("${home.running}", "运行中"), Figure("${home.stopped}", "停了", color = if (home.broken.isNotEmpty()) palette.danger else null), Figure("${home.hosts.size}", "台机器"), top = top)

/** 出了问题的一个容器，右边直接看日志。 */
@Composable
fun BrokenRow(box: Container, onOpen: () -> Unit, onLogs: () -> Unit) =
    CardRow(box.name, troubleNote(box), { BoxTile(box) }, onClick = onOpen) { AppButton("看日志", compact = true, description = "看 ${box.name} 的日志", onClick = onLogs) }

// ---------- 底栏上的页面 ----------

/** 全部容器：先是停了的和能更新的。 */
@Composable
fun ContainersPage(root: Root) {
    val model = root.model
    val panel = model.panel
    val docker = panel.docker
    var updating by remember { mutableStateOf<Container?>(null) }
    var all by remember { mutableStateOf(false) }
    RootPage(root) {
        val home = docker.home
        if (!state(home != null, docker.error, panel) || home == null) return@RootPage
        if (home.hosts.isEmpty()) {
            item { EmptyState("还没有机器", "在装了 Docker 的机器上运行一条命令，上面的容器就会显示在这里。", "添加机器") { panel.go("new") } }
            return@RootPage
        }
        if (home.boxes.isEmpty()) {
            item { EmptyState("还没有容器", if (home.hosts.all { it.ago == null }) "在机器上运行安装命令，连上后显示在这里。" else "机器已经连上，上面没有容器。", "看看机器") { model.tab = Tab.MACHINES } }
            return@RootPage
        }
        if (docker.keyword.isBlank()) summary(model, home, { updating = it }) { all = true }
        val shown = docker.shown
        if (docker.keyword.isBlank()) item(key = "filter") { BoxFilters(model, home) }
        if (shown.isEmpty()) item(key = "none") { EmptyState("没有找到") }
        val many = home.hosts.size > 1 && docker.host.isEmpty()
        cardItems(shown, { it.key }, 14.dp) { box ->
            CardRow(box.name, (listOfNotNull(box.hostName.takeIf { many }) + if (box.running) usage(box) else listOf(stateText(box))).joinToString(" · "), onClick = { panel.go("hosts", box.key) }) {
                Dot(stateColor(box), 8.dp)
                Glyph(Glyph.Forward, 16.dp, tint = palette.faint)
            }
        }
    }
    updating?.let { UpdateSheet(model, it) { updating = null } }
    if (all) docker.home?.let { home ->
        val ready = home.updates.filter { home.host(it.host)?.canUpdate == true }
        ConfirmDialog("更新 ${ready.size} 个容器？", "一个一个来，有一个不成功就停下并换回旧版。新版可能会改数据格式，重要的先备份。", "全部更新", { all = false }) { docker.updateAll(ready) }
    }
}

private fun LazyListScope.summary(model: AppModel, home: DockerHome, onUpdate: (Container) -> Unit, onAll: () -> Unit) {
    val panel = model.panel
    item(key = "figures") {
        Headline("${home.boxes.size} 个容器") {
            val facts = listOfNotNull(
                home.stopped.takeIf { it > 0 }?.let { "$it 个停了" to if (home.broken.isNotEmpty()) palette.danger else palette.text3 }, home.updates.size.takeIf { it > 0 }?.let { "$it 个可更新" to palette.control },
            )
            FactLine(*facts.ifEmpty { listOf("都在运行" to palette.text3) }.toTypedArray())
        }
        InCard { DockerFigures(home) }
    }
    val lost = home.hosts.filter { it.down }
    if (home.broken.isNotEmpty() || lost.isNotEmpty()) item(key = "broken") {
        InCard {
            CardHead("需要处理", "${home.broken.size + lost.size}")
            lost.forEach { host ->
                Divider(14.dp)
                CardRow(host.name, "小程序连不上，下面是断开前的状态", { IconTile(Glyph.Server, Hue.RED, 34.dp) }, onClick = { panel.go("hosts", host.id) })
            }
            home.broken.forEach { box ->
                Divider(14.dp)
                BrokenRow(box, { panel.go("hosts", box.key) }) { panel.go("logs", box.key) }
            }
        }
    }
    val updates = home.updates
    if (updates.isNotEmpty()) item(key = "updates") {
        InCard {
            val able = updates.count { home.host(it.host)?.canUpdate == true }
            CardHead("可更新", if (able > 1) "全部更新" else "", palette.control, onClick = if (able > 1) onAll else null)
            updates.forEach { box ->
                Divider(14.dp)
                CardRow(box.name, listOf(if (box.version.isEmpty()) "有新镜像" else "现在 ${box.version}", box.hostName).joinToString("，"), { BoxTile(box) }, onClick = { panel.go("hosts", box.key) }) {
                    if (box.task.isNotEmpty()) AppButton("看进度", kind = ButtonKind.SUBTLE, compact = true) { panel.go("task", box.task) }
                    else if (home.host(box.host)?.canUpdate == true) AppButton("更新", compact = true, description = spaced("更新", box.name)) { onUpdate(box) }
                }
            }
        }
    }
}

@Composable
private fun BoxFilters(model: AppModel, home: DockerHome) {
    val docker = model.panel.docker
    FilterBar(
        "全部容器",
        listOf(
            FilterGroup("机器", listOf(FilterOption("", "全部机器")) + home.hosts.map { FilterOption(it.id, it.name, it.total) }, docker.host) { docker.host = it },
            FilterGroup("状态", listOfNotNull(FilterOption("", "全部"), FilterOption("stopped", "停了的", home.stopped).takeIf { home.stopped > 0 }, FilterOption("update", "可更新", home.updates.size).takeIf { home.updates.isNotEmpty() }), docker.only) { docker.only = it },
        ),
        "全部机器".takeIf { home.hosts.size > 1 } ?: "全部",
    )
}

/** 装了小程序的机器。 */
@Composable
fun MachinesPage(root: Root) {
    val model = root.model
    val panel = model.panel
    RootPage(root) {
        val home = panel.docker.home
        if (!state(home != null, panel.docker.error, panel) || home == null) return@RootPage
        if (home.hosts.isEmpty()) {
            item { EmptyState("还没有机器", "在装了 Docker 的机器上运行一条命令就能添加。", "添加机器") { panel.go("new") } }
            return@RootPage
        }
        item(key = "head") { Headline("${home.hosts.size} 台机器") }
        cardItems(home.hosts, { it.id }, 60.dp) { host ->
            CardRow(host.name, hostNote(host), { IconTile(Glyph.Server, Hue.TEAL, 34.dp, if (host.down) palette.danger else null) }, onClick = { panel.go("hosts", host.id) }) {
                val (text, color) = hostState(host)
                Label(text, Type.value, color = color)
                Glyph(Glyph.Forward, 16.dp, tint = palette.faint)
            }
        }
    }
}

private fun hostNote(host: DockerHost) = if (host.ago == null) "在那台机器上运行安装命令后开始" else "${host.total} 个容器 · ${seenText(host)}"

private fun seenText(host: DockerHost) = shortTime(Instant.now().minusSeconds(host.ago ?: 0)).let { if (it == "刚刚") "刚刚连过" else "上次连上 $it" }

@Composable
private fun hostState(host: DockerHost) = if (host.ago == null) "还没装好" to palette.text3 else if (host.down) "连不上" to palette.danger else "正常" to palette.good

@Composable
fun DockerSettings(root: Root) = root.model.let { model ->
    val work = rememberCoroutineScope()
    RootPage(root) {
        block(8.dp) { ModuleHead(model, model.module) }
        if (model.module.enabled) block {
            Group("新版本", "每天查两次。只显示在列表里，不发通知。") {
                SettingRow("现在查一次", Glyph.Sync) {
                    work.launch {
                        var count = 0
                        val failed = model.panel.send("POST", "check") { count = (it as JSONObject).getJSONArray("tasks").length() }
                        model.show(failed ?: if (count == 0) "没有连上的机器" else "正在查，几分钟内更新列表")
                    }
                }
            }
        }
        serviceGroups(model, model.module)
    }
}

// ---------- 下级页面 ----------

@Composable
fun DockerPage(model: AppModel, spot: Spot) {
    val back = model.panel::back
    val id = spot.id.orEmpty()
    when (spot.page) {
        "new" -> NewHostPage(model, back)
        "command" -> CommandPage(model, id, back)
        "logs" -> LogPage(model, id, back)
        "task" -> TaskPage(model, id, back)
        else -> if ("/containers/" in id) BoxPage(model, id, back) else HostPage(model, id, back)
    }
}

@Composable
private fun BoxPage(model: AppModel, key: String, onBack: () -> Unit) {
    val panel = model.panel
    val docker = panel.docker
    val work = rememberCoroutineScope()
    val load = rememberLoad(key, panel.version) { docker.detail(key) }
    var busy by remember { mutableStateOf("") }
    var asking by remember { mutableStateOf("") }
    var updating by remember { mutableStateOf(false) }
    LaunchedEffect(key) {
        model.links.load()
        while (true) {
            delay(30_000)
            load.again()
        }
    }
    val name = key.substringAfterLast('/')
    fun act(action: String) = work.launch {
        val box = load.data?.box ?: return@launch
        busy = action
        model.show(docker.run(box, action) ?: spaced("已${DockerTask.VERBS[action]}", name))
        busy = ""
    }
    PageFrame(name, onBack, action = if (load.data != null) ({ RoundButton(Glyph.File, "日志") { panel.go("logs", key) } }) else null) {
        loaded(load) { detail ->
            val box = detail.box
            block(14.dp) { StateCard(detail) }
            if (box.task.isNotEmpty() && busy.isEmpty()) block(12.dp) { Card { SettingRow("正在处理", Glyph.Sync, note = "看进行到哪一步", go = Go.NEXT) { panel.go("task", box.task) } } }
            else block(12.dp) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    val live = !detail.hostDown && busy.isEmpty()
                    val restart = "restart" in detail.allow && box.role != "agent"
                    if (box.update && "update" in detail.allow) AppButton("更新", Modifier.weight(1f), ButtonKind.SOLID, Glyph.Up, enabled = live) { updating = true }
                    if (restart && !box.running) AppButton("启动", Modifier.weight(1f), if (box.update) ButtonKind.PLAIN else ButtonKind.SOLID, Glyph.Play, busy = busy == "start", enabled = live || busy == "start") { act("start") }
                    if (restart && box.running) AppButton("重启", Modifier.weight(1f), if (box.update) ButtonKind.PLAIN else ButtonKind.SOLID, Glyph.Sync, busy = busy == "restart", enabled = live || busy == "restart") { asking = "restart" }
                }
            }
            block {
                Group("镜像") {
                    val now = if (box.version.isEmpty()) "" else "现在 ${box.version}"
                    val note = listOf(now, if (box.update) "有新版" else box.blocked.ifEmpty { box.updateNote }).filter { it.isNotEmpty() }.joinToString("，")
                    SettingRow(box.image, note = note.ifEmpty { null }, value = if (box.update) "可更新" else null, valueColor = palette.control, onClick = if (box.update && "update" in detail.allow) ({ updating = true }) else null)
                }
            }
            if (detail.hours.any { it != null }) block {
                Group("近 24 小时内存", padding = PaddingValues(14.dp)) {
                    val known = detail.hours.filterNotNull()
                    val text = "平均 ${byteText(known.average())}，最高 ${byteText(known.max())}"
                    Label(text, Type.facts.digits, color = palette.text2)
                    HourBars(detail.hours, "近 24 小时内存，$text")
                }
            }
            block { MoreGroup(model, detail, busy == "stop") { asking = "stop" } }
            if (detail.tasks.isNotEmpty()) block { TaskGroup(model, "操作记录", detail.tasks) }
        }
    }
    if (updating) load.data?.let { UpdateSheet(model, it.box) { updating = false } }
    if (asking == "restart") ConfirmDialog(spaced("重启", name) + "？", if (load.data?.box?.role == "server") "App 会断开一会儿，好了自动连上。" else "会断开一小会儿。", "重启", { asking = "" }) { null.also { act("restart") } }
    if (asking == "stop") ConfirmDialog(spaced("停止", name) + "？", "用到它的服务会中断，要用时再点启动。", "停止", { asking = "" }) { null.also { act("stop") } }
}

@Composable
private fun StateCard(detail: BoxDetail) = Card(padding = PaddingValues(14.dp)) {
    val box = detail.box
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        BoxTile(box, 50.dp)
        Column(Modifier.weight(1f), Arrangement.spacedBy(3.dp)) {
            Label(stateText(box), Type.row.copy(fontSize = 17.sp).digits, color = if (box.trouble.isNotEmpty()) palette.danger else palette.text)
            val why = box.note.ifEmpty { box.exitCode?.takeIf { !box.running && it != 0 }?.let { "退出码 $it" }.orEmpty() }
            if (why.isNotEmpty()) Label(why, Type.facts, color = palette.text2, lines = 3)
            Label("${box.hostName} · ${if (detail.hostDown) "这台机器连不上了" else if (box.comesBack) "会自动重启" else "不会自动重启"}", Type.facts, color = palette.text3)
            if (box.running && usage(box).isNotEmpty()) Label(usage(box).joinToString(" · "), Type.facts.digits, color = palette.text3)
        }
    }
}

@Composable
private fun MoreGroup(model: AppModel, detail: BoxDetail, stopping: Boolean, onStop: () -> Unit) = Group("其他") {
    val box = detail.box
    val panel = model.panel
    SettingRow("日志", Glyph.File, go = Go.NEXT) { panel.go("logs", box.key) }
    if (box.ports.isNotEmpty()) {
        Divider()
        SettingRow("端口", Glyph.Swap, note = if (box.ports.size > 1) box.ports.joinToString("、") else null, value = box.ports.singleOrNull())
    }
    // 站点转发到这台机器的这个端口，或直接转发到容器名。
    val links = model.links.all
    val node = links?.items?.firstOrNull { it.kind == "docker" && it.target == box.host }?.node.orEmpty()
    val sites = links?.items.orEmpty().filter { it.kind == "site" && node.isNotEmpty() && it.node == node && it.port.isNotEmpty() && box.ports.any { port -> port.substringBefore(' ') == it.port } }
    sites.forEach { site ->
        Divider()
        SettingRow(site.name, Glyph.Globe, note = "关联的站点", go = Go.NEXT) { model.links.open(site) }
    }
    if (box.project.isNotEmpty()) {
        Divider()
        SettingRow("Compose 项目", Glyph.Layers, value = box.project)
    }
    if (box.running && box.role.isEmpty() && "restart" in detail.allow && !detail.hostDown) {
        Divider()
        SettingRow("停止", Glyph.Stop, tint = palette.danger, enabled = !stopping, value = if (stopping) "请稍候" else null, onClick = onStop)
    }
}

/** 更新前确认：现在是哪一版、更新了什么。 */
@Composable
private fun UpdateSheet(model: AppModel, box: Container, onDismiss: () -> Unit) = Sheet(spaced("更新", box.name), onDismiss) {
    val work = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    val open = rememberOpenUrl(model)
    // Norhaven 自己的版本和更新内容，检查 App 更新时已经读到。
    val own = if (box.role == "server") model.update.found?.items?.firstOrNull() else null
    if (box.version.isNotEmpty()) Card(radius = 16.dp) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 14.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
            Edge(box.version, "现在", Modifier.weight(1f))
            Glyph(Glyph.Forward, 18.dp, tint = palette.faint)
            Edge(own?.version ?: "最新版", "更新后", Modifier.weight(1f), palette.control)
        }
    }
    if (own != null && own.notes.isNotEmpty()) Group("更新内容") { Points(*own.notes.take(6).toTypedArray()) }
    else if (box.source.isNotEmpty()) Card(radius = 16.dp) { SettingRow("看更新内容", Glyph.Info, note = "在 GitHub 上", go = Go.OUTSIDE) { open("${box.source}/releases") } }
    Label(
        (if (box.role == "server") "更新时 App 会断开一会儿，好了自动连上。" else "") + "端口、数据和设置不变；新版没有正常启动时，自动换回现在这版。新版可能会改数据格式，重要的先备份。",
        Type.facts, Modifier.padding(horizontal = 6.dp), palette.text3, lines = 6,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        AppButton("取消", Modifier.weight(1f), ButtonKind.SUBTLE, onClick = onDismiss)
        AppButton("更新", Modifier.weight(1f), ButtonKind.SOLID, busy = busy, feel = Feel.DONE) {
            work.launch {
                busy = true
                val failed = model.panel.docker.update(box)
                busy = false
                if (failed != null) model.show(failed) else onDismiss()
            }
        }
    }
}

@Composable
private fun Edge(value: String, label: String, modifier: Modifier, color: androidx.compose.ui.graphics.Color = palette.text) = Column(modifier, Arrangement.spacedBy(2.dp), Alignment.CenterHorizontally) {
    Label(value, Type.hello.copy(fontSize = 20.sp, lineHeight = 25.sp, letterSpacing = 0.sp).digits, color = color)
    Label(label, Type.facts, color = palette.text3)
}

// ---------- 操作的过程和结果 ----------

@Composable
private fun taskResult(task: DockerTask) = when {
    task.state == "done" -> "完成" to palette.good
    task.state == "failed" && task.note.startsWith("已换回") -> "已换回旧版" to palette.warning
    task.state == "failed" -> "没有成功" to palette.danger
    task.state == "waiting" -> "排队中" to palette.text3
    else -> "正在进行" to palette.control
}

@Composable
private fun TaskGroup(model: AppModel, title: String, tasks: List<DockerTask>) = Group(title) {
    tasks.forEachIndexed { index, task ->
        if (index > 0) Divider(14.dp)
        val (text, color) = taskResult(task)
        SettingRow(spaced(task.verb, task.container), note = "${task.hostName} · ${shortTime(Instant.now().minusSeconds(task.ago))}", value = text, valueColor = color) { model.panel.go("task", task.id) }
    }
}

private val STEPS = listOf(
    Triple("pull", "下载新镜像", "旧版照常运行"), Triple("stop", "停下旧版本", "旧版先留着，不删"),
    Triple("start", "启动新版本", "用原来的端口、数据和设置"), Triple("check", "检查能不能用", "连续 30 秒正常才算好"),
)

private fun moments(task: DockerTask): List<Moment> {
    val at = task.steps.toMap()
    val current = task.steps.lastOrNull()?.first ?: if (task.state == "running") "pull" else null
    return STEPS.mapIndexed { index, (step, title, note) ->
        val begun = at[step]
        val next = STEPS.drop(index + 1).firstNotNullOfOrNull { at[it.first] }
        when {
            task.state == "done" || next != null -> Moment(Mark.DONE, title, if (begun != null && next != null) "用了 ${Duration.between(begun, next).seconds.coerceAtLeast(1).let { if (it < 60) "$it 秒" else "${it / 60} 分 ${it % 60} 秒" }}" else note)
            task.state == "failed" && (step == current || current == null && index == 0) -> Moment(Mark.FAILED, title, task.error)
            step == current -> Moment(Mark.NOW, title, note)
            else -> Moment(Mark.NEXT, title, note)
        }
    }
}

/** 一次操作进行到哪里；全部更新时，做完一个自动看下一个。 */
@Composable
private fun TaskPage(model: AppModel, id: String, onBack: () -> Unit) {
    val docker = model.panel.docker
    var shown by rememberSaveable { mutableStateOf(id) }
    var task by remember { mutableStateOf<DockerTask?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(shown) {
        while (true) {
            try {
                val found = parsing { docker.task(shown) }
                val before = task
                task = found
                problem = null
                if (found.over) {
                    if (before?.over == false) model.panel.reload()
                    docker.load()
                    val next = docker.home?.tasks.orEmpty().filter { found.batch.isNotEmpty() && it.batch == found.batch && !it.over }.minByOrNull { if (it.state == "waiting") 1 else 0 }
                    if (next == null) break
                    shown = next.id
                }
            } catch (failure: IOException) {
                problem = failure.readable()
            }
            delay(if (task?.state == "waiting") 4_000 else 1_500)
        }
    }
    val now = task
    val title = if (now == null) "进度" else if (now.state == "done") spaced("已${now.verb}", "") else if (now.state == "failed") "没有成功" else "正在${now.verb}"
    PageFrame(title.trim(), onBack) {
        if (now == null) {
            item { problem?.let { EmptyState("读取失败", it) } ?: Loading() }
            return@PageFrame
        }
        item {
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 18.dp), Arrangement.spacedBy(4.dp), Alignment.CenterHorizontally) {
                Box(Modifier.size(84.dp), Alignment.Center) {
                    if (!now.over) CircularProgressIndicator(Modifier.size(84.dp), palette.switchOn, 3.dp, palette.track)
                    IconTile(if (now.state == "done") Glyph.Check else if (now.state == "failed") Glyph.Close else Glyph.Box, if (now.state == "done") Hue.GREEN else if (now.state == "failed") Hue.RED else Hue.TEAL, 60.dp)
                }
                Box(Modifier.padding(top = 10.dp)) { Label(if (now.oldVersion.isNotEmpty() && now.newVersion.isNotEmpty() && now.oldVersion != now.newVersion) "${now.oldVersion} → ${now.newVersion}" else now.container, Type.hello.copy(fontSize = 20.sp, lineHeight = 26.sp).digits) }
                Label("${now.container} · ${now.hostName}", Type.facts, color = palette.text3)
            }
        }
        if (problem != null) block(0.dp) { Label("暂时连不上 Norhaven，正在重试。更新或重启的是它自己时，这是正常的。", Type.facts, Modifier.fillMaxWidth().padding(bottom = 12.dp), palette.warning, 3, TextAlign.Center) }
        if (now.action == "update" && now.note != "已经是最新的") block(0.dp) { Card { Timeline(moments(now)) } }
        val text = when {
            now.state == "failed" && now.action == "update" -> now.note.ifEmpty { "旧版没有动，照常运行。" }
            now.state == "failed" -> now.error
            now.state == "done" -> now.note
            now.state == "waiting" -> "前面还有别的，会自动轮到它。"
            now.state == "queued" -> "正在等那台机器来取。"
            else -> "现在可以离开这一页。没有更新成功时会通知你。".takeIf { now.action == "update" }.orEmpty()
        }
        if (text.isNotEmpty()) block(10.dp) { Label(text, Type.facts, Modifier.padding(horizontal = 6.dp), palette.text3, lines = 4) }
        val tasks = docker.home?.tasks.orEmpty()
        val batch = tasks.filter { now.batch.isNotEmpty() && it.batch == now.batch }.reversed()
        if (batch.size > 1) block { TaskGroup(model, "这一批", batch) }
        val others = tasks.filter { it.id != now.id && it !in batch }.take(5)
        if (others.isNotEmpty()) block { TaskGroup(model, "刚才的操作", others) }
    }
}

// ---------- 日志 ----------

private val logClock = DateTimeFormatter.ofPattern("HH:mm:ss")
private val BAD_WORDS = Regex("error|fail|fatal|panic|exception|denied|refused|no space|错误|失败|异常", RegexOption.IGNORE_CASE)
private val WARN_WORDS = Regex("warn|deprecated|警告|不足", RegexOption.IGNORE_CASE)

// 很多程序把普通日志也写到错误输出里，所以只按内容判断。
private val LogLine.bad get() = BAD_WORDS.containsMatchIn(text)

@Composable
private fun LogPage(model: AppModel, key: String, onBack: () -> Unit) {
    val docker = model.panel.docker
    var count by rememberSaveable { mutableStateOf("200") }
    var only by rememberSaveable { mutableStateOf("all") }
    var word by rememberSaveable { mutableStateOf("") }
    var searching by rememberSaveable { mutableStateOf(false) }
    val load = rememberLoad(key, count) { docker.logs(key, count) }
    val name = key.substringAfterLast('/')
    PageFrame(name, onBack, action = {
        RoundButton(if (searching) Glyph.Close else Glyph.Search, if (searching) "关闭搜索" else "搜索日志") {
            searching = !searching
            word = ""
        }
    }) {
        if (searching) block(12.dp) { Field(word, { word = it }, "搜索日志", minHeight = 42.dp, leading = Glyph.Search, clearable = true) }
        loaded(load) { lines ->
            val bad = lines.count { it.bad }
            val shown = lines.filter { (only == "all" || it.bad) && it.text.contains(word.trim(), true) }
            block(12.dp) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    AppButton("刷新", Modifier.weight(1f), ButtonKind.SOLID, Glyph.Sync) { load.data = null; load.again() }
                    AppButton("复制日志", Modifier.weight(1f), ButtonKind.PLAIN, Glyph.Copy, enabled = shown.isNotEmpty(), feel = Feel.DONE) {
                        model.copy(shown.joinToString("\n") { "${logTime(it)} ${it.text}".trim() }, "已复制 ${shown.size} 行")
                    }
                }
            }
            item { FilterBar("日志", listOf(FilterGroup("行数", listOf("200", "100", "500").map { FilterOption(it, "最近 $it 行") }, count) { count = it }), "最近 200 行", top = 16.dp) }
            block(0.dp) { Segments(listOf("all" to "全部", "bad" to "只看错误 $bad"), only) { only = it } }
            if (shown.isEmpty()) item { EmptyState(if (lines.isEmpty()) "没有日志" else "没有找到") }
            else block(12.dp) {
                Card(padding = PaddingValues(horizontal = 14.dp, vertical = 11.dp)) {
                    SelectionContainer { Column(verticalArrangement = Arrangement.spacedBy(7.dp)) { shown.forEach { LogRow(it) } } }
                }
            }
            block(8.dp) { Label("像密码和 Token 的内容会先遮住再传到手机，不保证全部认得出。", Type.facts, Modifier.padding(horizontal = 6.dp), palette.text3, lines = 2) }
        }
    }
}

private fun logTime(line: LogLine) = line.at?.atZone(ZoneId.systemDefault())?.format(logClock).orEmpty()

@Composable
private fun LogRow(line: LogLine) = Row(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
    val style = Type.facts.copy(fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 17.sp)
    if (line.at != null) Label(logTime(line), style, Modifier.width(60.dp), palette.text3)
    Label(line.text, style, Modifier.weight(1f), if (line.bad) palette.danger else if (WARN_WORDS.containsMatchIn(line.text)) palette.warning else palette.text, lines = 30)
}

// ---------- 机器 ----------

private val ALLOWS = listOf(Triple("restart", "启动、停止和重启", Glyph.Sync), Triple("update", "更新镜像", Glyph.Up))

@Composable
private fun AllowGroup(allow: Set<String>, onChange: (Set<String>) -> Unit) = Group("允许在 App 里做什么", "写在那台机器上，App 里改不了，要改就重新运行一次命令。") {
    SettingRow("查看状态和日志", Glyph.Eye, value = "总是可以")
    ALLOWS.forEach { (id, title, icon) ->
        Divider()
        SwitchRow(title, id in allow, icon) { onChange(if (it) allow + id else allow - id) }
    }
}

/** 添加一台机器：起名、定权限，然后生成安装命令。 */
@Composable
private fun NewHostPage(model: AppModel, onBack: () -> Unit) {
    val panel = model.panel
    val nodes = model.hub.nodes
    var name by rememberSaveable { mutableStateOf("") }
    var node by rememberSaveable { mutableStateOf("") }
    var allow by rememberSaveable { mutableStateOf(listOf("restart", "update")) }
    PageFrame("添加机器", onBack) {
        block(14.dp) { FieldGroup("名称") { Field(name, { name = it.take(40) }, "例如 香港 01") } }
        if (nodes.isNotEmpty()) block(12.dp) {
            Group(note = "对应上以后，这台机器离线时，上面的提醒会合并成一条。") {
                ChooseRow("对应的节点", listOf("" to "不对应") + nodes.map { it.key to it.name }, node, Glyph.Server) { picked ->
                    val old = nodes.firstOrNull { it.key == node }?.name.orEmpty()
                    node = picked
                    if (name.isBlank() || name == old) name = nodes.firstOrNull { it.key == picked }?.name.orEmpty()
                }
            }
        }
        block { AllowGroup(allow.toSet()) { allow = it.toList() } }
        block { SafeGroup() }
        block { SubmitButton("生成安装命令", enabled = name.isNotBlank()) { panel.docker.addHost(name, allow.toSet(), node).also { if (it == null) panel.swap("command", panel.docker.fresh?.id) } } }
    }
}

@Composable
private fun SafeGroup() = Group("怎样保证安全") { Points("由那台机器主动连 Norhaven，不用开端口", "不能进容器执行命令，也不能新建或删除容器", "环境变量不会传出来", "它能操作那台机器上的 Docker，只装在你自己的机器上") }

/** 安装命令只显示这一次；装好以后这里会变成“已经连上”。 */
@Composable
private fun CommandPage(model: AppModel, id: String, onBack: () -> Unit) {
    val panel = model.panel
    val docker = panel.docker
    val fresh = docker.fresh?.takeIf { it.id == id }
    LaunchedEffect(id) {
        while (true) {
            delay(5_000)
            docker.load()
        }
    }
    PageFrame("安装命令", onBack) {
        if (fresh == null) {
            item { EmptyState("命令只显示一次", "到这台机器的页面里可以重新生成。", "看看机器") { panel.swap("hosts", id) } }
            return@PageFrame
        }
        val url = model.session?.baseUrl.orEmpty()
        val text = installCommand(url, fresh.token, fresh.allow)
        val copy = { model.copy(text, "已复制安装命令", secret = true) }
        block(14.dp) { CopyField("在 ${fresh.name} 上运行", text, 8, copy) }
        block(10.dp) { Label("只显示这一次。那台机器要装了 Docker，并且打得开 ${url.substringAfter("://")}。目前只支持 x86 机器。", Type.facts, Modifier.padding(horizontal = 6.dp), palette.text3, lines = 4) }
        block { AppButton("复制命令", Modifier.fillMaxWidth(), ButtonKind.SOLID, Glyph.Copy, feel = Feel.DONE, onClick = copy) }
        block {
            val host = docker.home?.host(id)
            val ready = host?.ago != null && host.ago < 90 && host.allow == fresh.allow
            Card { SettingRow(if (ready) "已经连上" else "等它连上", leading = { if (ready) Glyph(Glyph.Check, 20.dp, tint = palette.good) else CircularProgressIndicator(Modifier.size(18.dp), palette.text3, 2.dp) }, note = if (ready) "找到 ${host.total} 个容器" else "运行命令后，一分钟内会有变化", go = if (ready) Go.NEXT else null, onClick = if (ready) ({ panel.swap("hosts", id) }) else null) }
        }
    }
}

@Composable
private fun HostPage(model: AppModel, id: String, onBack: () -> Unit) {
    val panel = model.panel
    val docker = panel.docker
    var naming by remember { mutableStateOf(false) }
    var renewing by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }
    val host = docker.home?.host(id)
    PageFrame(host?.name ?: "机器", onBack) {
        if (host == null) {
            item { if (docker.home == null) docker.error?.let { EmptyState("读取失败", it, "重试", panel::reload) } ?: Loading() else EmptyState("这台机器已经移除") }
            return@PageFrame
        }
        block(14.dp) { Card { Row(Modifier.padding(14.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            val (text, color) = hostState(host)
            IconTile(Glyph.Server, Hue.TEAL, 50.dp, if (host.down) palette.danger else null)
            Column(Modifier.weight(1f), Arrangement.spacedBy(3.dp)) {
                Label(text, Type.row.copy(fontSize = 17.sp), color = if (host.down) color else palette.text)
                Label(if (host.down) "${seenText(host)}。看看机器是不是关了，或 norhaven-agent 容器停了。" else hostNote(host), Type.facts.digits, color = palette.text3, lines = 3)
            }
        } } }
        if (host.total > 0) block { Group { SettingRow("上面的容器", Glyph.Box, value = "${host.total} 个", go = Go.NEXT) {
            docker.host = id
            docker.only = ""
            panel.backTo(0)
            model.tab = Tab.CONTAINERS
        } } }
        block {
            Group("允许在 App 里做什么") {
                SettingRow("查看状态和日志", Glyph.Eye, value = "可以")
                ALLOWS.forEach { (allow, title, icon) ->
                    Divider()
                    SettingRow(title, icon, value = if (allow in host.allow) "可以" else "不允许")
                }
            }
        }
        block { Group("管理") {
            SettingRow("名称", Glyph.Edit, value = host.name, go = Go.NEXT) { naming = true }
            Divider()
            SettingRow("重新生成安装命令", Glyph.Code, note = "改权限、换机器或重装时用", go = Go.NEXT) { renewing = true }
        } }
        block(12.dp) { AppButton("移除机器", Modifier.fillMaxWidth(), ButtonKind.DANGER, Glyph.Trash, feel = Feel.HEAVY) { removing = true } }
    }
    if (host == null) return
    if (naming) NameSheet("改名称", host.name, "保存", { naming = false }, "例如 香港 01") { panel.send("PUT", "hosts/$id", JSONObject().put("name", it.trim()), "已保存") }
    if (renewing) FormSheet("重新生成安装命令", { renewing = false }) { busy ->
        var allow by rememberSaveable { mutableStateOf(host.allow.toList()) }
        AllowGroup(allow.toSet()) { allow = it.toList() }
        Label("用新命令装好以前，原来的照常工作。", Type.facts, Modifier.padding(horizontal = 6.dp), palette.text3)
        SubmitButton("生成", busy = busy, onDone = { renewing = false }) { docker.renew(id, allow.toSet()).also { if (it == null) panel.go("command", id) } }
    }
    if (removing) ConfirmDialog(spaced("移除", host.name) + "？", "上面的容器不受影响。装在那台机器上的小程序下次来时会自己卸载。", "移除", { removing = false }) {
        panel.send("DELETE", "hosts/$id", done = spaced("已移除", host.name)).also { if (it == null) onBack() }
    }
}
