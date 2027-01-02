package com.norhaven.app.ui

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.norhaven.app.AppModel
import com.norhaven.app.Module
import com.norhaven.app.Pictures
import com.norhaven.app.data.Look
import com.norhaven.app.data.NoticeSource
import com.norhaven.app.data.shortTime
import com.norhaven.app.widget.Shape
import com.norhaven.app.widget.Spot
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 可以选的颜色和名称，按色相排；红色留给告警。 */
val HUES = linkedMapOf(
    Hue.TEAL to "青色", Hue.SKY to "天蓝", Hue.BLUE to "蓝色", Hue.INDIGO to "靛蓝", Hue.PURPLE to "紫色", Hue.PLUM to "紫红",
    Hue.PINK to "粉色", Hue.BROWN to "棕色", Hue.AMBER to "琥珀色", Hue.LIME to "草绿", Hue.GREEN to "绿色", Hue.GRAY to "灰色",
)
private val Hue.key get() = name.lowercase()

internal fun hueOf(key: String?) = HUES.keys.firstOrNull { it.key == key }

/** 这个来源的图标和颜色。 */
val NoticeSource.face get() = look.or(noticeIcon(kind, name))

/** 脚本的图标和颜色，存给桌面组件用。 */
val NoticeSource.sign get() = face.let { Look(it.art.ifEmpty { Sign.of(it.icon).key }, it.own.ifEmpty { it.hue.key }) }

/** 打开选择图标和颜色的面板；服务器还不支持时不显示。 */
@Composable
fun LookRow(model: AppModel, module: Module, source: NoticeSource) {
    var picking by rememberSaveable(source.id) { mutableStateOf(false) }
    SettingRow("图标和颜色", Glyph.Look, go = Go.NEXT, trailing = { FaceTile(source.face, 28.dp) }) { picking = true }
    if (picking) LookSheet(model, module, source) { picking = false }
}

private enum class LookTab(val label: String) { SIGN("图标"), EMOJI("表情"), PICTURE("图片") }

/** 正在选的样子，保存后才生效。 */
@Stable
private class Picking(val source: NoticeSource, private val usual: Face) {
    private val now = source.look ?: Look()
    var icon by mutableStateOf(now.icon)
    var hue by mutableStateOf(now.hue)
    var tab by mutableStateOf(if (now.icon.startsWith(Look.EMOJI)) LookTab.EMOJI else if (Look.pictureOf(now.icon) != null) LookTab.PICTURE else LookTab.SIGN)

    /** 从相册选的，[spot] 是用哪一块；网站的图标整张用，不用选。 */
    var photo by mutableStateOf<Bitmap?>(null)
    var spot by mutableStateOf(Spot())
    var site by mutableStateOf<Bitmap?>(null)
    val picked get() = photo != null || site != null

    /** 没选颜色时用的。 */
    val plain = Look(auto = now.auto).or(usual)
    val face get() = Look(icon, hue, now.auto).or(usual)

    /** 点下去就恢复自动，不用再保存。 */
    val changed get() = now.chosen || icon.isNotEmpty() || hue.isNotEmpty() || picked

    fun cut(): Bitmap? = photo?.let { Pictures.cut(it, spot.area(it.width, it.height, 1f)) } ?: site?.let(Pictures::fit)

    fun draw(key: String) {
        icon = key
        photo = null
        site = null
    }
}

@Composable
private fun LookSheet(model: AppModel, module: Module, source: NoticeSource, onDismiss: () -> Unit) = Sheet("图标和颜色", onDismiss) {
    val draft = remember(source.id) { Picking(source, noticeIcon(source.kind, source.name)) }
    val rich = source.look?.rich == true
    val busy = remember { mutableStateOf(false) }
    val picture = remember(draft.photo, draft.spot, draft.site) { draft.cut() }
    var words by rememberSaveable { mutableStateOf("") }
    val latest = model.hub.latest(source)
    // 服务自己的图标排在最前，选它就是恢复原样；脚本的图标会按内容变，选了哪个就固定用哪个。
    val first = if (source.fromScript) null else draft.plain
    Card { CardRow(latest?.headline ?: module.name, latest?.note ?: "通知会这样显示", { FaceTile(draft.face, 34.dp, picture = picture) }) { Label(shortTime(latest?.at), Type.facts.digits, color = palette.text3) } }
    if (rich) Segments(LookTab.entries.map { it.name to it.label }, draft.tab.name) { draft.tab = LookTab.valueOf(it) }
    // 键盘弹出时按钮跟着上移，不会被挡住。
    Column(Modifier.weight(1f, fill = rich).imePadding(), Arrangement.spacedBy(10.dp)) {
        LazyColumn(Modifier.weight(1f, fill = rich).testTag("looks"), verticalArrangement = Arrangement.spacedBy(14.dp), contentPadding = PaddingValues(vertical = 2.dp)) {
            if (draft.tab != LookTab.PICTURE) item("colours") { Colours(draft, rich) }
            when (draft.tab) {
                LookTab.SIGN -> signs(draft, first, rich, words) { words = it }
                LookTab.EMOJI -> emojis(draft)
                LookTab.PICTURE -> item("picture") { PicturePart(model, module, draft, picture) }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.weight(1f)) { SubmitButton("恢复自动", ButtonKind.SUBTLE, draft.changed, busy, onDismiss) { model.hub.restyle(source, "", "") } }
            Box(Modifier.weight(1f)) { SubmitButton("保存", busy = busy, onDone = onDismiss) { model.hub.restyle(source, draft.icon, draft.hue, draft.cut()) } }
        }
    }
}

