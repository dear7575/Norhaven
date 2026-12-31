package com.norhaven.app.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.SizeF
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.norhaven.app.AppModel
import com.norhaven.app.R
import com.norhaven.app.data.spaced
import com.norhaven.app.widget.Photo
import com.norhaven.app.widget.Pick
import com.norhaven.app.widget.PickOption
import com.norhaven.app.widget.Picks
import com.norhaven.app.widget.QuickAction
import com.norhaven.app.widget.Skin
import com.norhaven.app.widget.Snapshot
import com.norhaven.app.widget.WidgetKind
import com.norhaven.app.widget.WidgetViews
import com.norhaven.app.widget.Widgets
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/** 桌面组件：背景、已放上的显示什么、添加到桌面，以及是否隐藏内容。 */
@Composable
internal fun WidgetPage(model: AppModel, onBack: () -> Unit) {
    val context = LocalContext.current
    // 去桌面加了或移走了组件，回来时重新看一遍。
    var placed by remember { mutableStateOf(emptyList<Pair<WidgetKind, Int>>()) }
    fun look() {
        placed = WidgetKind.entries.filter { it.choose }.flatMap { kind -> Widgets.ids(context, kind).map { kind to it } }
    }
    LifecycleResumeEffect(Unit) {
        look()
        onPauseOrDispose {}
    }
    var adding by remember { mutableStateOf<WidgetKind?>(null) }
    var stuck by rememberSaveable { mutableStateOf(false) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(adding) {
        val kind = adding ?: return@LaunchedEffect
        when (askToAdd(context, kind, lifecycle)) {
            true -> {
                look()
                model.show(spaced("已添加", "${kind.label}组件"))
            }
            false -> stuck = true
            null -> Unit
        }
        adding = null
    }
    var choosing by remember { mutableStateOf<Pair<WidgetKind, Int>?>(null) }
    PageFrame("桌面组件", onBack) {
        block(14.dp) { SkinGroup(model.widgetSkin.usable(context), model::hangPhoto, model::framePhoto, model::dressWidgets) }
        if (placed.isNotEmpty()) block {
            Group("已放到桌面的", "选好显示哪个节点、订阅或按钮。") {
                val shot = remember(choosing, placed) { model.store.widgets?.let(Snapshot::of) }
                placed.forEachIndexed { index, (kind, id) ->
                    if (index > 0) Divider(54.dp)
                    val same = placed.filter { it.first == kind }
                    TileRow(if (same.size > 1) "${kind.label} ${same.indexOf(kind to id) + 1}" else kind.label, chosenText(Widgets.picks(context, id), shot), { KindIcon(kind) }, "") { choosing = kind to id }
                }
            }
        }
        block {
            val direct = remember { Widgets.canAdd(context) }
            Group("添加到桌面", "只列出你添加了的模块。" + if (direct) "也可以长按桌面空白处，从组件列表里添加。" else BY_HAND) {
                model.widgets.forEachIndexed { index, kind ->
                    if (index > 0) Divider(54.dp)
                    CardRow(kind.label, "${kind.note} · ${kind.size}", { KindIcon(kind) }) {
                        if (direct) AppButton("添加", compact = true, enabled = adding == null, description = "添加${kind.label}组件") { adding = kind }
                    }
                }
            }
        }
        block { Group(note = "打开后邮件、通知、验证码和续费只显示数量，点开 App 再看。") { SwitchRow("隐藏内容", model.widgetPrivate, Glyph.Eye) { model.hideWidgets(it) } } }
    }
    if (stuck) FormSheet("桌面没有加上", { stuck = false }) {
        fun open(intent: Intent) {
            stuck = false
            runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.onFailure { model.show("打不开，请自己到桌面或系统设置里操作") }
        }
        Label("有些手机的桌面不让 App 直接添加组件。可以自己添加：", Type.body, color = palette.text2, lines = 3)
        Card(radius = 16.dp, padding = PaddingValues(14.dp)) { Label(BY_HAND + if (XIAOMI) "小米手机要先点“安卓小部件”。" else "", Type.body, lines = 5) }
        AppButton("去桌面", Modifier.fillMaxWidth(), ButtonKind.SOLID) { open(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)) }
        Label("或者在应用的权限里允许“桌面快捷方式”（有的手机没有这一项），再回来点一次“添加”。", Type.facts, color = palette.text3, lines = 3)
        AppButton("打开应用设置", Modifier.fillMaxWidth(), ButtonKind.PLAIN) { open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))) }
    }
    choosing?.let { (kind, id) ->
        Sheet(kind.label, { choosing = null }) {
            WidgetPicker(kind, id, Modifier.weight(1f, fill = false)) { choosing = null }
        }
    }
}

private const val BY_HAND = "长按桌面空白处，打开组件列表，找到 Norhaven。"
private val XIAOMI get() = Build.MANUFACTURER.equals("xiaomi", ignoreCase = true)

