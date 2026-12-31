package com.norhaven.app.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.RectF
import android.net.Uri
import android.util.LruCache
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.createBitmap
import com.norhaven.app.R
import java.io.File
import java.io.IOException
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** 玻璃的亮边、流光和折射。安卓不让组件读到后面的壁纸，所以只有自己的图片能在边上弯过去。 */
object Glass {
    /** 边上这么宽的一圈有折射，最边上的往里偏 [BEND]，单位是 dp。 */
    private const val BAND = 20f
    private const val BEND = 30f
    private const val GLOW = 13f
    private const val SHADOW = 0xFF0A1022.toInt()

    /** 光从左上方照过来。 */
    private const val LIGHT_X = 0.55f
    private const val LIGHT_Y = 0.83f

    /** 叠在半透明底色上的亮边、高光和内侧阴影，中间是空的。 */
    fun edge(width: Int, height: Int, radius: Float, density: Float): Bitmap {
        val pixels = IntArray(width * height)
        // 上半边淡淡的反光。
        for (y in 0 until height) for (x in 0 until width) {
            val shine = 0.12f * (1 - (x * 0.35f + y) / (height * 0.8f)).coerceIn(0f, 1f)
            pixels[y * width + x] = ColorUtils.setAlphaComponent(Color.WHITE, (255 * shine).roundToInt())
        }
        ring(width, height, radius, GLOW * density) { at, _, _, d, nx, ny ->
            val away = nx * LIGHT_X + ny * LIGHT_Y
            val near = 1 - d / (GLOW * density)
            var color = pixels[at]
            color = over(SHADOW, 0.20f * near * near * away.coerceAtLeast(0f), color)
            color = over(Color.WHITE, 0.36f * near.pow(2.4f) * (0.4f + 0.6f * (-away).coerceAtLeast(0f)), color)
            pixels[at] = trim(over(Color.WHITE, 0.95f * rim(d, away, density), color), d)
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    /** 把 [base] 做成一块玻璃：蒙上一层让字看得清，边上弯过去，再加亮边。 */
    fun card(base: Bitmap, radius: Float, density: Float, dark: Boolean): Bitmap {
        val width = base.width
        val height = base.height
        val source = IntArray(width * height).also { base.getPixels(it, 0, width, 0, 0, width, height) }
        val cover = cover(dark)
        val veil = veil(base, dark)
        for (at in source.indices) source[at] = ColorUtils.blendARGB(source[at], cover, veil)
        val pixels = source.copyOf()
        val band = min(BAND * density, radius).coerceAtLeast(1f)
        ring(width, height, radius, band) { at, x, y, d, nx, ny ->
            val near = (1 - d / band).coerceIn(0f, 1f)
            val bend = BEND * density * near.pow(2.2f)
            val away = nx * LIGHT_X + ny * LIGHT_Y
            var color = smooth(source, width, height, x - nx * bend, y - ny * bend)
            color = over(SHADOW, 0.14f * near * near * away.coerceAtLeast(0f), color)
            pixels[at] = trim(over(Color.WHITE, (if (dark) 0.75f else 0.95f) * rim(d, away, density), color), d)
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    /** 取两个点之间的颜色，弯过去的地方才没有锯齿。 */
    private fun smooth(source: IntArray, width: Int, height: Int, x: Float, y: Float): Int {
        val left = x.coerceIn(0f, width - 1f)
        val top = y.coerceIn(0f, height - 1f)
        val x0 = left.toInt()
        val y0 = top.toInt()
        val x1 = min(x0 + 1, width - 1)
        val y1 = min(y0 + 1, height - 1)
        val across = left - x0
        return ColorUtils.blendARGB(
            ColorUtils.blendARGB(source[y0 * width + x0], source[y0 * width + x1], across), ColorUtils.blendARGB(source[y1 * width + x0], source[y1 * width + x1], across), top - y0,
        )
    }

    /** 没有图片时的流光：干净的底色，彩色的光沿着边走一圈。 */
    fun flow(width: Int, height: Int, radius: Float, density: Float, night: Boolean): Bitmap {
        val top = if (night) 0xFF1B2130.toInt() else 0xFFFCFDFF.toInt()
        val low = if (night) 0xFF10141E.toInt() else 0xFFF1F4FA.toInt()
        val pixels = IntArray(width * height)
        for (y in 0 until height) pixels.fill(ColorUtils.blendARGB(top, low, y / height.toFloat()), y * width, (y + 1) * width)
        val hues = if (night) NIGHT_HUES else DAY_HUES
        val glow = min(FLOW_GLOW * density, min(width, height) / 2f)
        ring(width, height, radius, glow) { at, x, y, d, nx, ny ->
            // 从左上角开始顺时针，颜色首尾相接。
            val turn = (atan2((y + 0.5f) / height - 0.5f, (x + 0.5f) / width - 0.5f) / (2 * PI.toFloat()) + 1.375f) % 1f * hues.size
            val hue = ColorUtils.blendARGB(hues[turn.toInt() % hues.size], hues[(turn.toInt() + 1) % hues.size], turn - turn.toInt())
            val near = (1 - d / glow).coerceIn(0f, 1f)
            val lit = over(hue, (if (night) 0.62f else 0.70f) * near.pow(2.2f), pixels[at])
            pixels[at] = trim(over(Color.WHITE, (if (night) 0.55f else 0.90f) * rim(d, nx * LIGHT_X + ny * LIGHT_Y, density), lit), d)
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    private const val FLOW_GLOW = 30f
    private val DAY_HUES = intArrayOf(0xFF8FC5FF.toInt(), 0xFFB9A6FF.toInt(), 0xFFFFA9D2.toInt(), 0xFFFFCF9E.toInt(), 0xFF9CE5DA.toInt())
    private val NIGHT_HUES = intArrayOf(0xFF3E86E8.toInt(), 0xFF7A5CF0.toInt(), 0xFFC24B97.toInt(), 0xFFC77B3C.toInt(), 0xFF2F9E97.toInt())

    /** 从图片里取 [area] 这一块；形状和 [width]、[height] 对不上时，取它正中最大的一块。 */
    fun crop(photo: Bitmap, area: RectF, width: Int, height: Int): Bitmap = createBitmap(width, height).also { image ->
        val scale = max(width / area.width(), height / area.height())
        val place = Matrix().apply {
            setTranslate(-area.centerX(), -area.centerY())
            postScale(scale, scale)
            postTranslate(width / 2f, height / 2f)
        }
        Canvas(image).drawBitmap(photo, place, android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
    }

    @ColorInt
    private fun cover(dark: Boolean) = if (dark) 0xFF0A0E16.toInt() else Color.WHITE

    /** 要蒙多厚字才看得清，0 到 1；只有很小一块的亮点或暗点不算。 */
    fun veil(image: Bitmap, dark: Boolean): Float {
        val small = Bitmap.createScaledBitmap(image, SAMPLE, SAMPLE, true)
        val colors = IntArray(SAMPLE * SAMPLE).also { small.getPixels(it, 0, SAMPLE, 0, 0, SAMPLE, SAMPLE) }.sortedBy(Color::luminance)
        val worst = colors[if (dark) colors.size * 95 / 100 else colors.size * 5 / 100]
        val tones = if (dark) DARK else LIGHT
        return (0..STEPS).firstOrNull { step ->
            val back = ColorUtils.setAlphaComponent(ColorUtils.blendARGB(worst, cover(dark), step / STEPS.toFloat()), 255)
            tones.all { (tone, least) -> ColorUtils.calculateContrast(tone, back) >= least }
        }?.let { it / STEPS.toFloat() } ?: 1f
    }

    private const val SAMPLE = 32
    private const val STEPS = 40

    /** 正文、次要文字和红字，和 widget.xml 里的一样；后面是最低对比度。 */
    private val LIGHT = listOf(0xFF1B1F24.toInt() to 4.5, 0xFF4E565F.toInt() to 3.2, 0xFFBA2D28.toInt() to 3.0)
    private val DARK = listOf(0xFFF4F5F6.toInt() to 4.5, 0xFFC3C8CE.toInt() to 3.2, 0xFFFF9790.toInt() to 3.0)

    /** 最外面一圈的亮线，迎光和背光的两角最亮。 */
    private fun rim(d: Float, away: Float, density: Float) = (1.4f - abs(d / density - 0.7f)).coerceIn(0f, 1f) * (0.35f + 0.65f * abs(away).pow(1.3f))

    /** 圆角外面留空，边上半个像素的过渡。 */
    private fun trim(color: Int, d: Float) = ColorUtils.setAlphaComponent(color, (Color.alpha(color) * (d + 0.5f).coerceIn(0f, 1f)).roundToInt())

    private fun over(@ColorInt top: Int, alpha: Float, @ColorInt under: Int) =
        if (alpha <= 0f) under else ColorUtils.compositeColors(ColorUtils.setAlphaComponent(top, (255 * alpha).roundToInt().coerceIn(0, 255)), under)

    /** 依次给出离边不到 [band] 的点和圆角外的点：位置、到边的距离、朝外的方向。 */
    private inline fun ring(width: Int, height: Int, radius: Float, band: Float, draw: (at: Int, x: Int, y: Int, d: Float, nx: Float, ny: Float) -> Unit) {
        val round = min(radius, min(width, height) / 2f)
        val reach = max(band, round)
        for (y in 0 until height) {
            val cy = y + 0.5f - height / 2f
            val whole = y < reach || y >= height - reach
            var x = 0
            while (x < width) {
                // 中间没有要画的，直接跳到右边。
                if (!whole && x >= reach && x < width - reach) x = (width - reach).toInt().coerceAtLeast(x + 1)
                if (x >= width) break
                val cx = x + 0.5f - width / 2f
                val qx = abs(cx) - width / 2f + round
                val qy = abs(cy) - height / 2f + round
                var nx = 0f
                var ny = 0f
                val d: Float
                if (qx > 0 && qy > 0) {
                    val far = hypot(qx, qy)
                    d = round - far
                    nx = qx / far * if (cx < 0) -1 else 1
                    ny = qy / far * if (cy < 0) -1 else 1
                } else if (qx > qy) {
                    d = round - qx
                    nx = if (cx < 0) -1f else 1f
                } else {
                    d = round - qy
                    ny = if (cy < 0) -1f else 1f
                }
                if (d < band) draw(y * width + x, x, y, d, nx, ny)
                x++
            }
        }
    }

    // ---------- 按组件大小画好 ----------

    private val drawn = LruCache<List<Any?>, Bitmap>(4)

    /** [width] 和 [height] 是组件的大小，单位 dp；图片读不出来时为空。 */
    fun backdrop(context: Context, skin: Skin, dark: Boolean, width: Float, height: Float): Bitmap? = sized(context, width, height, dark, skin.image, skin.photo, skin.square, skin.wide) { w, h, radius, density ->
        if (!skin.image) return@sized flow(w, h, radius, density, dark)
        val photo = Photo.read(context, skin.photo) ?: return null
        card(crop(photo, Shape.of(width, height).area(skin, photo), w, h), radius, density, dark)
    }

    fun edge(context: Context, width: Float, height: Float): Bitmap? = sized(context, width, height) { w, h, radius, density -> edge(w, h, radius, density) }

    private inline fun sized(context: Context, width: Float, height: Float, vararg key: Any?, draw: (Int, Int, Float, Float) -> Bitmap): Bitmap {
        val metrics = context.resources.displayMetrics
        // 组件里的图加起来不能超过一屏半，留出余地。
        val most = metrics.widthPixels * metrics.heightPixels * 0.9f
        val density = metrics.density * min(1f, sqrt(most / (width * height * metrics.density * metrics.density)))
        val w = (width * density).roundToInt().coerceAtLeast(1)
        val h = (height * density).roundToInt().coerceAtLeast(1)
        val radius = context.resources.getDimension(R.dimen.widget_radius) * density / metrics.density
        val id = listOf(w, h, radius, *key)
        return drawn.get(id) ?: draw(w, h, radius, density).also { drawn.put(id, it) }
    }
}

/** 用图片的哪一块：[x]、[y] 是正中的位置，千分之几；[zoom] 是放大了百分之几，100 是刚好占满。 */
data class Spot(val x: Int = 500, val y: Int = 500, val zoom: Int = 100) {
    /** 在宽 [width]、高 [height] 的图片上，形状为 [ratio]（宽比高）的一块，不会超出图片。 */
    fun area(width: Int, height: Int, ratio: Float): RectF {
        val w = min(width.toFloat(), height * ratio) * 100 / zoom
        val h = w / ratio
        val left = (width * x / 1000f - w / 2).coerceIn(0f, max(0f, width - w))
        val top = (height * y / 1000f - h / 2).coerceIn(0f, max(0f, height - h))
        return RectF(left, top, left + w, top + h)
    }

    fun save() = "$x,$y,$zoom"

    companion object {
        /** 最多放大到几倍，再大就糊了。 */
        const val MOST = 5f

        /** 从位置的比例和放大倍数得到，超出图片的部分先拉回来。 */
        fun of(x: Float, y: Float, zoom: Float) = Spot((x * 1000).roundToInt().coerceIn(0, 1000), (y * 1000).roundToInt().coerceIn(0, 1000), (zoom * 100).roundToInt().coerceIn(100, (MOST * 100).roundToInt()))

        fun of(saved: List<String>): Spot {
            val part = saved.mapNotNull(String::toIntOrNull)
            return if (part.size == 3 && part[0] in 0..1000 && part[1] in 0..1000 && part[2] in 100..(MOST * 100).roundToInt()) Spot(part[0], part[1], part[2]) else Spot()
        }
    }
}

/** 组件的两种形状，各选图片的一块；[ratio] 是宽比高。 */
enum class Shape(val label: String, val ratio: Float) {
    SQUARE("方形", 1f), WIDE("长条", 2.1f);

    fun spot(skin: Skin) = if (this == SQUARE) skin.square else skin.wide

    fun area(skin: Skin, photo: Bitmap) = spot(skin).area(photo.width, photo.height, ratio)

    companion object {
        fun of(width: Float, height: Float) = if (width / height < 1.5f) SQUARE else WIDE
    }
}

/** 自己选的背景图片，缩小后存在 App 里，不上传。[Skin.photo] 是存的时间，也是文件名。 */
object Photo {
    private const val LONGEST = 1440
    private const val PREFIX = "widget-photo-"

    /** 哪一张、配浅色字是否更清楚。 */
    @Volatile
    private var known: Pair<List<Any>, Boolean>? = null

    private fun file(context: Context, id: Long) = File(context.filesDir, "$PREFIX$id.jpg")

    fun has(context: Context, id: Long) = id > 0 && file(context, id).exists()

    fun read(context: Context, id: Long): Bitmap? = if (!has(context, id)) null else runCatching {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(file(context, id))) { decoder, _, _ -> decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE }
    }.getOrNull()

    /** 蒙得薄一些就能看清的那种字色。只看选中的两块，各个组件用同一种。 */
    fun dark(context: Context, skin: Skin): Boolean {
        val key = listOf<Any>(skin.photo, skin.square, skin.wide)
        known?.let { if (it.first == key) return it.second }
        val photo = read(context, skin.photo) ?: return true
        val parts = Shape.entries.map { Glass.crop(photo, it.area(skin, photo), (60 * it.ratio).roundToInt(), 60) }
        fun veil(dark: Boolean) = parts.sumOf { Glass.veil(it, dark).toDouble() }
        return (veil(true) <= veil(false)).also { known = key to it }
    }

    /** 存下 [uri] 的图片，返回编号；不是图片或读不到时抛出 [IOException]。 */
    fun save(context: Context, uri: Uri): Long {
        val image = try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val scale = min(1f, LONGEST / max(info.size.width, info.size.height).toFloat())
                decoder.setTargetSize((info.size.width * scale).roundToInt().coerceAtLeast(1), (info.size.height * scale).roundToInt().coerceAtLeast(1))
            }
        } catch (error: SecurityException) {
            throw IOException(error)
        }
        // 透明的地方垫成白色。
        val flat = createBitmap(image.width, image.height).also { Canvas(it).apply { drawColor(Color.WHITE) }.drawBitmap(image, 0f, 0f, null) }
        val id = System.currentTimeMillis()
        val target = file(context, id)
        val saved = runCatching { target.outputStream().use { flat.compress(Bitmap.CompressFormat.JPEG, 90, it) } }.getOrDefault(false)
        if (!saved) {
            target.delete()
            throw IOException("存不下图片")
        }
        return id
    }

    /** 只留 [id] 这一张。 */
    fun keep(context: Context, id: Long) {
        context.filesDir.listFiles { file -> file.name.startsWith(PREFIX) && file != file(context, id) }?.forEach(File::delete)
    }
}