/** 固定的几种颜色，最后一个自己调。 */
@Composable
private fun Colours(draft: Picking, rich: Boolean) = Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
    val face = draft.face
    val own = face.own.isNotEmpty()
    Group(if (rich) null else "颜色") {
        Grid(HUES.entries.map { it.key to it.value } + if (rich) listOf(null to "自己调颜色") else emptyList(), if (rich) 7 else 6) { (one, label) ->
            val on = if (one == null) own else !own && one == face.hue
            Box(Modifier.size(38.dp).clip(CircleShape).then(if (on) Modifier.border(2.dp, palette.control, CircleShape) else Modifier).pick(label, on) { draft.hue = one?.key ?: face.own.ifEmpty { OwnColor.of(176, 75) } }, Alignment.Center) {
                val dot = Modifier.size(28.dp).clip(CircleShape)
                Box(if (one != null) dot.background(swatch(one)) else dot.background(Brush.sweepGradient(RAINBOW)))
            }
        }
    }
    if (own) Group("自己调颜色", padding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
        val start = remember { OwnColor.read(face.own) ?: (176 to 75) }
        var turn by remember { mutableIntStateOf(start.first) }
        var depth by remember { mutableIntStateOf(start.second) }
        Slide("颜色", turn, OwnColor.TURNS, track = { GradientTrack(OwnColor.TURNS.step(15).map { shade(it, 75) }) }) {
            turn = it
            draft.hue = OwnColor.of(turn, depth)
        }
        Slide("鲜艳程度", depth, 0..100, track = { GradientTrack(listOf(shade(turn, 0), shade(turn, 100))) }) {
            depth = it
            draft.hue = OwnColor.of(turn, depth)
        }
    }
}

@Composable
private fun shade(turn: Int, depth: Int) = OwnColor.ink(OwnColor.of(turn, depth)).let { (light, dark) -> Color(if (palette.dark) dark else light) }

@Composable
private fun GradientTrack(colors: List<Color>) = Box(Modifier.fillMaxWidth().height(10.dp).background(Brush.horizontalGradient(colors), CircleShape))

private val RAINBOW = listOf(Color(0xFFC4317F), Color(0xFF8A45B5), Color(0xFF3A62C4), Color(0xFF0A82C0), Color(0xFF1F7A57), Color(0xFF9AB020), Color(0xFFD09020), Color(0xFFC4317F))

private fun LazyListScope.signs(draft: Picking, first: Face?, rich: Boolean, words: String, onWords: (String) -> Unit) {
    val own = first?.let { Sign("", "原来的图标", "", it.icon) }
    fun tidy(signs: List<Sign>) = if (own == null) signs else signs.filter { it.glyph !== own.glyph }
    if (!rich) {
        item("usual") { SignGrid("图标", (listOfNotNull(own) + tidy(Sign.USUAL)).take(Sign.USUAL.size), draft) }
        return
    }
    item("search") { Field(words, onWords, "搜图标，例如 快递、汽车", leading = Glyph.Search, clearable = true) }
    if (words.isNotBlank()) {
        val found = Sign.search(words)
        item("found") { if (found.isEmpty()) EmptyState("没有找到", "换个说法，或者用表情、图片。") else SignGrid("搜到 ${found.size} 个", found, draft) }
        return
    }
    SignGroup.entries.forEach { group ->
        val signs = tidy(Sign.ALL.filter { it.group == group })
        item(group.name) { SignGrid(group.label, if (group == SignGroup.USUAL) listOfNotNull(own) + signs else signs, draft) }
    }
}

@Composable
private fun SignGrid(title: String, signs: List<Sign>, draft: Picking) = Group(title) {
    val face = draft.face
    val shown = if (face.art.isNotEmpty() || draft.picked) null else face.icon
    val (back, front) = tintOf(face)
    Grid(signs, 7) { one ->
        val on = one.glyph === shown
        Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(if (on) back else Color.Transparent).pick(one.label, on) { draft.draw(one.key) }, Alignment.Center) { Glyph(one.glyph, 20.dp, tint = if (on) front else palette.icon) }
    }
}

