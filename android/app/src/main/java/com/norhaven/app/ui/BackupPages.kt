package com.norhaven.app.ui

import android.net.Uri
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.norhaven.app.AppModel
import com.norhaven.app.SettingsPage
import com.norhaven.app.Tab
import com.norhaven.app.data.BackupFile
import com.norhaven.app.data.BackupResult
import com.norhaven.app.data.BackupSetup
import com.norhaven.app.data.Dav
import com.norhaven.app.data.backup
import com.norhaven.app.data.backupFiles
import com.norhaven.app.data.exportBackup
import com.norhaven.app.data.removeDav
import com.norhaven.app.data.restoreBackup
import com.norhaven.app.data.runBackup
import com.norhaven.app.data.saveBackup
import com.norhaven.app.data.saveDav
import java.io.IOException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val clock = DateTimeFormatter.ofPattern("HH:mm")
private val dayClock = DateTimeFormatter.ofPattern("M月d日 HH:mm")

/** “今天 03:00”“12月28日 03:00”。 */
private fun dayTime(at: LocalDateTime?): String = when (at?.toLocalDate()) {
    null -> "时间不明"
    LocalDate.now() -> "今天 ${at.format(clock)}"
    LocalDate.now().minusDays(1) -> "昨天 ${at.format(clock)}"
    else -> at.format(dayClock)
}

private fun BackupResult.time() = at?.let { dayTime(LocalDateTime.ofInstant(it, ZoneId.systemDefault())) }

@Composable
fun BackupPage(model: AppModel, onBack: () -> Unit) {
    val work = rememberCoroutineScope()
    // 从 WebDAV 页面回来时重新读。
    val load = rememberLoad(model.settings == SettingsPage.BACKUP) { model.api()?.backup() }
    var changed by remember(load.data) { mutableStateOf<BackupSetup?>(null) }
    var naming by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    /** 设好密码后接着要做的事。 */
    var next by remember { mutableStateOf<(suspend () -> Unit)?>(null) }

    fun run(setup: BackupSetup, action: suspend () -> Unit) {
        if (setup.password) return Unit.also { work.launch { action() } }
        next = action
        naming = true
    }
    PageFrame("备份", onBack) {
        loaded(load) { found ->
            val setup = changed ?: found ?: return@loaded
            suspend fun auto(on: Boolean) {
                model.action { changed = it.saveBackup(auto = on) }?.let(model::show)
            }
            block(14.dp) {
                Group(note = "模块、脚本、关联和 App 的排列都在里面。加密后再存，忘了备份密码就打不开。") {
                    SwitchRow("每天自动备份", setup.auto, Glyph.History, listOfNotNull(setup.server, setup.remote).mapNotNull { it.at }.maxOrNull()?.let { "上次 ${BackupResult(it, null).time()}" }) { on -> if (on) run(setup) { auto(true) } else work.launch { auto(false) } }
                    Divider()
                    SettingRow("备份密码", Glyph.Key, value = if (setup.password) "已设置" else "未设置", go = Go.NEXT) { naming = true }
                }
            }
            block {
                Group("存到哪里") {
                    PlaceRow("Norhaven 服务器", Glyph.Server, "保留 ${setup.serverKeep} 份", setup.server)
                    Divider()
                    val dav = setup.dav
                    if (dav == null) SettingRow("WebDAV", Glyph.Globe, note = "服务器坏了也能找回来", value = "未设置", go = Go.NEXT) { model.openSettings(SettingsPage.DAV) }
                    else PlaceRow("WebDAV", Glyph.Globe, hostOf(dav.url), setup.remote) { model.openSettings(SettingsPage.DAV) }
                }
            }
            block(12.dp) {
                AppButton("现在备份一次", Modifier.fillMaxWidth(), icon = Glyph.Archive, busy = busy) {
                    run(setup) {
                        busy = true
                        val problem = model.action { changed = it.runBackup() }
                        busy = false
                        val failed = changed?.let { listOfNotNull(it.server, it.remote).firstNotNullOfOrNull { one -> one.error } }
                        model.show(problem ?: failed ?: "已备份")
                    }
                }
            }
            block {
                Group("其他") {
                    SettingRow("导出到手机", Glyph.Download, note = "存到“下载”文件夹") {
                        run(setup) { model.saveFile("norhaven-${LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmm"))}.nhb", "application/octet-stream") { out -> model.api()?.exportBackup(out) } }
                    }
                    Divider()
                    SettingRow("恢复", Glyph.Upload, go = Go.NEXT) { model.openSettings(SettingsPage.RESTORE) }
                }
            }
        }
    }
    if (naming) PasswordSheet({
        naming = false
        next = null
    }) { password ->
        model.action {
            changed = it.saveBackup(password = password)
            val action = next
            next = null
            if (action == null) model.show("已保存") else work.launch { action() }
        }
    }
}

