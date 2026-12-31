package com.norhaven.app.ui

import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.norhaven.app.AppModel
import com.norhaven.app.CardFacts
import com.norhaven.app.Module
import com.norhaven.app.data.Affected
import com.norhaven.app.data.Node
import com.norhaven.app.data.Places
import com.norhaven.app.data.incident
import com.norhaven.app.data.isNight
import com.norhaven.app.data.parsing
import com.norhaven.app.data.spanText
import com.norhaven.app.data.speedText
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val WALL = Color(0xFF10141B)
private val WALL_RED = Color(0xFF1D1214)
private val RED = Color(0xFFFF6B63)
private val LAND = Color(0xFF3A4553)

/** 摆在桌上看的大屏：时间、节点、地图和几个数字。有节点离线时整屏变红，返回键退出。 */
@Composable
fun WallScreen(model: AppModel) {
    val hub = model.hub
    val now by produceState(LocalDateTime.now()) {
        while (true) {
            value = LocalDateTime.now()
            // 等到下一秒的开头。
            delay(1000L - System.currentTimeMillis() % 1000)
        }
    }
    FullScreen()
    BackHandler { model.wall = false }
    PlugHint(model)
    Repeat(model.nodeSeconds, everyMs = model.nodeSeconds * 1000L) { hub.loadServices() }
    Repeat(everyMs = 60_000) { model.board.load() }

    // 按了“知道了”的，恢复之前不再变红。
    var seen by rememberSaveable { mutableStateOf(emptyList<String>()) }
    val offline = hub.nodes.filter { !it.online }
    LaunchedEffect(offline.map { it.key }) { seen = seen.filter { key -> offline.any { it.key == key } } }
    // 点一下屏幕，出现几秒退出按钮。
    var touched by remember { mutableStateOf(0) }
    var leaving by remember { mutableStateOf(false) }
    LaunchedEffect(touched) {
        if (touched == 0) return@LaunchedEffect
        leaving = true
        delay(4000)
        leaving = false
    }
    val alarming = offline.filter { it.key !in seen }.sortedByDescending { it.lastSeen }

    CompositionLocalProvider(LocalPalette provides Dark) {
        // 每分钟挪一点，同一处不会一直亮着。
        val step = now.minute % DRIFT.size
        val (dx, dy) = DRIFT[step]
        Box(Modifier.fillMaxSize().background(if (alarming.isEmpty()) WALL else WALL_RED).then(if (alarming.isEmpty()) Modifier else Modifier.border(3.dp, palette.danger)).pointerInput(Unit) { detectTapGestures { touched++ } }) {
            Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.displayCutout).offset(dx.dp, dy.dp)) {
                if (alarming.isEmpty()) Calm(model, now) else Alarm(model, now, alarming) { seen = seen + alarming.map { it.key } }
            }
            if (leaving) Box(Modifier.align(Alignment.TopEnd).windowInsetsPadding(WindowInsets.displayCutout).padding(14.dp)) { WallButton("退出", Color(0xFF2A313B), palette.text) { model.wall = false } }
            // 夜里变暗，出事时不变。
            if (alarming.isEmpty() && isNight(now.hour)) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.5f)))
        }
    }
}

private val DRIFT = listOf(0 to 0, 3 to 2, 5 to 4, 3 to 6, 0 to 5, -3 to 3, -5 to 0, -3 to -3, 0 to -5, 3 to -3)

/** 藏起状态栏和导航条，不自动熄屏；离开时恢复。 */
@Composable
private fun FullScreen() {
    val view = LocalView.current
    val window = LocalActivity.current?.window
    DisposableEffect(view, window) {
        val bars = window?.let { WindowCompat.getInsetsController(it, view) }
        bars?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars?.hide(WindowInsetsCompat.Type.systemBars())
        view.keepScreenOn = true
        onDispose {
            view.keepScreenOn = false
            bars?.show(WindowInsetsCompat.Type.systemBars())
        }
    }
}

/** 没插电时提示一次。 */
@Composable
private fun PlugHint(model: AppModel) {
    val context = LocalContext.current
    var told by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (told) return@LaunchedEffect
        told = true
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (battery != null && battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) == 0) model.show("屏幕会一直亮着，建议插上电源")
    }
}

// ---------- 平时 ----------

