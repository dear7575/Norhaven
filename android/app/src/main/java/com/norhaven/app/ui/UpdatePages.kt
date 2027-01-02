package com.norhaven.app.ui

import com.norhaven.app.R
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.norhaven.app.AppModel
import com.norhaven.app.BuildConfig
import com.norhaven.app.SettingsPage
import com.norhaven.app.UpdateModel
import com.norhaven.app.data.AppRelease
import com.norhaven.app.data.Problem
import com.norhaven.app.data.Problems
import com.norhaven.app.data.byteText
import com.norhaven.app.data.fullTime
import com.norhaven.app.data.shortTime
import com.norhaven.app.data.usageText

@Composable
fun AboutPage(model: AppModel, onBack: () -> Unit) {
    val update = model.update
    var licence by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { update.check() }
    PageFrame("关于", onBack) {
        block(28.dp) {
            Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(4.dp), Alignment.CenterHorizontally) {
                BrandMark(72.dp)
                Label("Norhaven", Type.title.copy(fontSize = 18.sp), Modifier.padding(top = 8.dp))
                Label("版本 ${BuildConfig.VERSION_NAME}", Type.facts, color = palette.text3)
            }
        }
        update.latest?.let { block { NewVersion(update, it) } }
        block {
            // 服务器太旧时，下面服务器那一行已经写了。
            Group(note = update.found?.problem?.takeUnless { it == UpdateModel.OLD_SERVER && update.serverOld }) {
                SettingRow(
                    "检查更新", Glyph.Sync, go = Go.NEXT,
                    value = when {
                        update.checking -> "正在检查"
                        update.found == null -> null
                        update.found?.problem != null -> "没有查到"
                        update.latest != null -> "有新版本"
                        else -> "已是最新"
                    },
                ) { update.check(now = true) }
                Divider()
                SettingRow("更新记录", Glyph.History, go = Go.NEXT) { model.openSettings(SettingsPage.RELEASES) }
                Divider()
                SwitchRow("有新版本时提醒", update.remind, Glyph.Bell) { update.setReminder(it) }
            }
        }
        block {
            Group {
                SettingRow(
                    "服务器", Glyph.Server, note = if (update.serverOld) "版本较旧，请更新服务器镜像" else null, noteColor = palette.warning,
                    value = update.found?.server,
                )
                Divider()
                SettingRow("问题记录", Glyph.Alert, go = Go.NEXT) { model.openSettings(SettingsPage.PROBLEMS) }
                Divider()
                SettingRow("作者", Glyph.User, value = "北港不夏")
                Divider()
                OpenRow("项目主页", Glyph.Code, "https://github.com/dear7575/Norhaven")
                Divider()
                SettingRow("开源许可", Glyph.File, go = Go.NEXT) { licence = true }
            }
        }
    }
    if (licence) Sheet("开源许可", { licence = false }) {
        val context = LocalContext.current
        val text = remember { context.resources.openRawResource(R.raw.lucide_license).bufferedReader().use { it.readText() } }
        Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(10.dp)) {
            Label("部分图标来自 Lucide", Type.row, Modifier.padding(horizontal = 6.dp))
            Card(padding = PaddingValues(14.dp)) { Label(text, Type.facts, color = palette.text2, lines = Int.MAX_VALUE) }
        }
    }
}

/** App 闪退和读取失败的记录，反馈问题时可以复制出来。 */
@Composable
fun ProblemsPage(model: AppModel, onBack: () -> Unit) {
    var items by remember { mutableStateOf(Problems.list()) }
    var opened by remember { mutableStateOf<Problem?>(null) }
    fun text(one: Problem) = "${fullTime(one.at)} ${one.title} ${one.version}\n${one.place}\n${one.detail}"
    PageFrame("问题记录", onBack) {
        if (items.isEmpty()) {
            item { EmptyState("没有问题", "App 闪退或内容读不出来时，会记在这里。") }
            return@PageFrame
        }
        block(14.dp) {
            Group(note = "只存在这台手机里，不会自动上传。地址、密码和 Token 会先去掉。") {
                items.forEachIndexed { index, one ->
                    if (index > 0) Divider()
                    SettingRow(one.title, if (one.crashed) Glyph.Alert else Glyph.Info, note = "${one.version} · ${one.place}", value = shortTime(one.at), tint = if (one.crashed) palette.danger else null, go = Go.NEXT) { opened = one }
                }
            }
        }
        block {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                AppButton("清空", Modifier.weight(1f), ButtonKind.DANGER, Glyph.Trash) {
                    Problems.clear()
                    items = emptyList()
                }
                AppButton("复制全部", Modifier.weight(1f), ButtonKind.PLAIN, Glyph.Copy, feel = Feel.DONE) { model.copy(items.joinToString("\n\n", transform = ::text), "已复制") }
            }
        }
    }
    opened?.let { one ->
        FormSheet(one.title, { opened = null }) {
            Label("${fullTime(one.at)} · ${one.version} · ${one.place}", Type.facts.digits, color = palette.text3, lines = 2)
            Card(radius = 16.dp, padding = PaddingValues(14.dp)) { Label(one.detail, Type.facts, lines = 60) }
            AppButton("复制", Modifier.fillMaxWidth(), ButtonKind.SOLID, Glyph.Copy, feel = Feel.DONE) { model.copy(text(one), "已复制") }
        }
    }
}

