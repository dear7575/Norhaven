package com.norhaven.app.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.norhaven.app.AppModel
import com.norhaven.app.Module
import com.norhaven.app.R
import com.norhaven.app.data.Look
import com.norhaven.app.data.NoticeSource
import com.norhaven.app.data.shortTime

/** 可以给模块选的图标；存到服务器上的是小写的名称，[widget] 是桌面组件上用的。 */
enum class Sign(val label: String, val glyph: ImageVector, @param:DrawableRes val widget: Int) {
    BELL("铃铛", Glyph.Bell, R.drawable.widget_notice), SERVER("服务器", Glyph.Server, R.drawable.widget_server), DATABASE("数据库", Glyph.Database, R.drawable.widget_database),
    SHIELD("盾牌", Glyph.Shield, R.drawable.widget_shield), KEY("钥匙", Glyph.Key, R.drawable.widget_key), GLOBE("地球", Glyph.Globe, R.drawable.widget_site),
    CODE("代码", Glyph.Code, R.drawable.widget_script), BOX("盒子", Glyph.Box, R.drawable.widget_box), CHART("图表", Glyph.Chart, R.drawable.widget_chart),
    PULSE("波形", Glyph.Pulse, R.drawable.widget_pulse), CALENDAR("日历", Glyph.Calendar, R.drawable.widget_calendar), PHONE("手机", Glyph.Phone, R.drawable.widget_phone),
    FOLDER("文件夹", Glyph.Folder, R.drawable.widget_folder), BOLT("闪电", Glyph.Bolt, R.drawable.widget_bolt),
    ;

    val key = name.lowercase()

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key }

        /** 认不出来时用铃铛。 */
        fun of(glyph: ImageVector) = entries.firstOrNull { it.glyph === glyph } ?: BELL
    }
}

/** 可以选的颜色和名称，按色相排；红色留给告警。 */
val HUES = linkedMapOf(
    Hue.TEAL to "青色", Hue.SKY to "天蓝", Hue.BLUE to "蓝色", Hue.INDIGO to "靛蓝", Hue.PURPLE to "紫色", Hue.PLUM to "紫红",
    Hue.PINK to "粉色", Hue.BROWN to "棕色", Hue.AMBER to "琥珀色", Hue.LIME to "草绿", Hue.GREEN to "绿色", Hue.GRAY to "灰色",
)
private val Hue.key get() = name.lowercase()

private fun hueOf(key: String?) = HUES.keys.firstOrNull { it.key == key }

/** 自己选的优先，没选的用服务器分的颜色，再没有就用 [usual]。 */
fun Look?.or(usual: Pair<ImageVector, Hue>): Pair<ImageVector, Hue> =
    (Sign.of(this?.icon)?.glyph ?: usual.first) to (hueOf(this?.hue) ?: hueOf(this?.auto) ?: usual.second)

/** 这个来源的图标和颜色。 */
val NoticeSource.face get() = look.or(noticeIcon(kind, name))

/** 脚本的图标和颜色，存给桌面组件用。 */
val NoticeSource.sign get() = face.let { (icon, hue) -> Look(Sign.of(icon).key, hue.key) }

/** 打开选择图标和颜色的面板；服务器还不支持时不显示。 */
@Composable
fun LookRow(model: AppModel, module: Module, source: NoticeSource) {
    var picking by rememberSaveable(source.id) { mutableStateOf(false) }
    SettingRow("图标和颜色", Glyph.Look, go = Go.NEXT, trailing = { source.face.let { (icon, hue) -> IconTile(icon, hue, 28.dp) } }) { picking = true }
    if (picking) LookSheet(model, module, source) { picking = false }
}

@Composable
private fun LookSheet(model: AppModel, module: Module, source: NoticeSource, onDismiss: () -> Unit) = FormSheet("图标和颜色", onDismiss) { busy ->
    val now = source.look ?: Look()
    var icon by rememberSaveable { mutableStateOf(now.icon) }
    var hue by rememberSaveable { mutableStateOf(now.hue) }
    val usual = Look(auto = now.auto).or(noticeIcon(source.kind, source.name))
    val (glyph, color) = Look(icon, hue, now.auto).or(usual)
    // 服务自己的图标排在最前，选它就是恢复原样；脚本的图标会按内容变，选了哪个就固定用哪个。
    val marks = remember(source.id) {
        if (source.fromScript) Sign.entries.map { Triple(it.key, it.label, it.glyph) }
        else (listOf(Triple("", "原来的图标", usual.first)) + Sign.entries.filter { it.glyph !== usual.first }.map { Triple(it.key, it.label, it.glyph) }).take(Sign.entries.size)
    }
    val latest = model.hub.latest(source)
    Card { CardRow(latest?.title ?: module.name, if (latest == null) "通知会这样显示" else listOf(source.name.takeIf { it != latest.title }, latest.body.lineSequence().firstOrNull { it.isNotBlank() }).filterNotNull().joinToString(" · "), { IconTile(glyph, color, 34.dp) }) { Label(shortTime(latest?.at), Type.facts.digits, color = palette.text3) } }
    Group("颜色") {
        Grid(HUES.entries.toList(), 6) { (one, label) ->
            Box(Modifier.size(38.dp).clip(CircleShape).then(if (one == color) Modifier.border(2.dp, palette.control, CircleShape) else Modifier).pick(label, one == color) { hue = one.key }, Alignment.Center) {
                Box(Modifier.size(28.dp).clip(CircleShape).background(swatch(one)))
            }
        }
    }
    Group("图标") {
        Grid(marks, 7) { (key, label, shape) ->
            val on = shape === glyph
            val (back, front) = tintOf(color.ordinal)
            Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(if (on) back else Color.Transparent).pick(label, on) { icon = key }, Alignment.Center) { Glyph(shape, 20.dp, tint = if (on) front else palette.icon) }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.weight(1f)) { SubmitButton("恢复自动", ButtonKind.SUBTLE, now.icon.isNotEmpty() || now.hue.isNotEmpty() || icon.isNotEmpty() || hue.isNotEmpty(), busy, onDismiss) { model.hub.restyle(source, "", "") } }
        Box(Modifier.weight(1f)) { SubmitButton("保存", busy = busy, onDone = onDismiss) { model.hub.restyle(source, icon, hue) } }
    }
}

@Composable
private fun Modifier.pick(label: String, on: Boolean, onClick: () -> Unit) = tap(feel = Feel.TICK, role = Role.RadioButton, onClick = onClick).semantics {
    contentDescription = label
    selected = on
}

/** 每行 [across] 个，居中排开。 */
@Composable
private fun <T> Grid(items: List<T>, across: Int, cell: @Composable (T) -> Unit) = Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
    items.chunked(across).forEach { line ->
        Row(Modifier.fillMaxWidth().height(46.dp), verticalAlignment = Alignment.CenterVertically) { line.forEach { Box(Modifier.weight(1f), Alignment.Center) { cell(it) } } }
    }
}
