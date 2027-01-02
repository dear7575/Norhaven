package com.norhaven.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.RectF
import android.net.Uri
import androidx.compose.runtime.mutableStateMapOf
import androidx.core.graphics.alpha
import androidx.core.graphics.get
import com.norhaven.app.data.Api
import com.norhaven.app.data.Look
import com.norhaven.app.data.NoticeSource
import com.norhaven.app.widget.Glass
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 给模块选的图片：原件在服务器上，手机里留一份；编号由内容决定，换了图片编号就变。 */
object Pictures {
    private const val SIDE = 128
    private const val LONGEST = 1024
    private val ready = mutableStateMapOf<String, Bitmap>()

    private fun folder(context: Context) = File(context.filesDir, "faces")

    private fun file(context: Context, digest: String) = File(folder(context), "$digest.png")

    /** 已经读到的图片，界面随它更新。 */
    fun of(digest: String): Bitmap? = ready[digest]

    fun read(context: Context, digest: String): Bitmap? = ready[digest] ?: file(context, digest).takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path) }

    /** 准备好 [sources] 用到的图片，手机里没有的去下载；不再用的删掉。没下载成的先显示原来的图标。 */
    suspend fun sync(context: Context, api: Api, sources: List<NoticeSource>) {
        val wanted = sources.mapNotNull { one -> Look.pictureOf(one.look?.icon)?.let { it to one.id } }.toMap()
        withContext(Dispatchers.IO) { folder(context).listFiles { one -> one.nameWithoutExtension !in wanted }?.forEach(File::delete) }
        ready.keys.toList().filter { it !in wanted }.forEach(ready::remove)
        for ((digest, source) in wanted) {
            if (digest in ready) continue
            val image = withContext(Dispatchers.IO) {
                read(context, digest) ?: try {
                    val raw = api.picture(source)
                    BitmapFactory.decodeByteArray(raw, 0, raw.size)?.also {
                        folder(context).mkdirs()
                        file(context, digest).writeBytes(raw)
                    }
                } catch (_: IOException) {
                    null
                }
            }
            if (image != null) ready[digest] = image
        }
    }

    /** 退出登录时全部删掉。 */
    fun clear(context: Context) {
        ready.clear()
        folder(context).deleteRecursively()
    }

    // ---------- 选图片 ----------

    /** 打开相册里的一张；不是图片或读不到时抛出 [IOException]。 */
    fun open(context: Context, uri: Uri): Bitmap = try {
        decode(ImageDecoder.createSource(context.contentResolver, uri))
    } catch (error: SecurityException) {
        throw IOException(error)
    }

    /** 打开网站的图标。 */
    fun open(raw: ByteArray): Bitmap = decode(ImageDecoder.createSource(ByteBuffer.wrap(raw)))

    private fun decode(source: ImageDecoder.Source): Bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val scale = min(1f, LONGEST / max(info.size.width, info.size.height).toFloat())
        decoder.setTargetSize((info.size.width * scale).roundToInt().coerceAtLeast(1), (info.size.height * scale).roundToInt().coerceAtLeast(1))
    }

    /** 缩成存上去的大小，不是方形的两边留空；四角透明的往里收一点，免得被圆角切掉。 */
    fun fit(image: Bitmap): Bitmap {
        val longest = max(image.width, image.height).toFloat()
        val corners = listOf(0 to 0, image.width - 1 to 0, 0 to image.height - 1, image.width - 1 to image.height - 1)
        val room = if (corners.all { (x, y) -> image[x, y].alpha < 128 }) longest * 1.16f else longest
        return Glass.crop(image, RectF((image.width - room) / 2, (image.height - room) / 2, (image.width + room) / 2, (image.height + room) / 2), SIDE, SIDE)
    }

    /** 取 [area] 这一块。 */
    fun cut(image: Bitmap, area: RectF): Bitmap = Glass.crop(image, area, SIDE, SIDE)

    /** 存上去的内容。 */
    fun pack(image: Bitmap): ByteArray = ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
}
