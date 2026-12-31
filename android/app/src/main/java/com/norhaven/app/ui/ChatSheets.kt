package com.norhaven.app.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import com.norhaven.app.AppModel
import com.norhaven.app.AssistantModel
import com.norhaven.app.ChatFiles
import com.norhaven.app.DriveModel
import com.norhaven.app.SettingsPage
import com.norhaven.app.data.ChatMode
import com.norhaven.app.data.TalkHead
import com.norhaven.app.data.parentOf
import com.norhaven.app.data.placeText
import com.norhaven.app.data.tokenText
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// ---------- 对话列表 ----------

/** 从左边滑出的对话列表。 */
@Composable
internal fun ChatDrawer(model: AppModel, open: Boolean, onClose: () -> Unit) {
    val slide = remember { Animatable(if (open) 1f else 0f) }
    var mounted by remember { mutableStateOf(open) }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(open) {
        keyboard?.hide()
        if (open) mounted = true
        slide.animateTo(if (open) 1f else 0f, spring(1f, 480f, 0.001f))
        if (!open) mounted = false
    }
    BackHandler(open, onClose)
    if (!open && !mounted) return
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val shade = palette.scrim
        Box(Modifier.fillMaxSize().drawBehind { drawRect(shade, alpha = slide.value) }.pointerInput(Unit) { detectTapGestures { onClose() } }.semantics {
            contentDescription = "关闭对话列表"
            onClick { onClose(); true }
        })
        val wide = minOf(maxWidth * 0.82f, 360.dp)
        Column(
            Modifier.width(wide).fillMaxHeight().offset { IntOffset(((slide.value - 1f) * wide.toPx()).roundToInt(), 0) }
                .clip(RoundedCornerShape(topEnd = 26.dp, bottomEnd = 26.dp)).background(palette.desk).pointerInput(Unit) { detectTapGestures {} }.statusBarsPadding(),
        ) { DrawerContent(model, onClose) }
    }
}

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.DrawerContent(model: AppModel, onClose: () -> Unit) {
    val assistant = model.assistant
    val work = rememberCoroutineScope()
    var word by rememberSaveable { mutableStateOf("") }
    // 看列表时先不动正在看的对话，点了才换。
    var mode by rememberSaveable { mutableStateOf(assistant.mode) }
    var found by remember { mutableStateOf<Set<String>?>(null) }
    LaunchedEffect(word.trim(), assistant.shownHeads.size) {
        found = if (word.isBlank()) null else {
            delay(200)
            assistant.search(word.trim())
        }
    }
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Label("对话", Type.hello.copy(fontSize = 22.sp, lineHeight = 30.sp), Modifier.weight(1f).semantics { heading() })
        RoundButton(Glyph.Compose, "开新对话") {
            assistant.switch(mode)
            assistant.renew()
            onClose()
        }
    }
    Column(Modifier.padding(horizontal = 14.dp), Arrangement.spacedBy(10.dp)) {
        Field(word, { word = it.take(100) }, "搜索", minHeight = 42.dp, leading = Glyph.Search, clearable = true)
        if (assistant.home?.manage != false) Segments(ChatMode.entries.map { it.id to it.label }, mode.id) { mode = ChatMode.of(it) }
    }
    val heads = assistant.shownHeads.filter { it.mode == mode && found?.contains(it.id) != false }
    val list = rememberLazyListState()
    CloseRowOnScroll(list)
    LazyColumn(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 14.dp), list) {
        if (assistant.heads == null) item { Loading() }
        else if (heads.isEmpty()) item { EmptyState(if (word.isBlank()) "还没有对话" else "没有找到", if (word.isBlank()) "对话只加密存在这台手机里" else null) }
        heads.groupBy { period(it) }.forEach { (title, group) ->
            item(title) { Label(title, Type.section, Modifier.padding(start = 6.dp, top = 16.dp, bottom = 6.dp).semantics { heading() }, palette.text3) }
            itemsIndexed(group, { _, it -> it.id }) { _, head ->
                val here = head.id == assistant.talk.id
                SwipeRow("talk-${head.id}", null, SwipeAction(Glyph.Trash, "删除", palette.danger, androidx.compose.ui.graphics.Color.White, Feel.HEAVY, whole = true) { assistant.remove(head) }, Modifier.clip(RoundedCornerShape(15.dp))) { opened, close ->
                    Column(
                        Modifier.fillMaxWidth().background(if (here) palette.card else palette.desk).tap(role = null) {
                            if (opened) close() else work.launch {
                                assistant.openTalk(head)
                                onClose()
                            }
                        }.semantics { selected = here }.padding(horizontal = 12.dp, vertical = 10.dp),
                        Arrangement.spacedBy(2.dp),
                    ) {
                        Label(head.title.ifEmpty { "没有标题" }, Type.row)
                        Label("${head.turns} 轮，${tokenText(head.tokens.toLong())} token", Type.facts.digits, color = palette.text3)
                    }
                }
            }
        }
        item { Box(Modifier.height(12.dp)) }
    }
    Card(Modifier.padding(horizontal = 14.dp).aboveEdge(), 16.dp) { SettingRow("AI 助手设置", Glyph.Gear) { model.openSettings(SettingsPage.ASSISTANT) } }
}