/** 新版本的内容，下面是更新按钮或下载进度。 */
@Composable
private fun NewVersion(update: UpdateModel, release: AppRelease) = Card(padding = PaddingValues(14.dp)) {
    val received = update.received
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
                Label(if (received != null) "正在下载 ${release.version}" else "新版本 ${release.version}", Type.title.copy(fontSize = 16.sp))
                Label(
                    if (received != null) usageText(received, release.size) else listOf(shortTime(release.at), byteText(release.size.toDouble())).filter { it.isNotEmpty() }.joinToString(" · "),
                    Type.facts.digits, color = palette.text3,
                )
            }
            if (received != null) Label("${received * 100 / release.size}%", Type.value.digits, color = palette.text2)
        }
        if (received != null) {
            ProgressBar(received.toDouble() / release.size, 6.dp)
            AppButton("取消", Modifier.fillMaxWidth(), ButtonKind.SUBTLE, onClick = update::cancel)
        } else {
            Notes(release)
            update.problem?.let { Label("没有下载完：$it", Type.facts, color = palette.danger, lines = 4) }
            AppButton(if (update.ready != null) "安装" else if (update.problem != null) "重新下载" else "更新", Modifier.fillMaxWidth()) { update.start() }
            if (update.canRelay && update.ready == null) AppButton("从服务器下载", Modifier.fillMaxWidth(), ButtonKind.SUBTLE) { update.start(relay = true) }
        }
    }
}

@Composable
private fun Notes(release: AppRelease) {
    if (release.notes.isNotEmpty()) Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        release.notes.forEach { note ->
            Row(Modifier.semantics(mergeDescendants = true) {}, Arrangement.spacedBy(8.dp)) {
                Label("•", Type.body, color = palette.faint)
                Label(note, Type.body, Modifier.weight(1f), palette.text2, lines = 6)
            }
        }
    }
}

/** 以前的各个版本改了什么。 */
@Composable
fun ReleasesPage(model: AppModel, onBack: () -> Unit) {
    val update = model.update
    val found = update.found
    LaunchedEffect(Unit) { update.check() }
    PageFrame("更新记录", onBack) {
        if (found == null) item { EmptyState("正在读取") }
        else if (found.items.isEmpty()) item { EmptyState(if (found.problem != null) "读不到更新记录" else "还没有更新记录", found.problem) }
        else found.items.forEachIndexed { index, release ->
            block(if (index == 0) 14.dp else 12.dp) {
                Card(padding = PaddingValues(14.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                            Label(release.version, Type.title.copy(fontSize = 16.sp).digits)
                            Label(if (release.version == BuildConfig.VERSION_NAME) "正在使用" else "", Type.facts, Modifier.weight(1f), palette.good)
                            Label(shortTime(release.at), Type.facts.digits, color = palette.text3)
                        }
                        Notes(release)
                    }
                }
            }
        }
    }
}

/** 打开 App 时的更新提醒，和下载好以后的安装提醒。[clear] 表示没有打开别的内容，[about] 表示正在看“关于”。 */
@Composable
fun UpdatePrompt(model: AppModel, clear: Boolean, about: Boolean) {
    val update = model.update
    LaunchedEffect(Unit) { update.check() }
    LaunchedEffect(update.waiting) { if (update.waiting) update.consider(clear) }
    val release = update.latest ?: return
    if (update.asking != null) PromptSheet("新版本 ${release.version}", "现在是 ${BuildConfig.VERSION_NAME} · ${byteText(release.size.toDouble())}", "以后再说", "更新", update::later, {
        update.start()
        model.settings = SettingsPage.MAIN
        model.openSettings(SettingsPage.ABOUT)
    }) { Notes(release) }
    else if (update.offering && (clear || about)) PromptSheet("${release.version} 已下载好", "安装后登录和设置都会保留", "稍后", "安装", update::later, update::install) {
        Label("接下来由系统安装，请在系统界面里再确认一次。", Type.body, color = palette.text2, lines = 3)
    }
}

@Composable
private fun PromptSheet(title: String, note: String, no: String, yes: String, onNo: () -> Unit, onYes: () -> Unit, content: @Composable () -> Unit) = Sheet(null, onNo) {
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        BrandMark(48.dp)
        Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
            Label(title, Type.title.copy(fontSize = 18.sp))
            Label(note, Type.facts.digits, color = palette.text3)
        }
    }
    Column(Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState()).padding(vertical = 6.dp)) { content() }
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp)) {
        AppButton(no, Modifier.weight(1f), ButtonKind.PLAIN, onClick = onNo)
        AppButton(yes, Modifier.weight(1f), onClick = onYes)
    }
}
