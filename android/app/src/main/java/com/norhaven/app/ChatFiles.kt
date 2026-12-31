package com.norhaven.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Base64
import androidx.core.content.FileProvider
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import com.norhaven.app.data.ApiException
import com.norhaven.app.data.ChatFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 输入框上面准备发出去的一个文件；[file] 为空时还在交给服务器。 */
data class ChatDraft(val key: Int, val name: String, val kind: String, val thumb: String? = null, val file: ChatFile? = null, val error: String? = null)

/** 读取要发给模型的图片和文件。图片先缩小再发，省流量也省 token。 */
object ChatFiles {
    class Ready(val name: String, val content: ByteArray, val thumb: String?)

    const val MOST = 10
    private const val MAX_BYTES = 20L * 1024 * 1024
    private const val LONGEST = 2048f
    private const val THUMB = 360f

    /** 与 res/xml/shared_files.xml 里的一致。 */
    private const val PHOTOS = "photo"
    private val TOO_BIG = "一个文件最大 ${MAX_BYTES / 1024 / 1024} MB"

    fun isImage(context: Context, uri: Uri, name: String) = (context.contentResolver.getType(uri) ?: Transfers.mimeOf(name)).startsWith("image/")

    /** 拍的照片先放在这里；上一张已经用完，删掉。 */
    fun photo(context: Context): Uri {
        val folder = File(context.cacheDir, PHOTOS)
        folder.deleteRecursively()
        folder.mkdirs()
        return FileProvider.getUriForFile(context, "${context.packageName}.files", File(folder, "照片 ${System.currentTimeMillis()}.jpg"))
    }

    /** 读出 [uri] 的内容，读不了时抛出 [IOException]。 */
    suspend fun read(context: Context, uri: Uri): Ready = withContext(Dispatchers.IO) {
        val (name, size) = Transfers.describe(context, uri)
        try {
            if (isImage(context, uri, name)) picture(context, uri, name) else {
                if ((size ?: 0) > MAX_BYTES) throw ApiException(0, TOO_BIG)
                Ready(name, whole(context, uri), null)
            }
        } catch (_: SecurityException) {
            throw ApiException(0, "没有权限读取，请重新选择")
        }
    }

    /** 有的应用不说多大，边读边数。 */
    private fun whole(context: Context, uri: Uri): ByteArray = (context.contentResolver.openInputStream(uri) ?: throw ApiException(0, "打不开这个文件")).use { source ->
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = source.read(buffer)
            if (count < 0) break
            out.write(buffer, 0, count)
            if (out.size() > MAX_BYTES) throw ApiException(0, TOO_BIG)
        }
        out.toByteArray()
    }

    private fun picture(context: Context, uri: Uri, name: String): Ready {
        val image = try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val (width, height) = fit(info.size.width, info.size.height, LONGEST)
                decoder.setTargetSize(width, height)
            }
        } catch (error: IOException) {
            throw ApiException(0, "打不开这张图片")
        }
        // 透明的地方垫成白色。
        val flat = createBitmap(image.width, image.height).also { Canvas(it).apply { drawColor(Color.WHITE) }.drawBitmap(image, 0f, 0f, null) }
        val (width, height) = fit(flat.width, flat.height, THUMB)
        return Ready(name.substringBeforeLast('.').ifEmpty { "图片" } + ".jpg", jpeg(flat, 88), Base64.encodeToString(jpeg(flat.scale(width, height), 72), Base64.NO_WRAP))
    }

    private fun fit(width: Int, height: Int, longest: Float): Pair<Int, Int> {
        val scale = min(1f, longest / max(width, height))
        return (width * scale).roundToInt().coerceAtLeast(1) to (height * scale).roundToInt().coerceAtLeast(1)
    }

    private fun jpeg(image: Bitmap, quality: Int) = ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()
}