/**
 * 请桌面添加一个组件，看它有没有真的放上去：真是放好了，假是桌面没有反应，空是弹出过确认但没有放。
 * 桌面弹出确认时，App 会退到后面，等用户处理完回来再看。
 */
private suspend fun askToAdd(context: Context, kind: WidgetKind, lifecycle: Lifecycle): Boolean? {
    val before = Widgets.ids(context, kind).size
    if (!Widgets.add(context, kind)) return false
    var asked = false
    var left = 2_000L
    while (left > 0) {
        delay(100)
        left -= 100
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
            asked = true
            left = 1_000
        }
        if (Widgets.ids(context, kind).size > before) return true
    }
    return if (asked) null else false
}

@Composable
private fun KindIcon(kind: WidgetKind) = if (kind == WidgetKind.BOARD) BrandMark(28.dp) else Box(Modifier.size(28.dp), Alignment.Center) { Icon(painterResource(kind.icon), null, Modifier.size(20.dp), if (kind == WidgetKind.CODE) palette.accent else palette.control) }

private fun chosenText(picks: List<Pick>, shot: Snapshot?): String {
    val names = picks.mapNotNull { pick ->
        QuickAction.entries.firstOrNull { it.name == pick.key }?.label ?: pick.name.ifEmpty { null }
            ?: shot?.nodes?.list?.firstOrNull { it.key == pick.key }?.name ?: shot?.flows?.firstOrNull { it.key == pick.key }?.name
    }
    return names.joinToString("、").ifEmpty { if (picks.isEmpty()) "还没有选，按默认显示" else "已选 ${picks.size} 个" }
}

// ---------- 背景 ----------

@Composable
private fun SkinGroup(skin: Skin, onPhoto: (Uri) -> Unit, onFrame: (Skin) -> Unit, onChange: (Skin) -> Unit) = Group("背景", if (skin.pictured) "图片只存在这台手机里。" else null) {
    val context = LocalContext.current
    val album = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> uri?.let(onPhoto) }
    val pick = { album.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
    // 滑动时只改预览，松手才保存并重画桌面上的组件。
    var clear by remember(skin.clear) { mutableIntStateOf(skin.clear) }
    val shown = skin.copy(clear = clear)
    SkinPreview(shown)
    Box(Modifier.padding(14.dp)) { Segments(Skin.Back.entries.map { it.name to it.label }, skin.back.name) { onChange(skin.turn(Skin.Back.valueOf(it))) } }
    Divider(14.dp)
    if (skin.back == Skin.Back.FLOW) {
        // 还没有图片时先去选一张，没有选就不变。
        SwitchRow("使用图片", skin.image, Glyph.Picture) { on -> if (!on || Photo.has(context, skin.photo)) onChange(skin.picture(on)) else pick() }
        Divider(48.dp)
        if (skin.image) {
            SettingRow("调整区域", Glyph.Crop, go = Go.NEXT) { onFrame(skin) }
            Divider(48.dp)
            SettingRow("换一张图片", Glyph.Sync, go = Go.NEXT, onClick = pick)
            Divider(48.dp)
        }
    }
    val shades = shown.shades.map { (shade, label) -> shade.name to label }
    val words = skin.back == Skin.Back.NONE || skin.pictured
    ChooseRow(if (words) "文字颜色" else "颜色", shades, skin.shade.name.takeIf { now -> shades.any { it.first == now } } ?: shades.first().first, Glyph.Moon) { onChange(skin.copy(shade = Skin.Shade.valueOf(it))) }
    if (skin.back == Skin.Back.GLASS) {
        Divider(48.dp)
        SlideRow("透明程度", clear, Skin.CLEAR, Glyph.Layers, "太透明时，字可能看不清".takeIf { shown.thin }, { clear = it }) { onChange(skin.copy(clear = clear)) }
    }
}