@Composable
private fun Calm(model: AppModel, now: LocalDateTime) = BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = 28.dp)) {
    val figures = wallFigures(model)
    val nodes = model.hub.nodes
    val points = mapPoints(nodes, model.mapLine)
    val wide = maxWidth > maxHeight
    val room = maxHeight - (if (figures.isEmpty()) 24.dp else 88.dp) - 118.dp
    Column {
        if (wide) Row(Modifier.weight(1f).padding(top = 18.dp), Arrangement.spacedBy(12.dp)) {
            Column(Modifier.width(250.dp).fillMaxHeight()) {
                Clock(now)
                NodeLines(nodes, now, room)
            }
            Box(Modifier.weight(1f).fillMaxHeight(), Alignment.Center) { WallMap(points, model) }
        } else Column(Modifier.weight(1f).padding(top = 36.dp)) {
            Clock(now)
            WallMap(points, model)
            Box(Modifier.padding(top = 24.dp)) { NodeLines(nodes, now, room - this@BoxWithConstraints.maxWidth * Places.HEIGHT - 60.dp) }
        }
        if (figures.isNotEmpty()) {
            Box(Modifier.fillMaxWidth().height(0.5.dp).background(palette.line))
            Row(Modifier.fillMaxWidth().height(84.dp).padding(top = 13.dp)) {
                (if (wide) figures else figures.take(4)).forEach { figure ->
                    // 数字和“今天”高矮不同，按基线对齐。
                    Column(Modifier.weight(1f).alignByBaseline(), Arrangement.spacedBy(1.dp), Alignment.CenterHorizontally) {
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Label(figure.value, Type.hello.copy(fontSize = 27.sp, lineHeight = 34.sp).digits, Modifier.alignByBaseline(), figure.color ?: palette.text)
                            if (figure.unit.isNotEmpty()) Label(figure.unit, Type.value.digits, Modifier.alignByBaseline(), palette.text3)
                        }
                        Label(figure.label, Type.facts, color = palette.text3)
                    }
                }
            }
        }
    }
}

@Composable
private fun Clock(now: LocalDateTime) {
    Label("%02d:%02d".format(now.hour, now.minute), Type.hello.copy(fontSize = 62.sp, lineHeight = 66.sp, fontWeight = FontWeight.Light, letterSpacing = (-1).sp).digits)
    Label("${now.monthValue} 月 ${now.dayOfMonth} 日 周${"一二三四五六日"[now.dayOfWeek.value - 1]}", Type.button.copy(fontWeight = FontWeight.Normal), Modifier.padding(start = 3.dp, top = 2.dp, bottom = 14.dp), palette.text3)
}

/** 离线的在前；放不下时每 10 秒换一批。 */
@Composable
private fun NodeLines(nodes: List<Node>, now: LocalDateTime, room: Dp) {
    val fit = (room / LINE).toInt().coerceAtLeast(1)
    val pages = nodes.sortedWith(compareBy<Node> { it.online }.thenByDescending { it.netIn ?: 0 }).chunked(fit)
    if (pages.isEmpty()) return Label("还没有节点", Type.value, color = palette.text3)
    Column {
        pages[now.toLocalTime().toSecondOfDay() / 10 % pages.size].forEach { node ->
            Row(Modifier.height(LINE), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                Dot(if (node.online) speedColor(speedOf(node, "")) else RED)
                Label(node.name, Type.value.copy(fontWeight = FontWeight.Medium), Modifier.width(86.dp), if (node.online) palette.text else RED)
                Box(Modifier.weight(1f)) { UsageBar(if (node.online) node.cpu?.div(100) else null) }
                Box(Modifier.width(66.dp), Alignment.CenterEnd) { Label(if (node.online) speedText((node.netIn ?: 0).toDouble()) else "离线", Type.facts.digits, color = if (node.online) palette.text2 else RED) }
            }
        }
    }
}

private val LINE = 32.dp

@Composable
private fun WallMap(points: List<MapPoint>, model: AppModel, back: Color = WALL, picked: String? = null) =
    WorldMap(points, Places.home(model.mapHome), back = back, picked = picked, label = Type.facts.copy(fontWeight = FontWeight.Medium), dot = LAND)