private fun period(head: TalkHead): String {
    val day = head.at.atZone(ZoneId.systemDefault()).toLocalDate()
    val today = LocalDate.now()
    return if (!day.isBefore(today)) "今天" else if (day.isAfter(today.minusDays(7))) "最近 7 天" else "更早"
}

// ---------- 换模型 ----------

/** 从列表里选一个模型；[onPick] 返回失败原因，为空时关上。 */
@Composable
internal fun ModelPicker(assistant: AssistantModel, current: String, note: String, onDismiss: () -> Unit, onPick: suspend (String) -> String?) = Sheet("换个模型", onDismiss) {
    val work = rememberCoroutineScope()
    var word by rememberSaveable { mutableStateOf("") }
    var trying by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { if (assistant.models == null) error = assistant.loadModels() }
    val home = assistant.home
    val usual = listOfNotNull(home?.model, home?.manageModel).filter { it.isNotEmpty() }
    val names = assistant.models
    // 正在用的和平时用的排在前面，列表里没有也能选。
    val all = (listOf(current) + usual + names.orEmpty()).filter { it.isNotEmpty() }.distinct()
    val shown = all.filter { it.contains(word.trim(), true) }
    Column(Modifier.imePadding(), Arrangement.spacedBy(10.dp)) {
        if (all.size > 8) Field(word, { word = it }, "搜索 ${all.size} 个模型", minHeight = 42.dp, leading = Glyph.Search, clearable = true)
        error?.let { Label(it, Type.facts, Modifier.padding(horizontal = 6.dp), palette.danger, lines = 4) }
        if (shown.isEmpty()) EmptyState("没有找到") else Card(radius = 16.dp) {
            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                itemsIndexed(shown, { _, it -> it }) { index, name ->
                    if (index > 0) Divider(14.dp)
                    Box(Modifier.tap(feel = Feel.TICK, role = Role.RadioButton, enabled = trying == null) {
                        work.launch {
                            trying = name
                            error = onPick(name)
                            trying = null
                            if (error == null) onDismiss()
                        }
                    }.semantics(mergeDescendants = true) { selected = name == current }) {
                        val tools = home?.tools?.get(name)
                        CardRow(name, if (trying == name) "正在试能不能用" else if (assistant.mode == ChatMode.NORHAVEN && tools == false) "只能聊天" else if (name in usual) "常用" else "") {
                            if (trying == name) CircularProgressIndicator(Modifier.width(18.dp).height(18.dp), palette.text3, 2.dp) else Radio(name == current)
                        }
                    }
                }
                if (names == null && error == null) item { Loading() }
            }
        }
        Label(note, Type.facts, Modifier.padding(horizontal = 6.dp), palette.text3, lines = 3)
    }
}

// ---------- 添加图片和文件 ----------

