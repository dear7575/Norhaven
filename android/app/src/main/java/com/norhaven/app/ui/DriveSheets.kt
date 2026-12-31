package com.norhaven.app.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.norhaven.app.AppModel
import com.norhaven.app.DriveModel
import com.norhaven.app.Transfers
import com.norhaven.app.data.DriveItem
import com.norhaven.app.data.HubService
import com.norhaven.app.data.byteText
import com.norhaven.app.data.fullTime
import com.norhaven.app.data.parentOf
import com.norhaven.app.data.placeText
import com.norhaven.app.data.spaced
import java.io.File

/** 在哪个页面都可能出现的：文件能做什么、问要不要转发，以及打开下载好的文件。 */
@Composable
fun DriveOverlay(model: AppModel) {
    val drive = model.panel.drive
    val context = LocalContext.current
    var acting by remember { mutableStateOf<Pair<DriveItem, String>?>(null) }
    drive.opened?.let { item -> FileSheet(model, item, { drive.opened = null }) { acting = item to it } }
    acting?.let { (item, action) ->
        val close = { acting = null }
        when (action) {
            "rename" -> NameSheet("改名", item.name, "保存", close, item.name) { drive.rename(item, it) }
            "remove" -> ConfirmDialog(spaced("删除", item.name) + "？", if (item.folder) "里面的文件会一起删除，不能恢复。" else "删除后不能恢复。", "删除", close) { drive.remove(item) }
            else -> model.panel.service?.let { service ->
                val copy = action == "copy"
                FolderPicker(model, service.id, item.parent, if (copy) "复制到" else "移动到", if (copy) "复制到这里" else "移动到这里", close, { it != item.parent && it != item.path && !it.startsWith("${item.path}/") }) { target -> drive.move(item, target, copy).also { if (it == null) close() } }
            }
        }
    }
    Transfers.asking?.let { item ->
        ConfirmDialog("${item.error ?: "手机连不上网盘"}，改由服务器转发？", "${item.name} 会先到你的服务器再到手机，用的是服务器的流量。", "转发", { Transfers.asking = null }) {
            Transfers.asking = null
            Transfers.retry(context, item, relay = true)
            null
        }
    }
    val ready = Transfers.ready
    LaunchedEffect(ready) {
        val (item, file) = ready ?: return@LaunchedEffect
        Transfers.ready = null
        if (!openFile(context, file)) model.show("手机上没有能打开 ${item.name} 的应用")
    }
}

private fun openFile(context: Context, file: File): Boolean {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    return try {
        context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, Transfers.mimeOf(file.name)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: ActivityNotFoundException) {
        false
    }
}

/** 一个文件或文件夹能做的事；没有写入权限时只能下载。 */
@Composable
private fun FileSheet(model: AppModel, item: DriveItem, onDismiss: () -> Unit, onAct: (String) -> Unit) = Sheet(if (item.folder) "文件夹" else "文件", onDismiss) {
    val context = LocalContext.current
    val service = model.panel.service?.id ?: return@Sheet
    val note = if (item.folder) placeText(item.parent) else listOf(byteText(item.size.toDouble()), fullTime(item.at)).filter { it.isNotEmpty() }.joinToString(" · ")
    Card(radius = 16.dp) { CardRow(item.name, note, { FileTile(if (item.folder) "folder" else kindOf(item.name), 38.dp) }) }
    if (!item.folder) Card(radius = 16.dp) {
        SettingRow("打开", Glyph.Eye, note = "下载后用手机上的应用打开") {
            onDismiss()
            Transfers.download(context, service, item, view = true)
            model.show("正在下载 ${item.name}")
        }
        Divider()
        SettingRow("存到手机", Glyph.Download, note = "放进“下载”文件夹") {
            onDismiss()
            Transfers.download(context, service, item)
            model.show("开始下载 ${item.name}")
        }
    }
    // 从搜索结果点开的，还不知道能不能改，由服务器判断。
    if (model.panel.drive.folders[item.parent]?.write != false) Card(radius = 16.dp) {
        fun act(action: String): () -> Unit = {
            onDismiss()
            onAct(action)
        }
        SettingRow("改名", Glyph.Edit, onClick = act("rename"))
        Divider()
        SettingRow("移动", Glyph.Swap, onClick = act("move"))
        Divider()
        SettingRow("复制", Glyph.Copy, onClick = act("copy"))
        Divider()
        SettingRow("删除", Glyph.Trash, tint = palette.danger, feel = Feel.HEAVY, onClick = act("remove"))
    }
}

// ---------- 选文件夹 ----------