@Composable
private fun PlaceRow(title: String, icon: androidx.compose.ui.graphics.vector.ImageVector, note: String, result: BackupResult?, onClick: (() -> Unit)? = null) = SettingRow(
    title, icon, note = result?.error ?: listOfNotNull(note, result?.time()).joinToString(" · "), noteColor = if (result?.error != null) palette.danger else null,
    value = if (result == null) "还没有备份" else if (result.error != null) "失败" else "成功", dot = if (result == null) null else if (result.error != null) palette.danger else palette.good,
    go = if (onClick != null) Go.NEXT else null, onClick = onClick,
)

private fun hostOf(url: String) = Uri.parse(url).host ?: url

@Composable
private fun PasswordSheet(onDismiss: () -> Unit, onSave: suspend (String) -> String?) = FormSheet("备份密码", onDismiss) { busy ->
    var password by rememberSaveable { mutableStateOf("") }
    var again by rememberSaveable { mutableStateOf("") }
    val different = again.isNotEmpty() && again != password
    FieldGroup("备份密码") { SecretField(password, { password = it }, "至少 8 位") }
    FieldGroup("再输入一次") { SecretField(again, { again = it }, "和上面一样", different) }
    Label("恢复时要用它，忘了就没有办法打开备份。换密码后，以前的备份仍用原来的密码。", Type.facts, color = palette.text3, lines = 4)
    SubmitButton("保存", enabled = password.length >= 8 && again == password, busy = busy, onDone = onDismiss) { onSave(password) }
}

/** 填写 WebDAV；保存前服务器会真的写入再删掉一个小文件。 */
@Composable
fun DavPage(model: AppModel, onBack: () -> Unit) {
    val load = rememberLoad(Unit) { model.api()?.backup() }
    var removing by remember { mutableStateOf(false) }
    PageFrame("WebDAV", onBack) {
        loaded(load) { found -> item { found?.let { DavForm(model, it.dav, onBack) { removing = true } } } }
    }
    if (removing) ConfirmDialog("不再存到 WebDAV？", "只删掉这里的地址和密码，网盘里已有的备份不会删除。", "移除", { removing = false }) {
        model.action {
            it.removeDav()
            onBack()
        }
    }
}

@Composable
private fun DavForm(model: AppModel, old: Dav?, onBack: () -> Unit, onRemove: () -> Unit) {
    var url by rememberSaveable { mutableStateOf(old?.url.orEmpty()) }
    var user by rememberSaveable { mutableStateOf(old?.user.orEmpty()) }
    var password by rememberSaveable { mutableStateOf("") }
    var folder by rememberSaveable { mutableStateOf(old?.folder ?: "norhaven") }
    var keep by rememberSaveable { mutableStateOf("${old?.keep ?: 30}") }
    val same = old != null && url.trim() == old.url && user.trim() == old.user
    Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp), Arrangement.spacedBy(16.dp)) {
        FieldGroup("地址") { Field(url, { url = it.trim() }, "https://", keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri)) }
        FieldGroup("用户名") { Field(user, { user = it }, "用户名") }
        FieldGroup("密码") { SecretField(password, { password = it }, if (same) "不改就留空" else "密码") }
        Label("OpenList 填平时打开的地址就行，账号要打开 WebDAV 的读取和管理权限。", Type.facts, color = palette.text3, lines = 5)
        FieldGroup("文件夹") { Field(folder, { folder = it }, "norhaven") }
        FieldGroup("保留几份") { Segments(listOf("7", "30", "90", "365").map { it to it }, keep) { keep = it } }
        SubmitButton("检查并保存", enabled = url.isNotBlank() && user.isNotBlank() && (same || password.isNotEmpty()) && folder.isNotBlank(), onDone = onBack) {
            model.action {
                it.saveDav(Dav(url, user, folder, keep.toInt()), password)
                model.show("可以使用，已保存")
            }
        }
        if (old != null) AppButton("移除", Modifier.fillMaxWidth(), ButtonKind.DANGER, Glyph.Trash, feel = Feel.HEAVY, onClick = onRemove)
    }
}