/** 下面一排数字；没有添加的模块不占位置。 */
private fun wallFigures(model: AppModel): List<Figure> = buildList {
    val troubles = model.troubles.size
    add(Figure("$troubles", "要处理", color = if (troubles > 0) RED else null))
    val facts = model.board.facts.values
    facts.filterIsInstance<CardFacts.Sites>().flatMap { it.home.active }.takeIf { it.isNotEmpty() }?.let { all -> add(Figure("${all.count { !it.down }}", "网址正常", "/${all.size}")) }
    facts.filterIsInstance<CardFacts.Boxes>().flatMap { it.home.boxes }.takeIf { it.isNotEmpty() }?.let { all -> add(Figure("${all.count { it.running }}", "容器运行", "/${all.size}")) }
    if (model.hub.nodes.isNotEmpty()) add(speedFigure("总下载", speedText(model.hub.nodes.sumOf { it.netIn ?: 0 }.toDouble())))
    if (model.modules.any { it.kind == Module.MAIL && it.enabled }) add(Figure("${model.mail.home.unreadTotal}", "未读邮件"))
    facts.filterIsInstance<CardFacts.Renewals>().mapNotNull { one -> comingRenewals(one.home).firstOrNull()?.due?.let { ChronoUnit.DAYS.between(one.home.today, it) } }.minOrNull()?.let { days ->
        add(if (days <= 0) Figure("今天", "下次续费", color = RED) else Figure("$days", "下次续费", "天"))
    }
}

// ---------- 出事时 ----------

@Composable
private fun Alarm(model: AppModel, now: LocalDateTime, offline: List<Node>, onSeen: () -> Unit) {
    val work = rememberCoroutineScope()
    val one = offline.singleOrNull()
    val open = model.hub.incidents.firstOrNull { it.node == offline.first().key }?.id
    // 影响了哪些要向服务器查，隔一会儿就会变。
    var hurt by remember(open) { mutableStateOf<List<Affected>>(emptyList()) }
    if (open != null) Repeat(open, everyMs = 15_000) {
        try {
            hurt = parsing { model.api()?.incident(open) }?.items.orEmpty().filter { it.ended == null }
        } catch (_: IOException) {
            // 读不到时先不写，大字和地图不受影响。
        }
    }
    Row(Modifier.fillMaxSize().padding(start = 36.dp, end = 20.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Column(Modifier.weight(1.05f)) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(22.dp).clip(CircleShape).background(RED.copy(alpha = 0.2f)), Alignment.Center) { Dot(RED) }
                val since = offline.first().lastSeen?.let { Duration.between(it, Instant.now()) }
                Label("%02d:%02d · %s".format(Locale.ROOT, now.hour, now.minute, if (since == null || since.toMinutes() < 5) "刚刚" else "${spanText(since)}前"), Type.row.copy(fontWeight = FontWeight.Normal).digits, color = Color(0xFFFF8F88))
            }
            val title = if (one != null) "${one.name} 离线" else "${offline.size} 台离线"
            Label(title, Type.hello.copy(fontSize = if (title.length > 9) 36.sp else 48.sp, lineHeight = 60.sp), Modifier.padding(top = 10.dp))
            val note = listOfNotNull(if (one != null) lastSeen(one) else null, if (hurt.isNotEmpty()) "影响 ${countText(hurt)}" else null).joinToString("，")
            if (note.isNotEmpty()) Label(note, Type.title.copy(fontWeight = FontWeight.Normal), color = Color(0xFFC9B9BA), lines = 2)
            Column(Modifier.padding(top = 14.dp)) {
                val names = if (one != null) hurt.map { it.title } else offline.map { it.name }
                names.take(MOST).forEach { name ->
                    Row(Modifier.height(29.dp), Arrangement.spacedBy(11.dp), Alignment.CenterVertically) {
                        Dot(RED)
                        Label(name, Type.body)
                    }
                }
                if (names.size > MOST) Label("还有 ${names.size - MOST} 个", Type.value, Modifier.padding(start = 20.dp, top = 4.dp), palette.text3)
            }
            Row(Modifier.padding(top = 20.dp), Arrangement.spacedBy(12.dp)) {
                WallButton("知道了", Color.White, Color(0xFF1B1C1F), onSeen)
                WallButton("1 小时别提醒", Color(0xFF3A2628), palette.text) {
                    work.launch {
                        val error = offline.firstNotNullOfOrNull { model.alerts.pause(it, 3600) }
                        if (error == null) onSeen() else model.show(error)
                    }
                }
            }
        }
        Box(Modifier.weight(1f), Alignment.Center) { WallMap(mapPoints(model.hub.nodes, model.mapLine), model, WALL_RED, offline.first().key) }
    }
}

private const val MOST = 3

@Composable
private fun WallButton(text: String, back: Color, front: Color, onClick: () -> Unit) {
    val press = rememberPress(0.97f)
    Box(press.shrink.height(46.dp).clip(RoundedCornerShape(15.dp)).background(back).tap(press, onClick = onClick).padding(horizontal = 24.dp), Alignment.Center) { Label(text, Type.button.copy(fontSize = 16.sp), color = front) }
}
