package com.norhaven.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.icu.lang.UCharacter
import android.icu.lang.UProperty
import android.icu.text.BreakIterator
import androidx.annotation.ColorInt
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.VectorPath
import androidx.compose.ui.graphics.vector.toPath
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.createBitmap
import com.norhaven.app.Pictures
import com.norhaven.app.data.Look
import kotlin.math.max

/** 模块的样子。[art] 是选的表情或图片，没有时画 [icon]；[own] 是自己调的颜色，没有时用 [hue]。 */
data class Face(val icon: ImageVector, val hue: Hue, val art: String = "", val own: String = "")

/** 自己选的优先，没选的用服务器分的颜色，再没有就用 [usual]；不认识的当作没选。 */
fun Look?.or(usual: Face) = Face(
    Sign.of(this?.icon)?.glyph ?: usual.icon, hueOf(this?.hue) ?: hueOf(this?.auto) ?: usual.hue,
    this?.icon?.takeIf { it.startsWith(Look.EMOJI) || Look.pictureOf(it) != null } ?: usual.art, this?.hue?.takeIf(OwnColor::fits) ?: usual.own,
)

/** 模块的图标：图标或表情配底色，图片占满整块；[picture] 是还没保存的图片。 */
@Composable
fun FaceTile(face: Face, size: Dp = 38.dp, dot: Color? = null, picture: Bitmap? = null) {
    val photo = picture ?: Look.pictureOf(face.art)?.let(Pictures::of)
    if (photo != null) return Box {
        Box(Modifier.size(size).clip(RoundedCornerShape(size * 0.28f)).background(if (palette.dark) Color(0xFFECECEF) else Color.White)) {
            Image(remember(photo) { photo.asImageBitmap() }, null, Modifier.fillMaxSize(), filterQuality = FilterQuality.Medium)
        }
        if (dot != null) StatusDot(dot)
    }
    TintTile(tintOf(face), size, dot) { tint ->
        if (face.art.startsWith(Look.EMOJI)) Label(face.art.removePrefix(Look.EMOJI), Type.row.copy(fontSize = (size.value * 0.52f).sp, lineHeight = (size.value * 0.7f).sp), Modifier.clearAndSetSemantics {}, tint)
        else Glyph(face.icon, size * 0.47f, tint = tint)
    }
}

/** 底色和图标的颜色。 */
@Composable
internal fun tintOf(face: Face): Pair<Color, Color> = if (face.own.isEmpty()) tintOf(face.hue.ordinal) else OwnColor.tint(face.own, palette.dark).let { (back, front) -> Color(back) to Color(front) }

// ---------- 自己调的颜色 ----------

/** 自己调的颜色，存成 #rrggbb：只用它的色相和鲜艳程度，深浅由 App 定，在浅色和深色下都看得清。 */
object OwnColor {
    /** 可以选的色相；两头的红色留给告警。 */
    val TURNS = 20..335
    private val shape = Regex("#[0-9a-f]{6}")
    private const val CLEAR = 4.5

    fun fits(value: String) = shape.matches(value)

    /** [turn] 是色相，[depth] 是鲜艳程度，百分之几。 */
    fun of(turn: Int, depth: Int): String = "#%06x".format(front(turn.toFloat(), depth / 100f) and 0xFFFFFF)

    /** 色相和鲜艳程度；不是自己调的颜色时为空。 */
    fun read(value: String): Pair<Int, Int>? = if (!fits(value)) null else parts(value).let { (turn, depth) -> Math.round(turn).coerceIn(TURNS) to Math.round(depth * 100) }

    private fun parts(value: String) = FloatArray(3).also { ColorUtils.colorToHSL(value.drop(1).toInt(16) or (0xFF shl 24), it) }.let { it[0] to it[1] }

    @ColorInt
    private fun color(turn: Float, depth: Float, light: Float) = ColorUtils.HSLToColor(floatArrayOf(turn, depth, light))

    @ColorInt
    private fun back(turn: Float, depth: Float) = color(turn, depth * 0.75f, 0.93f)

