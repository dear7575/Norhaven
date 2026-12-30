package com.norhaven.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.norhaven.app.data.LineTrend
import com.norhaven.app.data.Node
import com.norhaven.app.data.NodeTrend
import com.norhaven.app.data.Ping
import com.norhaven.app.data.speedText
import kotlin.math.roundToInt

/** 节点列表里各格之间的距离，上下几行用同一个值才能对齐。 */
val CELL_GAP = 10.dp

/** 速度低于它时画得矮一些，免得几乎没有流量也显得起伏很大。 */
private const val QUIET_SPEED = 10_240.0

/** 一个节点最近一小时的延迟和网速；[drawn] 为假时没有走势可画，只写数值。 */
@Composable
fun NodeTrends(node: Node, trend: NodeTrend?, drawn: Boolean) {
    // 旧版服务器只给平均延迟。
    val lines = node.pings.ifEmpty { listOfNotNull(node.ping?.let { Ping("", "延迟", it, null, null, emptyList()) }) }
    if (lines.isNotEmpty()) BoxWithConstraints(Modifier.padding(top = 5.dp)) {
        val measurer = rememberTextMeasurer()
        val density = LocalDensity.current
        val names = lines.map { it.name }
        // 三格放不下最长的名称时改成两格，不把名称截断。
        val widest = remember(names, density) { names.maxOf { measurer.measure(it, Type.tag).size.width } + measurer.measure("999 ms", Type.tag.digits).size.width }
        val columns = if (with(density) { widest.toDp() } + 4.dp <= (maxWidth - CELL_GAP * 2) / 3) 3 else 2
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            lines.chunked(columns).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(CELL_GAP), verticalAlignment = Alignment.Bottom) {
                    row.forEach { line ->
                        TrendCell(line.name, pingText(line.latest), Modifier.weight(1f), if (line.latest == null) palette.warning else palette.text2) {
                            if (drawn) PingBars(trend?.lines?.get(line.id))
                        }
                    }
                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
    Row(Modifier.padding(top = 5.dp), Arrangement.spacedBy(CELL_GAP), Alignment.Bottom) {
        TrendCell("↓ 下载", speedText((node.netIn ?: 0).toDouble()), Modifier.weight(1f)) { if (drawn) SpeedLine(trend?.netIn.orEmpty(), palette.down) }
        TrendCell("↑ 上传", speedText((node.netOut ?: 0).toDouble()), Modifier.weight(1f)) { if (drawn) SpeedLine(trend?.netOut.orEmpty(), palette.up) }
    }
}

@Composable
private fun TrendCell(name: String, value: String, modifier: Modifier, color: Color = palette.text2, graph: @Composable () -> Unit) =
    Column(modifier.semantics(mergeDescendants = true) {}, Arrangement.spacedBy(3.dp)) {
        CellHead(name, value, color)
        graph()
    }

/** 一格上面的名称和数值，汉字和数字的行高不同，按文字底边对齐。 */
@Composable
fun CellHead(name: String, value: String, color: Color = palette.text2) = Row {
    Label(name, Type.tag, Modifier.weight(1f).alignByBaseline(), palette.text3)
    Label(value, Type.tag.digits, Modifier.alignByBaseline(), color)
}

fun pingText(value: Double?) = if (value == null) "不通" else "${value.roundToInt()} ms"

/** 柱子的高度从 0 算起；平时大约占三分之二，变慢时才会顶到头。 */
fun pingTop(values: List<Double?>): Double {
    val known = values.filterNotNull().sorted()
    return if (known.isEmpty()) 1.0 else maxOf(known.last(), known[known.size / 2] * 1.5, 1.0)
}

/** 每 5 分钟一根，最右边是现在；有不通时标成橙色，整段不通时顶到头。 */
@Composable
private fun PingBars(trend: LineTrend?) {
    val colors = palette
    val values = trend?.values.orEmpty()
    val count = maxOf(values.size, 12)
    val known = values.filterNotNull()
    val cut = trend?.lost.orEmpty().count { it > 0 }
    val summary = when {
        trend == null -> "最近 1 小时没有数据"
        known.isEmpty() -> "最近 1 小时都不通"
        else -> "最近 1 小时最低 ${known.min().roundToInt()}，最高 ${known.max().roundToInt()} 毫秒" + if (cut > 0) "，$cut 段有不通" else ""
    }
    Canvas(Modifier.fillMaxWidth().height(16.dp).semantics { contentDescription = summary }) {
        val gap = 2.dp.toPx()
        val width = (size.width - gap * (count - 1)) / count
        val top = pingTop(values)
        repeat(count) { index ->
            val value = values.getOrNull(index)
            val lost = trend?.lost?.getOrNull(index) ?: 0.0
            val height = when {
                value != null -> (value / top * size.height).toFloat().coerceAtLeast(2.dp.toPx())
                lost > 0 -> size.height
                else -> 1.5.dp.toPx()
            }
            val color = when {
                lost > 0 -> colors.warning
                value == null -> colors.track
                index == count - 1 -> colors.switchOn
                else -> colors.switchOn.copy(alpha = 0.5f)
            }
            drawRoundRect(color, Offset(index * (width + gap), size.height - height), Size(width, height), CornerRadius(1.dp.toPx()))
        }
    }
}

/** 每 2 分钟一个点；漏掉一两个点照样连上，断得久就分成两段。 */
@Composable
private fun SpeedLine(values: List<Double?>, color: Color) {
    val base = palette.track
    val known = values.filterNotNull()
    val summary = if (known.isEmpty()) "最近 1 小时没有数据" else "最近 1 小时平均 ${speedText(known.average())}，最高 ${speedText(known.max())}"
    Canvas(Modifier.fillMaxWidth().height(18.dp).semantics { contentDescription = summary }) {
        val stroke = 1.5.dp.toPx()
        val floor = size.height - stroke / 2
        val top = maxOf(known.maxOrNull() ?: 0.0, QUIET_SPEED)
        if (known.isEmpty()) drawLine(base, Offset(0f, floor), Offset(size.width, floor), stroke)
        parts(values).forEach { part ->
            fun at(index: Int) = Offset(index * size.width / (values.size - 1).coerceAtLeast(1), floor - (values[index]!! / top).toFloat() * (floor - stroke / 2))
            if (part.size == 1) return@forEach drawCircle(color, stroke, at(part[0]))
            val path = Path().apply { part.forEachIndexed { order, index -> at(index).let { if (order == 0) moveTo(it.x, it.y) else lineTo(it.x, it.y) } } }
            val area = Path().apply {
                addPath(path)
                lineTo(at(part.last()).x, size.height)
                lineTo(at(part.first()).x, size.height)
                close()
            }
            drawPath(area, color.copy(alpha = 0.12f))
            drawPath(path, color, style = Stroke(stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

/** 把有数据的位置分成几段，中间最多允许缺两个。 */
fun parts(values: List<Double?>): List<List<Int>> {
    val found = mutableListOf<MutableList<Int>>()
    values.forEachIndexed { index, value ->
        if (value == null) return@forEachIndexed
        val last = found.lastOrNull()
        if (last == null || index - last.last() > 3) found += mutableListOf(index) else last += index
    }
    return found
}