/** 选中的备份：[place] 为 file 时 [content] 是文件里的内容。 */
private class Picked(val place: String, val name: String, val content: String = "")

@Composable
fun RestorePage(model: AppModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val work = rememberCoroutineScope()
    var place by rememberSaveable { mutableStateOf("") }
    var picked by remember { mutableStateOf<Picked?>(null) }
    var asking by remember { mutableStateOf<String?>(null) }
    val load = rememberLoad(Unit) { model.api()?.backup() }
    val shown = place.ifEmpty { if (load.data?.dav != null) "dav" else "server" }
    val files = rememberLoad(shown, load.data != null) { if (shown == "file" || load.data == null || shown == "dav" && load.data?.dav == null) shown to emptyList() else shown to model.api()?.backupFiles(shown).orEmpty() }
    val choose = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) work.launch {
            try {
                val bytes = withContext(Dispatchers.IO) { context.contentResolver.openInputStream(uri)?.use { it.readBytes() } }
                if (bytes == null || bytes.isEmpty() || bytes.size > LARGEST) model.show("这个文件不是 Norhaven 的备份")
                else picked = Picked("file", uri.lastPathSegment?.substringAfterLast('/').orEmpty(), Base64.encodeToString(bytes, Base64.NO_WRAP))
            } catch (_: IOException) {
                model.show("没有读到这个文件")
            } catch (_: SecurityException) {
                model.show("没有读到这个文件")
            }
        }
    }
    PageFrame("恢复", onBack) {
        block(14.dp) {
            FieldGroup("从哪里恢复") {
                Segments(listOf("dav" to "WebDAV", "server" to "Norhaven 服务器", "file" to "手机里的文件"), shown) {
                    place = it
                    picked = null
                }
            }
        }
        when {
            shown == "file" -> block { Group { SettingRow(if (picked == null) "选择文件" else "已选好文件", Glyph.File, note = picked?.name?.ifEmpty { null } ?: "后缀是 .nhb", go = Go.NEXT) { choose.launch(arrayOf("*/*")) } } }
            shown == "dav" && load.data != null && load.data?.dav == null -> item { EmptyState("还没有设置 WebDAV", "填好地址和密码后，能看到网盘里的备份。", "去设置") { model.openSettings(SettingsPage.DAV) } }
            // 换了地方，新的还没读到时不显示原来的。
            files.data?.first != shown && files.error != null -> item { EmptyState("读取失败", files.error, "重试", files::again) }
            else -> loaded(files) { (at, found) ->
                if (load.data == null || at != shown) item { Loading() }
                else if (found.isEmpty()) item { EmptyState("这里还没有备份") }
                else block { Group("选一份") { found.forEachIndexed { index, file -> FileRow(index, file, picked?.name == file.name) { picked = Picked(shown, file.name) } } } }
            }
        }
        if (picked != null) block { PasswordForm { asking = it } }
    }
    val one = picked
    val password = asking
    if (one != null && password != null) ConfirmDialog("用这份备份替换现在的内容？", "现在的模块、脚本和设置会被替换，不能撤销。各手机不用重新登录。", "恢复", { asking = null }) {
        model.action { api ->
            val (modules, scripts) = api.restoreBackup(one.place, one.name.takeIf { one.place != "file" }.orEmpty(), one.content, password)
            model.restored(api)
            model.settings = null
            model.tab = Tab.HOME
            model.show("已恢复 $modules 个模块、$scripts 个脚本")
        }
    }
}

private const val LARGEST = 20 * 1024 * 1024

@Composable
private fun FileRow(index: Int, file: BackupFile, on: Boolean, onClick: () -> Unit) {
    if (index > 0) Divider(14.dp)
    SettingRow(dayTime(file.at), note = "${file.modules} 个模块 · ${file.scripts} 个脚本", feel = Feel.TICK, trailing = { if (on) Glyph(Glyph.Check, 16.dp, "已选择", palette.control) }, onClick = onClick)
}

@Composable
private fun PasswordForm(onSubmit: (String) -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
    var password by rememberSaveable { mutableStateOf("") }
    FieldGroup("备份密码") { SecretField(password, { password = it }, "备份时设置的密码") }
    AppButton("恢复", Modifier.fillMaxWidth(), ButtonKind.SOLID, enabled = password.isNotEmpty()) { onSubmit(password) }
}
