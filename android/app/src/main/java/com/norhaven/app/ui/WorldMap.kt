package com.norhaven.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.norhaven.app.data.Node
import com.norhaven.app.data.Place
import com.norhaven.app.data.Places
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/** 到节点的延迟分成几档，各用一种颜色。 */
enum class Speed(val label: String) { FAST("100 ms 内"), FINE("200 内"), SLOW("更慢"), UNKNOWN("没有延迟"), DOWN("离线") }

/** 看的是哪条监测线路，[line] 为空时是全部的平均值；没有数据时为空。 */
fun latencyOf(node: Node, line: String): Int? = (if (line.isEmpty()) node.ping else node.pings.firstOrNull { it.name == line }?.latest)?.roundToInt()

fun speedOf(node: Node, line: String): Speed {
    val ms = latencyOf(node, line)
    return if (!node.online) Speed.DOWN else if (ms == null) Speed.UNKNOWN else if (ms <= 100) Speed.FAST else if (ms <= 200) Speed.FINE else Speed.SLOW
}

@Composable
fun speedColor(speed: Speed): Color = when (speed) {
    Speed.FAST -> palette.good
    Speed.FINE -> palette.switchOn
    Speed.SLOW -> Color(0xFFD9962B)
    Speed.UNKNOWN -> palette.faint
    Speed.DOWN -> palette.danger
}

/** 图上的一个节点。 */
class MapPoint(val key: String, val name: String, val value: String, val speed: Speed, val place: Place)

fun mapPoints(nodes: List<Node>, line: String): List<MapPoint> = nodes.mapNotNull { node ->
    val place = Places.of(node) ?: return@mapNotNull null
    MapPoint(node.key, node.name, if (!node.online) "离线" else latencyOf(node, line)?.let { "$it ms" }.orEmpty(), speedOf(node, line), place)
}

/**
 * 点阵世界地图：[home] 到各个节点的连线，颜色是延迟。
 *
 * [picked] 不为空时其他的变淡，只写它的名称；名称放不下时不写，下面的列表里都有。
 */
