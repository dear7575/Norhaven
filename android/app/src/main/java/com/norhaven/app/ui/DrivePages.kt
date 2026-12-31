package com.norhaven.app.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.norhaven.app.AppModel
import com.norhaven.app.Spot
import com.norhaven.app.Tab
import com.norhaven.app.Transfer
import com.norhaven.app.TransferState
import com.norhaven.app.Transfers
import com.norhaven.app.data.DriveFolder
import com.norhaven.app.data.DriveItem
import com.norhaven.app.data.MailSave
import com.norhaven.app.data.byteText
import com.norhaven.app.data.folder
import com.norhaven.app.data.nameOf
import com.norhaven.app.data.parentOf
import com.norhaven.app.data.placeText
import com.norhaven.app.data.shortTime
import com.norhaven.app.data.spaced
import com.norhaven.app.data.usageText
import com.norhaven.app.data.within
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

/** 按种类分的图标和颜色。 */
private fun fileLook(kind: String) = when (kind) {
    "folder" -> Glyph.Folder to Hue.BLUE
    "pdf" -> Glyph.File to Hue.RED
    "image" -> Glyph.Picture to Hue.PURPLE
    "video" -> Glyph.Play to Hue.AMBER
    "audio" -> Glyph.Sound to Hue.TEAL
    else -> Glyph.File to Hue.GRAY
}

/** 只知道文件名时，按后缀猜种类。 */
fun kindOf(name: String): String = if (name.endsWith(".pdf", ignoreCase = true)) "pdf" else Transfers.mimeOf(name).substringBefore('/').takeIf { it in setOf("image", "video", "audio") } ?: "file"

@Composable
fun FileTile(kind: String, size: Dp = 34.dp) = fileLook(kind).let { (icon, hue) -> IconTile(icon, hue, size) }

private fun itemNote(item: DriveItem) = listOf(shortTime(item.at), if (item.folder) "" else byteText(item.size.toDouble())).filter { it.isNotEmpty() }.joinToString("，")

/** 一个文件或文件夹；[note] 默认写修改时间和大小，[menu] 表示点文件会打开菜单。 */
@Composable
fun DriveRow(item: DriveItem, note: String = itemNote(item), menu: Boolean = true, onClick: () -> Unit) =
    CardRow(item.name, note, { FileTile(if (item.kind == "text" || item.kind == "file") kindOf(item.name) else item.kind) }, onClick = onClick) { if (item.folder || menu) Glyph(if (item.folder) Glyph.Forward else Glyph.Down, 16.dp, tint = palette.faint) }

private val SORTS = listOf(FilterOption("recent", "最近修改"), FilterOption("name", "名称"), FilterOption("size", "大小"))

// ---------- 底栏上的页面 ----------

/** 各个存储，以及上次打开的文件夹。 */
@Composable
fun DrivePage(root: Root) {
    val model = root.model
    val panel = model.panel
    val drive = panel.drive
    // 传好以后就能看到。
    LaunchedEffect(Transfers.finished) { if (Transfers.finished > 0) drive.load() }
    LaunchedEffect(drive.keyword) {
        if (drive.keyword.isNotBlank()) delay(350)
        drive.search()
    }
    RootPage(root) {
        val top = drive.root
        if (!state(top != null, drive.errors["/"], panel) || top == null) return@RootPage
        if (drive.keyword.isNotBlank()) {
            val found = drive.found
            if (found == null) item(key = "busy") { Loading() }
            else if (found.isEmpty()) item(key = "none") { EmptyState(if (drive.searchError != null) "没有搜成" else "没有找到", drive.searchError) }
            else cardItems(found, { "found-${it.path}" }) { item -> DriveRow(item, placeText(item.parent)) { drive.open(item) } }
            return@RootPage
        }
        item(key = "head") {
            Headline("网盘") { FactLine((if (top.mounts) "${top.items.size} 个存储" else "${top.items.size} 项") to palette.text3, "OpenList" to palette.text3) }
            if (top.mounts && top.items.isNotEmpty()) InCard { Storages(top.items) { panel.go("list", it.path) } }
        }
        if (top.items.isEmpty()) item(key = "empty") { EmptyState(if (top.mounts) "还没有存储" else "这里是空的", if (top.mounts) "先在 OpenList 的后台添加存储。" else null) }
        val sending = Transfers.items.filter { it.service == panel.service?.id && it.live }
        if (sending.isNotEmpty()) item(key = "sending") { InCard { Sending(sending) { model.tab = Tab.TRANSFERS } } }
        val path = if (top.mounts) drive.last else "/"
        if (path != null && top.items.isNotEmpty()) folderItems(model, path, if (top.mounts) placeText(path) else "全部文件")
    }
}