    /** 从亮往暗找，直到在 [over] 上看得清。 */
    @ColorInt
    private fun clear(turn: Float, depth: Float, over: Int): Int =
        generateSequence(0.5f) { it - 0.02f }.takeWhile { it > 0f }.map { color(turn, depth, it) }.firstOrNull { ColorUtils.calculateContrast(over, it) >= CLEAR } ?: color(turn, depth, 0.1f)

    @ColorInt
    private fun front(turn: Float, depth: Float) = clear(turn, depth, back(turn, depth))

    /** 底色和字色。 */
    fun tint(value: String, dark: Boolean): Pair<Int, Int> {
        val (turn, depth) = parts(value)
        return if (dark) ColorUtils.blendARGB(clear(turn, depth * 0.8f, android.graphics.Color.WHITE), android.graphics.Color.BLACK, 0.28f) to android.graphics.Color.WHITE else back(turn, depth) to front(turn, depth)
    }

    /** 直接画在浅色和深色底上时的颜色。 */
    fun ink(value: String): Pair<Int, Int> = tint(value, false).let { (back, front) -> front to ColorUtils.blendARGB(back, front, 0.5f) }
}

// ---------- 表情 ----------

private fun isEmoji(text: String) = text.codePoints().anyMatch { it > 0xFF && UCharacter.hasBinaryProperty(it, UProperty.EMOJI) }

/** [text] 里最后一个表情，没有时为空；几个字符合成的也算一个。 */
fun lastEmoji(text: String): String? {
    val cuts = BreakIterator.getCharacterInstance().apply { setText(text) }
    val found = generateSequence(cuts.first()) { cuts.next().takeIf { it != BreakIterator.DONE } }.zipWithNext { from, to -> text.substring(from, to) }.lastOrNull(::isEmoji)
    return found?.takeIf { it.codePointCount(0, it.length) <= 24 }
}

// ---------- 桌面组件 ----------

/** 画在桌面组件上的图标和它在浅色、深色底上的颜色；颜色为空的是表情和图片，原样显示。 */
class WidgetSign(val image: Bitmap, val ink: Pair<Int, Int>?)

/** [look] 在桌面组件上的样子，图片还没有下载时为空。 */
fun widgetSign(context: Context, look: Look?): WidgetSign? {
    val icon = look?.icon ?: return null
    val side = (22 * context.resources.displayMetrics.density).toInt().coerceIn(22, 96)
    Look.pictureOf(icon)?.let { digest -> return Pictures.read(context, digest)?.let { WidgetSign(rounded(it, side), null) } }
    if (icon.startsWith(Look.EMOJI)) return WidgetSign(emoji(icon.removePrefix(Look.EMOJI), side), null)
    val ink = if (OwnColor.fits(look.hue)) OwnColor.ink(look.hue) else hueOf(look.hue)?.let(::inkOf)
    return Sign.of(icon)?.let { WidgetSign(draw(it.glyph, side), ink ?: inkOf(Hue.GRAY)) }
}

private fun draw(icon: ImageVector, side: Int): Bitmap = createBitmap(side, side).also { image ->
    val scale = side / icon.viewportWidth
    val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = android.graphics.Color.WHITE
    }
    val canvas = Canvas(image).apply { scale(scale, scale) }
    icon.root.filterIsInstance<VectorPath>().forEach { part ->
        pen.strokeWidth = part.strokeLineWidth
        canvas.drawPath(part.pathData.toPath().asAndroidPath(), pen)
    }
}

private fun emoji(text: String, side: Int): Bitmap = createBitmap(side, side).also { image ->
    val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = side * 0.82f
        textAlign = Paint.Align.CENTER
    }
    Canvas(image).drawText(text, side / 2f, side / 2f - (pen.ascent() + pen.descent()) / 2, pen)
}

private fun rounded(photo: Bitmap, side: Int): Bitmap = createBitmap(side, side).also { image ->
    val scale = side / max(photo.width, photo.height).toFloat()
    val pen = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        shader = BitmapShader(photo, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply { setLocalMatrix(Matrix().apply { setScale(scale, scale) }) }
    }
    Canvas(image).drawRoundRect(RectF(0f, 0f, side.toFloat(), side.toFloat()), side * 0.28f, side * 0.28f, pen)
}