/** “放在哪里”：最近用过的几个，或另选一个；接了几个网盘时先选是哪一个。 */
@Composable
fun PlaceGroup(model: AppModel, drives: List<HubService>, drive: String, folder: String?, onDrive: (String) -> Unit, onFolder: (String) -> Unit) {
    var picking by rememberSaveable { mutableStateOf(false) }
    val known = remember(drive) { DriveModel.places(model, drive) }
    // 另外选的也列出来，看得到选的是哪一个。
    val shown = (known + listOfNotNull(folder)).distinct()
    if (drives.size > 1) WhichService(drives, drive, onDrive)
    Group("放在哪里") {
        shown.forEachIndexed { index, path ->
            if (index > 0) Divider(60.dp)
            SettingRow(placeText(path), note = if (index == 0 && known.isNotEmpty() && model.store.drivePlaces(drive).isNotEmpty()) "上次存在这里" else null, leading = { FileTile("folder") }, trailing = { Radio(path == folder) }) { onFolder(path) }
        }
        if (shown.isNotEmpty()) Divider(60.dp)
        SettingRow(if (shown.isEmpty()) "选一个文件夹" else "选别的文件夹", Glyph.Folder, tint = palette.control) { picking = true }
    }
    if (picking) FolderPicker(model, drive, folder ?: "/", "放在哪里", "放在这里", { picking = false }) {
        onFolder(it)
        picking = false
        null
    }
}

/** 单选的圆点。 */
@Composable
fun Radio(on: Boolean) = Box(Modifier.size(20.dp).clip(RoundedCornerShape(10.dp)).then(if (on) Modifier.background(palette.switchOn) else Modifier.border(1.5.dp, palette.faint, RoundedCornerShape(10.dp))), Alignment.Center) {
    if (on) Box(Modifier.size(8.dp).clip(RoundedCornerShape(4.dp)).background(Color.White))
}

/** 多选的方框。 */
@Composable
fun Tick(on: Boolean) = Box(Modifier.size(20.dp).clip(RoundedCornerShape(6.dp)).then(if (on) Modifier.background(palette.switchOn) else Modifier.border(1.5.dp, palette.faint, RoundedCornerShape(6.dp))), Alignment.Center) {
    if (on) Glyph(Glyph.Check, 14.dp, tint = Color.White)
}

// ---------- 邮件附件 ----------

/** 邮件里的一个附件。 */
class Part(val id: String, val name: String, val size: Long?)

/**
 * 附件上面的“存到网盘”；没有添加网盘时不出现。
 *
 * [mail] 是收信的模块，[message] 是邮件编号；[sender] 不为空时可以让这个发件人以后的附件都自动存。
 */
@Composable
fun KeepRow(model: AppModel, mail: String, message: String, parts: List<Part>, sender: String? = null) {
    val drives = DriveModel.of(model)
    if (drives.isEmpty() || parts.isEmpty()) return
    var open by rememberSaveable { mutableStateOf(false) }
    SettingRow("存到网盘", Glyph.Folder, go = Go.NEXT) { open = true }
    if (open) KeepSheet(model, drives, mail, message, parts, sender) { open = false }
}

@Composable
private fun KeepSheet(model: AppModel, drives: List<HubService>, mail: String, message: String, parts: List<Part>, sender: String?, onDismiss: () -> Unit) = FormSheet("存到网盘", onDismiss) { busy ->
    var skipped by remember { mutableStateOf(emptySet<String>()) }
    var drive by rememberSaveable { mutableStateOf(drives.first().id) }
    var folder by rememberSaveable { mutableStateOf(DriveModel.places(model, drives.first().id).firstOrNull()) }
    var always by rememberSaveable { mutableStateOf(false) }
    val picked = parts.filter { it.id !in skipped }
    Card(radius = 16.dp) {
        parts.forEachIndexed { index, part ->
            if (index > 0) Divider(14.dp)
            val on = part.id !in skipped
            CardRowTick(part.name, part.size?.let { byteText(it.toDouble()) }.orEmpty(), kindOf(part.name), on) { skipped = if (on) skipped + part.id else skipped - part.id }
        }
    }
    PlaceGroup(model, drives, drive, folder, {
        drive = it
        folder = DriveModel.places(model, it).firstOrNull()
    }) { folder = it }
    if (sender != null) Card(radius = 16.dp) { SwitchRow("以后这个发件人的附件都存这里", always, note = sender) { always = it } }
    val target = folder
    SubmitButton(if (picked.isEmpty() && always) "保存" else "存 ${picked.size} 个文件", enabled = target != null && target != parentOf(target) && (picked.isNotEmpty() || always), busy = busy, onDone = onDismiss) {
        model.panel.drive.keep(drive, target.orEmpty(), mail, message, picked.map { it.id }, sender.takeIf { always })
    }
}

/** 可以勾选的一行。 */
@Composable
fun CardRowTick(title: String, note: String, kind: String, on: Boolean, onClick: () -> Unit) = Box(Modifier.tap(feel = Feel.TICK, role = Role.Checkbox, onClick = onClick).semantics(mergeDescendants = true) { selected = on }) {
    CardRow(title, note, { FileTile(kind) }) { Tick(on) }
}