@Composable
fun WorldMap(points: List<MapPoint>, home: Place, modifier: Modifier = Modifier, picked: String? = null, back: Color = palette.card, label: TextStyle = Type.pill, dot: Color = if (palette.dark) Color(0xFF3A4553) else Color(0xFFCCD3DC), onPick: ((String) -> Unit)? = null) {
    val measurer = rememberTextMeasurer(64)
    val colors = Speed.entries.associateWith { speedColor(it) }
    val text = palette.text
    val soft = palette.text2
    val me = palette.solid
    val pick by rememberUpdatedState(onPick)
    // 同一个地方有几台时排成一圈，每台离开中心的方向。
    val spread = remember(points) {
        points.associate { point ->
            val same = points.filter { Places.near(it.place, point.place) }
            val angle = 2 * PI * same.indexOf(point) / same.size - PI / 2
            point.key to if (same.size == 1) Offset.Zero else Offset(cos(angle).toFloat(), sin(angle).toFloat()) * (1f + same.size * 0.12f)
        }
    }
    val order = remember(points) { points.sortedByDescending { it.speed == Speed.DOWN } }
    val down = points.count { it.speed == Speed.DOWN }
    val description = "节点地图，${points.size} 台" + if (down > 0) "，$down 台离线" else ""

    Canvas(
        modifier.fillMaxWidth().aspectRatio(1 / Places.HEIGHT).semantics { contentDescription = description }.pointerInput(points) {
            detectTapGestures { at ->
                val near = points.minByOrNull { (spotOf(it.place, size.width.toFloat()) + spread.getValue(it.key) * RING.toPx() - at).getDistance() } ?: return@detectTapGestures
                if ((spotOf(near.place, size.width.toFloat()) + spread.getValue(near.key) * RING.toPx() - at).getDistance() < 28.dp.toPx()) pick?.invoke(near.key)
            }
        },
    ) {
        val width = size.width
        drawPoints(Places.dots.map { (x, y) -> Offset(x * width, y * width) }, PointMode.Points, dot, width * Places.STEP / 360 * 0.66f, StrokeCap.Round)
        val from = spotOf(home, width)
        fun spot(point: MapPoint) = spotOf(point.place, width) + spread.getValue(point.key) * RING.toPx()
        points.forEach { point ->
            val to = spot(point)
            val lift = maxOf(hypot(to.x - from.x, to.y - from.y) * 0.32f, width * 0.02f)
            val path = Path().apply {
                moveTo(from.x, from.y)
                quadraticTo((to.x + from.x) / 2, minOf(to.y, from.y) - lift, to.x, to.y)
            }
            val on = point.key == picked
            val dash = if (point.speed == Speed.DOWN) PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 4.dp.toPx())) else null
            drawPath(path, colors.getValue(point.speed).copy(alpha = if (picked != null && !on) 0.35f else 0.95f), style = Stroke((if (on) 2.4.dp else 1.6.dp).toPx(), cap = StrokeCap.Round, pathEffect = dash))
        }
        val taken = ArrayList<Rect>()
        points.forEach { point ->
            val at = spot(point)
            val color = colors.getValue(point.speed)
            val alpha = if (picked != null && point.key != picked) 0.55f else 1f
            drawCircle(color, (if (point.speed == Speed.DOWN) 13.dp else 8.dp).toPx(), at, alpha = 0.2f * alpha)
            drawCircle(back, 5.4.dp.toPx(), at)
            drawCircle(color, 4.2.dp.toPx(), at, alpha = alpha)
            taken += Rect(at, 6.dp.toPx())
        }
        val half = 3.5.dp.toPx()
        drawRoundRect(me, from - Offset(half, half), Size(half * 2, half * 2), CornerRadius(2.dp.toPx()))
        taken += Rect(from, half + 1.dp.toPx())

        order.filter { picked == null || it.key == picked }.forEach { point ->
            val at = spot(point)
            fun layout(full: Boolean) = measurer.measure(
                buildAnnotatedString {
                    append(point.name)
                    if (full && point.value.isNotEmpty()) withStyle(SpanStyle(color = if (point.speed == Speed.DOWN) colors.getValue(Speed.DOWN) else soft, fontWeight = FontWeight.Normal)) { append(" ${point.value}") }
                },
                label.copy(color = text), maxLines = 1,
            )
            // 先试带延迟的，放不下就只写名称。
            for (full in listOf(true, false)) {
                val written = layout(full)
                val place = roomFor(written, at, 9.dp.toPx(), 7.dp.toPx(), size, taken) ?: continue
                taken += Rect(place, Size(written.size.width.toFloat(), written.size.height.toFloat()))
                // 底下先描一圈背景色，字才不会和点混在一起；描边用没有分颜色的同一段字。
                drawText(measurer.measure(written.layoutInput.text.text, label.copy(color = back), maxLines = 1), topLeft = place, drawStyle = Stroke(3.5.dp.toPx(), join = StrokeJoin.Round))
                drawText(written, topLeft = place, drawStyle = Fill)
                break
            }
        }
    }
}

private val RING = 11.dp

private fun spotOf(place: Place, width: Float) = Offset(Places.x(place.lon) * width, Places.y(place.lat) * width)

/** 在 [at] 周围找一处不挡住别的点和字、也不出界的位置。 */
private fun roomFor(text: TextLayoutResult, at: Offset, side: Float, gap: Float, area: Size, taken: List<Rect>): Offset? {
    val w = text.size.width.toFloat()
    val h = text.size.height.toFloat()
    return listOf(
        Offset(side, gap * 0.4f), Offset(side, -h - gap * 0.2f), Offset(-w / 2, gap), Offset(-w / 2, -h - gap), Offset(-w - side, gap * 0.4f), Offset(-w - side, -h - gap * 0.2f), Offset(side, gap * 2.2f), Offset(-w - side, gap * 2.2f),
    ).map { at + it }.firstOrNull { spot ->
        val box = Rect(spot, Size(w, h))
        box.left >= side / 2 && box.right <= area.width - side / 2 && box.top >= -gap && box.bottom <= area.height + gap && taken.none { it.overlaps(box) }
    }
}