private fun LazyListScope.emojis(draft: Picking) = item("emojis") {
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        val now = draft.icon.takeIf { it.startsWith(Look.EMOJI) && !draft.picked }?.removePrefix(Look.EMOJI).orEmpty()
        // 只留最后输入的一个表情，别的文字不要。
        Field(now, { text -> if (text.isEmpty()) draft.draw("") else lastEmoji(text)?.let { draft.draw(Look.EMOJI + it) } }, "用键盘输入任意一个表情", clearable = true)
        Group("常用") {
            Grid(EMOJIS, 7) { one ->
                Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(if (one == now) tintOf(draft.face).first else Color.Transparent).pick(one, one == now) { draft.draw(Look.EMOJI + one) }, Alignment.Center) {
                    Label(one, Type.title)
                }
            }
        }
    }
}

private val EMOJIS = ("🐳 🚀 📦 💾 🔐 🌐 📡 🖥️ 💻 📱 ☎️ 📩 💬 🔔 📰 🤖 🧠 ⚙️ 🔧 🧪 📈 💰 💳 🧾 🛒 🎁 🎫 🏦 🏠 💡 🚗 🚇 ✈️ 🅿️ ⛽ 🍚 ☕ 🎬 🎵 🎮 📚 🎓 " +
    "🏃 💊 🏥 👶 🐱 🐶 🌤️ 🌧️ ❄️ 🌙 🔥 🌱 ⚓ ⭐").split(' ')

/** 从相册选，或者用网站自己的图标。 */
@Composable
private fun PicturePart(model: AppModel, module: Module, draft: Picking, picture: Bitmap?) = Column(verticalArrangement = Arrangement.spacedBy(14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
    val context = LocalContext.current
    val work = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    var address by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    val album = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) work.launch {
            try {
                val image = withContext(Dispatchers.IO) { Pictures.open(context, uri) }
                draft.site = null
                draft.spot = Spot()
                draft.photo = image
                problem = null
            } catch (_: IOException) {
                problem = "打不开这张图片"
            }
        }
    }

    fun fetch(url: String) {
        if (busy.isNotEmpty()) return
        keyboard?.hide()
        busy = url.ifEmpty { "own" }
        problem = null
        work.launch {
            problem = model.hub.siteIcon(draft.source, url) { image ->
                draft.photo = null
                draft.site = image
            }
            busy = ""
        }
    }

    val photo = draft.photo
    if (photo != null) {
        Framer(photo, Shape.SQUARE, draft.spot, "图片，框里是要用的部分") { draft.spot = it }
        Label("拖动图片，双指缩放。", Type.facts, color = palette.text3)
    } else Box(Modifier.padding(vertical = 6.dp)) { FaceTile(draft.face, 84.dp, picture = picture) }
    draft.site?.let { if (maxOf(it.width, it.height) < SMALL) Label("这个图标只有 ${it.width}×${it.height}，可能有点糊。", Type.facts, color = palette.text3) }
    problem?.let { Label(it, Type.facts, color = palette.danger, lines = 3) }
    val home = module.service?.baseUrl.orEmpty()
    Group {
        SettingRow("从相册选", Glyph.Picture, go = Go.NEXT) { album.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
        if (home.isNotEmpty()) {
            Divider()
            SettingRow("用网站的图标", Glyph.Globe, note = module.service?.host, trailing = { AppButton("取下来", compact = true, busy = busy == "own", onClick = { fetch("") }) })
        }
    }
    FieldGroup(if (home.isEmpty()) "用网站的图标" else "别的网站也行") {
        Field(
            address, { address = it }, "填网址，取它的图标", leading = Glyph.Link, keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
            actions = KeyboardActions(onGo = { if (address.isNotBlank()) fetch(address.trim()) }),
            trailing = if (address.isBlank()) null else ({ AppButton("取下来", compact = true, busy = busy.isNotEmpty() && busy != "own", onClick = { fetch(address.trim()) }) }),
        )
    }
    Label("图片存在你的服务器上，桌面组件也能显示。", Type.facts, Modifier.fillMaxWidth().padding(horizontal = 8.dp), palette.text3, lines = 2)
}

/** 比这还小的图标放大后会糊。 */
private const val SMALL = 48

@Composable
private fun Modifier.pick(label: String, on: Boolean, onClick: () -> Unit) = tap(feel = Feel.TICK, role = Role.RadioButton, onClick = onClick).semantics {
    contentDescription = label
    selected = on
}

/** 每行 [across] 个，最后一行靠左对齐。 */
@Composable
private fun <T> Grid(items: List<T>, across: Int, cell: @Composable (T) -> Unit) = Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
    items.chunked(across).forEach { line ->
        Row(Modifier.fillMaxWidth().height(46.dp), verticalAlignment = Alignment.CenterVertically) {
            line.forEach { Box(Modifier.weight(1f), Alignment.Center) { cell(it) } }
            repeat(across - line.size) { Box(Modifier.weight(1f)) }
        }
    }
}
