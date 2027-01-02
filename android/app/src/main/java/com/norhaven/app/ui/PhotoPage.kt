package com.norhaven.app.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.norhaven.app.AppModel
import com.norhaven.app.widget.Photo
import com.norhaven.app.widget.Shape
import com.norhaven.app.widget.Spot
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 选用图片的哪一块做组件背景：框不动，拖动和缩放图片；方形和长条的组件各选一次。 */
@Composable
internal fun PhotoPage(model: AppModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val skin = model.framing
    val photo by produceState<Bitmap?>(null, skin?.photo) { value = skin?.let { withContext(Dispatchers.IO) { Photo.read(context, it.photo) } } }
    var shape by remember(skin) { mutableStateOf(Shape.SQUARE) }
    var spots by remember(skin) { mutableStateOf(Shape.entries.associateWith { if (skin == null) Spot() else it.spot(skin) }) }
    // 新选的图片，长条没有单独调过时跟着方形走，多数时候选一次就够。
    var apart by remember(skin) { mutableStateOf(skin != null && skin.photo == model.widgetSkin.photo) }
    PageFrame("选择区域", onBack) {
        val image = photo
        if (skin == null || image == null) {
            item { Loading() }
            return@PageFrame
        }
        block(14.dp) {
            Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(14.dp)) {
                Framer(image, shape, spots.getValue(shape), "图片，框里是${shape.label}组件的背景") { spot ->
                    if (shape == Shape.WIDE) apart = true
                    spots = if (apart) spots + (shape to spot) else Shape.entries.associateWith { spot }
                }
                Segments(Shape.entries.map { it.name to it.label }, shape.name) { shape = Shape.valueOf(it) }
                Label(if (shape == Shape.SQUARE) "用在 2×2 的组件上。拖动图片，双指缩放。" else "用在 4×2、4×1 和 2×1 的组件上。拖动图片，双指缩放。", Type.facts, Modifier.fillMaxWidth(), palette.text3, 2, TextAlign.Center)
                AppButton("使用", Modifier.fillMaxWidth(), ButtonKind.SOLID) { model.usePhoto(skin.copy(square = spots.getValue(Shape.SQUARE), wide = spots.getValue(Shape.WIDE))) }
            }
        }
    }
}

/** 中间是框，外面的部分变暗；图片总是盖满整个框。 */
@Composable
internal fun Framer(photo: Bitmap, shape: Shape, spot: Spot, description: String, onChange: (Spot) -> Unit) = BoxWithConstraints(Modifier.fillMaxWidth()) {
    val image = remember(photo) { photo.asImageBitmap() }
    val density = LocalDensity.current
    val side = constraints.maxWidth.toFloat()
    val frame = remember(side, shape) {
        val w = side * if (shape == Shape.SQUARE) 0.74f else 0.9f
        val h = w / shape.ratio
        Rect(Offset((side - w) / 2, (side - h) / 2), Size(w, h))
    }
    // 正好盖满框时，图片一个点在屏幕上有多大。
    val fit = max(frame.width / photo.width, frame.height / photo.height)
    val change by rememberUpdatedState(onChange)
    val latest by rememberUpdatedState(spot)
    val gesture = Modifier.pointerInput(photo, shape, side) {
        // 位置自己记着，用小数算：慢慢拖不会因为取整不动，拖得快也不用等画面更新。
        val area = latest.area(photo.width, photo.height, shape.ratio)
        var at = Offset(area.centerX(), area.centerY())
        var zoom = latest.zoom / 100f
        detectTransformGestures { centroid, pan, by, _ ->
            val next = (zoom * by).coerceIn(1f, Spot.MOST)
            // 手指下面的那一点，缩放后还在手指下面。
            val hold = centroid - frame.center
            val moved = at + hold / (fit * zoom) - (hold + pan) / (fit * next)
            val half = Offset(frame.width, frame.height) / (2 * fit * next)
            zoom = next
            at = Offset(moved.x.coerceIn(half.x, max(half.x, photo.width - half.x)), moved.y.coerceIn(half.y, max(half.y, photo.height - half.y)))
            change(Spot.of(at.x / photo.width, at.y / photo.height, zoom))
        }
    }
    Canvas(Modifier.fillMaxWidth().height(with(density) { side.toDp() }).clip(RoundedCornerShape(16.dp)).then(gesture).semantics { contentDescription = description }) {
        drawRect(Color(0xFF15181E))
        val area = spot.area(photo.width, photo.height, shape.ratio)
        val scale = frame.width / area.width()
        drawImage(
            image, dstOffset = IntOffset((frame.left - area.left * scale).roundToInt(), (frame.top - area.top * scale).roundToInt()),
            dstSize = IntSize((photo.width * scale).roundToInt(), (photo.height * scale).roundToInt()), filterQuality = FilterQuality.Medium,
        )
        val hole = RoundRect(frame, CornerRadius(26.dp.toPx()))
        drawPath(Path().apply {
            fillType = PathFillType.EvenOdd
            addRect(Rect(Offset.Zero, size))
            addRoundRect(hole)
        }, Color.Black.copy(alpha = 0.55f))
        drawPath(Path().apply { addRoundRect(hole) }, Color.White, style = Stroke(1.5.dp.toPx()))
    }
}