/** 拍照、相册、文件和网盘；没有添加网盘时不出现。 */
@Composable
internal fun AddSheet(model: AppModel, onDismiss: () -> Unit) {
    val assistant = model.assistant
    val context = LocalContext.current
    var browsing by rememberSaveable { mutableStateOf(false) }
    // 拍照时 App 可能被系统关掉，回来还要知道照片在哪。
    var photo by rememberSaveable { mutableStateOf<String?>(null) }
    fun add(uris: List<Uri>) {
        if (uris.isEmpty()) return
        assistant.attach(uris)
        onDismiss()
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { taken -> photo?.takeIf { taken }?.let { add(listOf(it.toUri())) } }
    val pictures = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(ChatFiles.MOST)) { add(it) }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { add(it) }
    val drives = DriveModel.of(model)
    fun launch(missing: String, start: () -> Unit) = runCatching(start).onFailure { model.show(missing) }
    if (browsing) DriveFilePicker(model, onDismiss) else Sheet("添加", onDismiss) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            AddTile("拍照", Glyph.Camera, Modifier.weight(1f)) {
                launch("手机上没有能拍照的应用") {
                    val target = ChatFiles.photo(context)
                    photo = target.toString()
                    camera.launch(target)
                }
            }
            AddTile("相册", Glyph.Picture, Modifier.weight(1f)) { launch("手机上没有相册") { pictures.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) } }
            AddTile("文件", Glyph.File, Modifier.weight(1f)) { launch("手机上没有能选文件的应用") { files.launch(arrayOf("*/*")) } }
            if (drives.isNotEmpty()) AddTile("网盘", Glyph.Folder, Modifier.weight(1f)) { browsing = true }
        }
        Label("图片、PDF、表格、文档、代码和文本，一次最多 ${ChatFiles.MOST} 个。", Type.facts, Modifier.padding(horizontal = 6.dp, vertical = 4.dp), palette.text3, lines = 2)
    }
}

@Composable
private fun AddTile(name: String, icon: ImageVector, modifier: Modifier, onClick: () -> Unit) {
    val press = rememberPress(0.96f)
    Column(modifier.then(press.shrink).tap(press, shade = false, onClick = onClick), Arrangement.spacedBy(8.dp), Alignment.CenterHorizontally) {
        Box(Modifier.fillMaxWidth().height(68.dp).raised(RoundedCornerShape(16.dp)), Alignment.Center) { Glyph(icon, 22.dp, tint = palette.text) }
        Label(name, Type.value)
    }
}

/** 一层一层点开网盘，点文件就加上。 */
@Composable
private fun DriveFilePicker(model: AppModel, onDismiss: () -> Unit) = Sheet("从网盘选", onDismiss) {
    val drives = DriveModel.of(model)
    if (drives.isEmpty()) return@Sheet EmptyState("网盘用不了", "先到模块里检查网盘的登录。")
    var drive by rememberSaveable { mutableStateOf(drives.first().id) }
    var path by rememberSaveable(drive) { mutableStateOf(model.store.driveFolder(drive) ?: "/") }
    var tries by remember { mutableStateOf(0) }
    val load = rememberFolder(model, drive, path, tries)
    if (drives.size > 1) WhichService(drives, drive) { drive = it }
    Card(radius = 16.dp) { SettingRow(placeText(path), Glyph.Folder, trailing = { if (path != "/") TextAction("上一级") { path = parentOf(path) } }) }
    Card(radius = 16.dp) {
        val inside = load.first?.items.orEmpty().sortedWith(compareBy({ !it.folder }, { it.name.lowercase() }))
        LazyColumn(Modifier.fillMaxWidth().height(380.dp)) {
            if (load.first == null) item { load.second?.let { EmptyState("打不开这个文件夹", it, "重试") { tries++ } } ?: Loading() }
            else if (inside.isEmpty()) item { EmptyState("这里是空的") }
            itemsIndexed(inside, { _, it -> it.path }) { index, item ->
                if (index > 0) Divider(60.dp)
                if (item.folder) DriveRow(item, "") { path = item.path } else DriveRow(item, menu = false) {
                    model.assistant.attach(drive, item)
                    onDismiss()
                }
            }
        }
    }
}
