package com.norhaven.app.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.LinearGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.net.Uri
import android.util.LruCache
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.createBitmap
import com.norhaven.app.R
import java.io.File
import java.io.IOException
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** 玻璃的亮边、流光和折射。安卓不让组件读到后面的壁纸，所以只有自带的背景能在边上弯过去。 */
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

    /** 斜着的几道光。 */
    fun flow(width: Int, height: Int, night: Boolean): Bitmap = createBitmap(width, height).also { image ->
        val canvas = Canvas(image)
        val w = width.toFloat()
        val h = height.toFloat()
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.DITHER_FLAG)
        fun fill(shader: Shader) = canvas.drawPaint(paint.apply { this.shader = shader })
        val base = if (night) intArrayOf(0xFF1C2440.toInt(), 0xFF35294A.toInt(), 0xFF141A30.toInt()) else intArrayOf(0xFFDDEBFF.toInt(), 0xFFF8DFD6.toInt(), 0xFFE8E4F8.toInt())
        fill(LinearGradient(0f, 0f, w, 0f, base[0], base[1], Shader.TileMode.CLAMP))
        fill(LinearGradient(0f, 0f, 0f, h, ColorUtils.setAlphaComponent(base[2], 0), base[2], Shader.TileMode.CLAMP))
        val band = if (night) intArrayOf(0xFF7F9FDC.toInt(), 0xFF4A55A6.toInt(), 0xFF332F70.toInt(), 0xFF191C42.toInt()) else intArrayOf(0xFFFFF6E8.toInt(), 0xFFF6D3E6.toInt(), 0xFFC3B2EC.toInt(), 0xFF9294D4.toInt())
        // 沿着垂直于光带的方向，从左上角到右下角。
        val long = w * SLOPE_X + h * SLOPE_Y
        for ((start, size) in listOf(0.30f to 0.17f, 0.47f to 0.25f)) {
            val line = 1.2f / long
            val stops = floatArrayOf(start - line, start, start + size * 0.16f, start + size * 0.55f, start + size * 0.96f, start + size)
            val colors = intArrayOf(ColorUtils.setAlphaComponent(band[0], 0), band[0], band[1], band[2], band[3], ColorUtils.setAlphaComponent(band[3], 0))
            fill(LinearGradient(0f, 0f, SLOPE_X * long, SLOPE_Y * long, colors, stops, Shader.TileMode.CLAMP))
        }
    }

    private const val SLOPE_X = 0.44f
    private const val SLOPE_Y = 0.898f

    /** 取图片正中、比例合适的一块。 */
    fun crop(photo: Bitmap, width: Int, height: Int): Bitmap = createBitmap(width, height).also { image ->
        val scale = max(width / photo.width.toFloat(), height / photo.height.toFloat())
        val w = photo.width * scale
        val h = photo.height * scale
        val place = RectF((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
        Canvas(image).drawBitmap(photo, Rect(0, 0, photo.width, photo.height), place, android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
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
    fun backdrop(context: Context, skin: Skin, dark: Boolean, width: Float, height: Float): Bitmap? = sized(context, width, height, skin.back, dark, skin.photo) { w, h, radius, density ->
        val base = if (skin.back == Skin.Back.PHOTO) crop(Photo.read(context, skin.photo) ?: return null, w, h) else flow(w, h, dark)
        card(base, radius, density, dark)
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

/** 自己选的背景图片，缩小后存在 App 里，不上传。[Skin.photo] 是存的时间，也是文件名。 */
object Photo {
    private const val LONGEST = 1440
    private const val PREFIX = "widget-photo-"

    /** 哪一张、配浅色字是否更清楚。 */
    @Volatile
    private var known: Pair<Long, Boolean>? = null

    private fun file(context: Context, id: Long) = File(context.filesDir, "$PREFIX$id.jpg")

    fun has(context: Context, id: Long) = id > 0 && file(context, id).exists()

    fun read(context: Context, id: Long): Bitmap? = if (!has(context, id)) null else runCatching {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(file(context, id))) { decoder, _, _ -> decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE }
    }.getOrNull()

    /** 蒙得薄一些就能看清的那种字色。 */
    fun dark(context: Context, id: Long): Boolean {
        known?.let { if (it.first == id) return it.second }
        val photo = read(context, id) ?: return true
        return (Glass.veil(photo, dark = true) <= Glass.veil(photo, dark = false)).also { known = id to it }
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