/** 几个存储并排，知道容量的画出用了多少。 */
@Composable
private fun Storages(items: List<DriveItem>, onOpen: (DriveItem) -> Unit) = Column(Modifier.padding(horizontal = 6.dp, vertical = 8.dp)) {
    val hues = listOf(Hue.BLUE, Hue.TEAL, Hue.PURPLE, Hue.GREEN, Hue.AMBER)
    items.withIndex().chunked(3).forEach { row ->
        Row {
            row.forEach { (index, item) ->
                Column(Modifier.weight(1f).tap(role = null) { onOpen(item) }.semantics(mergeDescendants = true) {}.padding(horizontal = 6.dp, vertical = 8.dp), Arrangement.spacedBy(3.dp), Alignment.CenterHorizontally) {
                    IconTile(Glyph.Folder, hues[index % hues.size], 34.dp)
                    Spacer(Modifier.height(3.dp))
                    Label(item.name, Type.row, align = TextAlign.Center)
                    val used = item.used
                    val total = item.total
                    if (used != null && total != null && total > 0) {
                        Label(usageText(used, total), Type.facts.digits, color = palette.text3)
                        Box(Modifier.padding(horizontal = 10.dp, vertical = 3.dp)) { UsageBar(used.toDouble() / total, 3.dp) }
                    }
                }
            }
            repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}

/** 总览上的一个存储。 */
@Composable
fun StorageLine(item: DriveItem, onClick: () -> Unit) {
    val used = item.used
    val total = item.total?.takeIf { it > 0 }
    Column(Modifier.fillMaxWidth().tap(role = null, onClick = onClick).semantics(mergeDescendants = true) {}.padding(horizontal = 14.dp, vertical = 10.dp), Arrangement.spacedBy(7.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Label(item.name, Type.row, Modifier.weight(1f))
            if (used != null && total != null) Label(usageText(used, total), Type.facts.digits, color = palette.text3)
        }
        if (used != null && total != null) UsageBar(used.toDouble() / total, 4.dp)
    }
}

@Composable
private fun Sending(live: List<Transfer>, onOpen: () -> Unit) {
    val now = live.lastOrNull { it.state != TransferState.WAITING } ?: live.last()
    CardHead(if (now.up) "正在上传" else "正在下载", if (live.size > 1) "还有 ${live.size - 1} 个" else "", onClick = onOpen)
    Divider(14.dp)
    TransferRow(now)
}

/** 文件夹里的内容，分成标题和一行一行的文件。 */
private fun LazyListScope.folderItems(model: AppModel, path: String, title: String?) {
    val drive = model.panel.drive
    val folder = drive.folders[path]
    val error = drive.errors[path]
    item(key = "bar") { FilterBar(title ?: "${folder?.items?.size ?: 0} 项", listOf(FilterGroup("排序", SORTS, drive.sort, sort = true) { drive.sortBy(it) })) }
    if (error != null) item(key = "wrong") { if (folder == null) EmptyState("打不开这个文件夹", error, "重试", model.panel::reload) else Label(error, Type.facts, Modifier.padding(start = 22.dp, end = 22.dp, bottom = 8.dp), palette.danger, lines = 3) }
    if (folder == null) {
        if (error == null) item(key = "busy") { Loading() }
        return
    }
    if (folder.items.isEmpty()) item(key = "none") { EmptyState("这里是空的", if (folder.write) "点加号上传。" else null) }
    cardItems(drive.sorted(folder.items), { "file-${it.name}" }) { item -> DriveRow(item) { drive.open(item) } }
}

/** 正在传的和传过的。 */
@Composable
fun TransfersPage(root: Root) {
    val model = root.model
    val context = LocalContext.current
    RootPage(root) {
        val mine = Transfers.items.filter { it.service == model.panel.service?.id }
        val live = mine.filter { it.live }.asReversed()
        val over = mine.filter { !it.live }
        val failed = over.count { it.state == TransferState.FAILED }
        item(key = "head") {
            Headline(if (live.isNotEmpty()) "正在传 ${live.size} 个" else "传输") {
                FactLine(if (failed > 0) "$failed 个没有传成" to palette.danger else (if (mine.isEmpty()) "现在没有" else if (over.isEmpty()) "离开 App 也会接着传" else "传完 ${over.size} 个") to palette.text3)
            }
        }
        if (mine.isEmpty()) {
            item(key = "none") { EmptyState("还没有传过文件", "上传和下载的进度显示在这里。") }
            return@RootPage
        }
        cardItems(live, { "live-${it.id}" }) { TransferRow(it) }
        if (over.isNotEmpty()) {
            item(key = "over") { SectionBar("最近", action = "清空") { Transfers.tidy() } }
            cardItems(over, { "over-${it.id}" }) { item ->
                val bad = item.state == TransferState.FAILED
                CardRow(item.name, if (bad) item.error.orEmpty() else listOf(if (item.up) "已上传到 ${placeText(item.folder)}" else if (item.view) "已打开" else "已存到手机的“下载”", item.size?.let { byteText(it.toDouble()) }).filterNotNull().joinToString("，"), { FileTile(kindOf(item.name)) }) {
                    if (bad) AppButton(if (item.canRelay) "换个方式" else "重试", compact = true, description = spaced("重试", item.name)) { if (item.canRelay) Transfers.asking = item else Transfers.retry(context, item) }
                    else Glyph(Glyph.Check, 16.dp, "已完成", palette.good)
                }
            }
        }
    }
}

@Composable
private fun TransferRow(item: Transfer) = Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp, top = 9.dp, bottom = 9.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
    FileTile(kindOf(item.name))
    Column(Modifier.weight(1f), Arrangement.spacedBy(3.dp)) {
        Label(item.name, Type.row)
        val size = item.size
        val text = when (item.state) {
            TransferState.WAITING -> "等待中${size?.let { "，${byteText(it.toDouble())}" }.orEmpty()}"
            TransferState.CLOUD -> "正在存进网盘 ${percent(item.cloud)}"
            else -> if (size != null) usageText(item.done, size) else byteText(item.done.toDouble())
        }
        Label(text, Type.facts.digits, color = palette.text3)
        if (item.state != TransferState.WAITING) ProgressBar(item.share, 3.dp)
    }
    RoundButton(Glyph.Close, "取消 ${item.name}") { Transfers.cancel(item) }
}

@Composable
fun DriveSettings(root: Root) {
    val model = root.model
    val drive = model.panel.drive
    LaunchedEffect(model.panel.service?.id) { drive.loadSaves() }
    RootPage(root) {
        block(8.dp) { ModuleHead(model, model.module) }
        if (model.module.enabled) block {
            Group("邮件附件") {
                SettingRow("自动存附件的发件人", Glyph.Mail, value = drive.saves?.let { if (it.isEmpty()) "没有" else "${it.size} 个" }, go = Go.NEXT) { model.panel.go("saves") }
            }
        }
        serviceGroups(model, model.module)
    }
}

// ---------- 下级页面 ----------

@Composable
fun DriveSpot(model: AppModel, spot: Spot) {
    val back = model.panel::back
    if (spot.page == "saves") SavesPage(model, back) else FolderPage(model, spot.id ?: "/", back)
}

@Composable
private fun FolderPage(model: AppModel, path: String, onBack: () -> Unit) {
    val panel = model.panel
    val drive = panel.drive
    val work = rememberCoroutineScope()
    var adding by rememberSaveable { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    LaunchedEffect(path, panel.version, Transfers.finished) {
        drive.read(path)
        if (drive.errors[path] == null) drive.visit(path)
    }
    val folder = drive.folders[path]
    PageFrame(nameOf(path), onBack, action = {
        Row {
            RoundButton(Glyph.Sync, if (reading) "正在刷新" else "刷新", enabled = !reading) {
                work.launch {
                    reading = true
                    drive.read(path, fresh = true)
                    reading = false
                }
            }
            if (folder?.write == true) RoundButton(Glyph.Plus, "上传或新建") { adding = true }
        }
    }) {
        folderItems(model, path, placeText(path))
        // 存储本身不能改名或删除，要在 OpenList 的后台里改。
        if (folder?.write == true && drive.mounts.none { it.path == path }) block {
            Card { SettingRow("改名、移动或删除这个文件夹", Glyph.Folder, go = Go.NEXT) { drive.opened = DriveItem(nameOf(path), parentOf(path), true, 0, null, "folder") } }
        }
    }
    if (adding) UploadSheet(model, path) { adding = false }
}

@Composable
private fun SavesPage(model: AppModel, onBack: () -> Unit) {
    val drive = model.panel.drive
    var removing by remember { mutableStateOf<MailSave?>(null) }
    LaunchedEffect(Unit) { drive.loadSaves() }
    PageFrame("自动存附件", onBack) {
        val saves = drive.saves
        if (saves == null) {
            item { Loading() }
            return@PageFrame
        }
        if (saves.isEmpty()) {
            item { EmptyState("还没有发件人", "在 Mailpit 收到的邮件里点“存到网盘”，打开“以后这个发件人的附件都存这里”。") }
            return@PageFrame
        }
        cardItems(saves, { it.id }, 14.dp) { save ->
            CardRow(save.sender, "存到 ${placeText(save.folder)}") { RoundButton(Glyph.Trash, "移除 ${save.sender}") { removing = save } }
        }
    }
    removing?.let { save -> ConfirmDialog("不再自动存？", "${save.sender} 以后的附件不再存进网盘，已经存了的不动。", "移除", { removing = null }) { drive.removeSave(save) } }
}

// ---------- 面板 ----------

/** 往 [folder] 里放东西；从手机选好就开始传。 */
@Composable
fun UploadSheet(model: AppModel, folder: String, onDismiss: () -> Unit) {
    var target by rememberSaveable { mutableStateOf(folder) }
    var picking by rememberSaveable { mutableStateOf(false) }
    var naming by rememberSaveable { mutableStateOf(false) }
    fun send(uris: List<Uri>) {
        if (uris.isEmpty()) return
        model.panel.drive.upload(target, uris)
        model.show("开始上传 ${uris.size} 个文件")
        onDismiss()
    }
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { send(it) }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { send(it) }
    Sheet("上传或新建", onDismiss) {
        Card(radius = 16.dp) { SettingRow("放到", Glyph.Folder, value = placeText(target), go = Go.NEXT) { picking = true } }
        Card(radius = 16.dp) {
            fun launch(start: () -> Unit) = runCatching(start).onFailure { model.show("手机上没有能选文件的应用") }
            SettingRow("照片和视频", Glyph.Picture, go = Go.NEXT) { launch { photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) } }
            Divider()
            SettingRow("文件", Glyph.File, go = Go.NEXT) { launch { files.launch(arrayOf("*/*")) } }
            Divider()
            SettingRow("新建文件夹", Glyph.Folder, go = Go.NEXT) { naming = true }
        }
    }
    if (picking) model.panel.service?.let { service -> FolderPicker(model, service.id, target, "放到哪里", "放在这里", { picking = false }) { target = it; picking = false; null } }
    if (naming) NameSheet("新建文件夹", "", "新建", { naming = false }, "例如 备份") { name -> model.panel.drive.makeFolder(target, name).also { if (it == null) onDismiss() } }
}

/** 一层一层点开，选一个文件夹；[fits] 判断能不能选这一个，[onPick] 返回失败原因，为空时关上。 */
@Composable
fun FolderPicker(model: AppModel, service: String, start: String, title: String, action: String, onDismiss: () -> Unit, fits: (String) -> Boolean = { true }, onPick: suspend (String) -> String?) = Sheet(title, onDismiss) {
    var path by rememberSaveable { mutableStateOf(start) }
    var naming by remember { mutableStateOf(false) }
    var tries by remember { mutableStateOf(0) }
    val load = rememberFolder(model, service, path, tries)
    val folder = load.first
    Card(radius = 16.dp) {
        SettingRow(placeText(path), Glyph.Folder, trailing = { if (path != "/") TextAction("上一级") { path = parentOf(path) } })
    }
    Card(radius = 16.dp) {
        val inside = folder?.items.orEmpty().filter { it.folder }.sortedBy { it.name.lowercase() }
        LazyColumn(Modifier.fillMaxWidth().height(300.dp)) {
            if (folder == null) item { load.second?.let { EmptyState("打不开这个文件夹", it, "重试") { tries++ } } ?: Loading() }
            else if (inside.isEmpty()) item { EmptyState("里面没有别的文件夹") }
            items(inside.size, { inside[it].name }) { index ->
                if (index > 0) Divider(60.dp)
                DriveRow(inside[index], "") { path = inside[index].path }
            }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        val able = folder != null && folder.write
        AppButton("新建文件夹", kind = ButtonKind.PLAIN, enabled = able) { naming = true }
        Box(Modifier.weight(1f)) { SubmitButton(action, enabled = able && fits(path)) { onPick(path) } }
    }
    if (naming) NameSheet("新建文件夹", "", "新建", { naming = false }, "例如 备份") { name ->
        model.action { api ->
            val made = within(path, name.trim())
            api.outside(service, "POST", "mkdir", JSONObject().put("path", made))
            path = made
        }
    }
}

@Composable
internal fun rememberFolder(model: AppModel, service: String, path: String, tries: Int): Pair<DriveFolder?, String?> {
    var found by remember(path, tries) { mutableStateOf<Pair<DriveFolder?, String?>>(null to null) }
    LaunchedEffect(service, path, tries) {
        var read: DriveFolder? = null
        val failed = model.action { api -> read = api.folder(service, path) }
        found = read to failed
    }
    return found
}