/** 用示例内容画两个组件，下面垫一张示意的壁纸。 */
@Composable
private fun SkinPreview(skin: Skin) {
    val context = LocalContext.current
    val config = LocalConfiguration.current
    val shot = remember { Snapshot.sample() }
    val wall = Brush.linearGradient(listOf(Color(0xFFE9A36B), Color(0xFF7D9DB5), Color(0xFF2F5473), Color(0xFF6E8F7A)))
    // 只是透明程度变了时不用重画，改底色就行，滑动才跟手。
    val base = skin.copy(clear = if (skin.thin) Skin.CLEAR.last else Skin.CLEAR.first)
    Row(Modifier.fillMaxWidth().background(wall).padding(14.dp).clearAndSetSemantics {}, Arrangement.spacedBy(12.dp)) {
        listOf(WidgetKind.TREND, WidgetKind.NOTICES).forEach { kind ->
            BoxWithConstraints(Modifier.weight(1f).height(158.dp)) {
                val size = SizeF(maxWidth.value, maxHeight.value)
                AndroidView(::FrameLayout, Modifier.fillMaxSize()) { box ->
                    val drawn = Triple(base, config, size)
                    if (box.tag == drawn) return@AndroidView box.dim(skin)
                    box.tag = drawn
                    box.removeAllViews()
                    val views = WidgetViews(context, shot, signedIn = true, ignored = emptySet(), hidden = false, skin = skin)
                    // 只是示意，点了没有反应。
                    box.addView(views.of(kind, size = size).apply(context, box).also { it.isEnabled = config.uiMode < 0 }, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
                }
            }
        }
    }
}

private fun FrameLayout.dim(skin: Skin) {
    findViewById<ImageView>(R.id.fill)?.imageAlpha = skin.alpha
}

// ---------- 选显示什么 ----------

/** 选组件 [id] 显示哪些；设置里和桌面上长按组件时共用。 */
@Composable
fun WidgetPicker(kind: WidgetKind, id: Int, modifier: Modifier = Modifier, onDone: () -> Unit) = Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(14.dp)) {
    val context = LocalContext.current
    val load = rememberLoad(kind) { Picks.options(context, kind) }
    val options = load.data
    if (options == null) {
        EmptyState(if (load.error == null) "正在读取" else "没有读到", load.error, if (load.error == null) null else "重试", load::again)
        return@Column
    }
    if (options.isEmpty()) {
        EmptyState("还没有可以选的")
        return@Column
    }
    fun save(picks: List<Pick>) {
        Widgets.choose(context, id, picks)
        onDone()
    }
    // 已经删掉的不再算进去。
    val before = remember(options) {
        val known = Widgets.picks(context, id).filter { pick -> options.any { it.key == pick.key } }
        if (known.isEmpty() && kind == WidgetKind.ACTIONS) QuickAction.entries.filter { one -> options.any { it.key == one.name } }.take(kind.most).map { Pick(it.name) } else known
    }
    if (kind.most == 1) {
        Card(modifier, 16.dp) {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                options.forEachIndexed { index, option ->
                    if (index > 0) Divider(14.dp)
                    ChoiceRow(option.title, option.note.ifEmpty { null }, null, before.firstOrNull()?.key == option.key) { save(listOf(Pick(option.key))) }
                }
            }
        }
        return@Column
    }
    var picks by rememberSaveable(before, stateSaver = androidx.compose.runtime.saveable.Saver({ Pick.save(it) }, { Pick.of(it) })) { mutableStateOf(before) }
    Label(if (kind == WidgetKind.TREND) "按选的顺序显示，最多 ${kind.most} 个。小的放得下 3 个，拉大能看到更多。" else "按选的顺序排，最多 ${kind.most} 个。", Type.facts, Modifier.padding(horizontal = 6.dp), palette.text3, lines = 2)
    Card(modifier, 16.dp) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            options.forEachIndexed { index, option ->
                if (index > 0) Divider(14.dp)
                val order = picks.indexOfFirst { it.key == option.key }
                OrderRow(option, order, order >= 0 || picks.size < kind.most) {
                    picks = if (order >= 0) picks.filter { it.key != option.key } else picks + Pick(option.key, name = if (option.key.startsWith(QuickAction.SCRIPT)) option.title else "")
                }
                // 有几条线路时，选看哪一条。
                if (order >= 0 && option.lines.size > 1) Box(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 11.dp)) {
                    val line = picks[order].line.takeIf { now -> option.lines.any { it.first == now } } ?: option.lines.first().first
                    val change = { value: String -> picks = picks.map { if (it.key == option.key) it.copy(line = value) else it } }
                    if (option.lines.size <= 4) Segments(option.lines, line, change) else ChooseRow("线路", option.lines, line, onPick = change)
                }
            }
        }
    }
    AppButton("完成", Modifier.fillMaxWidth(), ButtonKind.SOLID, enabled = picks.isNotEmpty()) { save(picks) }
}

/** 选中的右边写着排第几。 */
@Composable
private fun OrderRow(option: PickOption, order: Int, enabled: Boolean, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().heightIn(min = 52.dp).alpha(if (enabled) 1f else 0.45f).then(if (enabled) Modifier.tap(feel = Feel.TICK, role = Role.Checkbox, onClick = onClick) else Modifier)
        .semantics { stateDescription = if (order >= 0) "已选，第 ${order + 1} 个" else "未选" }.padding(horizontal = 14.dp, vertical = 9.dp),
    Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f)) {
        Label(option.title, Type.row)
        if (option.note.isNotEmpty()) Label(option.note, Type.facts, color = palette.text3)
    }
    val shape = RoundedCornerShape(7.dp)
    Box(Modifier.size(22.dp).clip(shape).then(if (order >= 0) Modifier.background(palette.switchOn) else Modifier.border(1.5.dp, palette.track, shape)), Alignment.Center) {
        if (order >= 0) Label("${order + 1}", Type.tag.digits, color = Color.White)
    }
}
