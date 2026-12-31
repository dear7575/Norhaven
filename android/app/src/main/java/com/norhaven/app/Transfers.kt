package com.norhaven.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.norhaven.app.data.Api
import com.norhaven.app.data.ApiException
import com.norhaven.app.data.DriveItem
import com.norhaven.app.data.OutOfReach
import com.norhaven.app.data.Store
import com.norhaven.app.data.cloudState
import com.norhaven.app.data.driveLink
import com.norhaven.app.data.readable
import com.norhaven.app.data.within
import com.norhaven.app.notify.TransferService
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.ProtocolException
import java.net.URLConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class TransferState { WAITING, RUNNING, CLOUD, DONE, FAILED }

/**
 * 正在传或传过的一个文件；[service] 是哪个网盘，[folder] 是它在网盘里的位置。
 * [uri] 是要上传的内容，为空时是下载；[view] 表示下载好就打开，不存进“下载”。
 */
class Transfer(val id: Int, val service: String, name: String, val folder: String, size: Long?, val uri: Uri? = null, val view: Boolean = false) {
    var name by mutableStateOf(name)
        internal set
    var size by mutableStateOf(size)
        internal set
    var done by mutableLongStateOf(0)
        internal set
    var state by mutableStateOf(TransferState.WAITING)
        internal set
    var error by mutableStateOf<String?>(null)
        internal set

    /** 手机取不到，可以改由服务器转发。 */
    var canRelay by mutableStateOf(false)
        internal set
    internal var relay = false

    /** 网盘自己接着传时的进度。 */
    var cloud by mutableStateOf(0.0)
        internal set

    val up get() = uri != null
    val live get() = state != TransferState.DONE && state != TransferState.FAILED
    val share get() = if (state == TransferState.CLOUD) cloud else size?.takeIf { it > 0 }?.let { (done.toDouble() / it).coerceIn(0.0, 1.0) } ?: 0.0
}

/** 网盘的上传和下载：各排一队，一个一个来。退到后台也接着传，由 [TransferService] 在通知栏显示进度。 */
object Transfers {
    var items by mutableStateOf<List<Transfer>>(emptyList())
        private set

    /** 每传好一个加一，网盘的页面据此刷新。 */
    var finished by mutableIntStateOf(0)
        private set

    /** 下载好、等着打开的文件。 */
    var ready by mutableStateOf<Pair<Transfer, File>?>(null)

    /** 问用户要不要由服务器转发的那一个。 */
    var asking by mutableStateOf<Transfer?>(null)

    val live get() = items.filter { it.live }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val lanes = HashMap<Boolean, Job>()
    private var current = HashMap<Boolean, Pair<Transfer, Job>>()
    private var last = 0

    /** 把手机里的 [uris] 传到网盘的 [folder]。 */
    fun upload(context: Context, service: String, folder: String, uris: List<Uri>) {
        if (uris.isEmpty()) return
        val app = context.applicationContext
        add(app, uris.map { uri -> describe(app, uri).let { (name, size) -> Transfer(++last, service, name, folder, size, uri) } })
    }

    fun download(context: Context, service: String, item: DriveItem, view: Boolean = false) =
        add(context.applicationContext, listOf(Transfer(++last, service, item.name, item.parent, item.size, view = view)))

    /** 重试没传成的；[relay] 表示由服务器转发。 */
    fun retry(context: Context, item: Transfer, relay: Boolean = false) {
        if (item.live) return
        item.relay = relay
        item.canRelay = false
        item.error = null
        item.done = 0
        item.state = TransferState.WAITING
        run(context.applicationContext, listOf(item))
    }

    fun cancel(item: Transfer) {
        items = items - item
        current[item.up]?.takeIf { it.first === item }?.second?.cancel()
    }

    fun cancelAll() = live.forEach(::cancel)

    /** 去掉传完的和没传成的。 */
    fun tidy() {
        items = live
    }

    /** 退出登录时停下来。 */
    fun clear() {
        cancelAll()
        items = emptyList()
        ready = null
        asking = null
    }

    private fun add(app: Context, list: List<Transfer>) {
        items = list.reversed() + items
        run(app, list)
    }

    private fun run(app: Context, list: List<Transfer>) {
        TransferService.start(app, list.mapNotNull { it.uri })
        for (up in list.map { it.up }.toSet()) if (lanes[up]?.isActive != true) lanes[up] = scope.launch {
            while (true) {
                // 新加的在前面，先来的先传。
                val next = items.lastOrNull { it.up == up && it.state == TransferState.WAITING } ?: break
                val job = launch { move(app, next) }
                current[up] = next to job
                job.join()
            }
        }
    }

    private suspend fun move(app: Context, item: Transfer) {
        val api = Store(app).session()?.let { Api(it) }
        item.state = TransferState.RUNNING
        try {
            if (api == null) throw ApiException(0, "请先登录")
            if (item.uri != null) send(app, api, item, item.uri) else fetch(app, api, item)
            item.state = TransferState.DONE
            finished++
        } catch (error: IOException) {
            item.error = when (error) {
                is FileNotFoundException -> "手机里的这个文件打不开了"
                is ProtocolException -> "文件在传的时候变了，请重试"
                else -> error.readable()
            }
            item.canRelay = error is OutOfReach
            item.state = TransferState.FAILED
            if (item.canRelay) asking = item
        } catch (_: SecurityException) {
            item.error = "没有权限读取这个文件，请重新选择"
            item.state = TransferState.FAILED
        }
    }

    /** 界面跟不上每一小块，隔一会儿更新一次。 */
    private fun meter(item: Transfer): (Long) -> Unit {
        var shown = 0L
        return { done ->
            val now = SystemClock.elapsedRealtime()
            if (now - shown > 120 || done == item.size) {
                shown = now
                item.done = done
            }
        }
    }

    private suspend fun send(app: Context, api: Api, item: Transfer, uri: Uri) {
        val (name, task) = api.upload(item.service, within(item.folder, item.name), item.size, { app.contentResolver.openInputStream(uri) ?: throw FileNotFoundException() }, meter(item))
        item.name = name
        if (task == null) return
        item.cloud = 0.0
        item.state = TransferState.CLOUD
        var missed = 0
        while (true) {
            delay(CLOUD_POLL_MS)
            val found = try {
                api.cloudState(item.service, task).also { missed = 0 }
            } catch (error: IOException) {
                // 网络偶尔断一下没关系，一直查不到就不等了。
                if (++missed < CLOUD_TRIES) continue
                throw ApiException(0, "查不到传到网盘的进度，请看看文件在不在（${error.readable()}）")
            }
            item.cloud = found.share
            if (found.state == "done") return
            if (found.state == "failed") throw ApiException(0, "没有传到网盘：${found.error.ifEmpty { "OpenList 没有说明原因" }}")
        }
    }

    private suspend fun fetch(app: Context, api: Api, item: Transfer) {
        val path = within(item.folder, item.name)
        val link = api.driveLink(item.service, path)
        if (link.size > 0) item.size = link.size
        if (item.view) {
            val file = withContext(Dispatchers.IO) {
                val folder = File(app.cacheDir, OPENED)
                // 上次打开的已经看完了。
                folder.deleteRecursively()
                File(folder.apply { mkdirs() }, clean(item.name))
            }
            file.outputStream().use { api.downloadDrive(item.service, path, link, item.relay, it, meter(item)) }
            ready = item to file
            return
        }
        val resolver = app.contentResolver
        val target = withContext(Dispatchers.IO) {
            resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, clean(item.name))
                put(MediaStore.Downloads.MIME_TYPE, mimeOf(item.name))
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            })
        } ?: throw ApiException(0, "无法写入下载目录")
        var fine = false
        try {
            resolver.openOutputStream(target)!!.use { api.downloadDrive(item.service, path, link, item.relay, it, meter(item)) }
            fine = true
        } finally {
            // 取消或失败时，不留下半个文件。
            if (fine) resolver.update(target, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null) else resolver.delete(target, null, null)
        }
    }

    private fun clean(name: String) = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")

    fun mimeOf(name: String): String = URLConnection.guessContentTypeFromName(name) ?: "application/octet-stream"

    /** 文件的名称和大小；有的应用不说多大。 */
    fun describe(context: Context, uri: Uri): Pair<String, Long?> {
        if (uri.scheme == "file") return File(uri.path.orEmpty()).let { it.name to it.length() }
        val found = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { row ->
                if (!row.moveToFirst()) null else row.getString(0) to if (row.isNull(1)) null else row.getLong(1).takeIf { it > 0 }
            }
        }.getOrNull()
        return (found?.first?.trim()?.ifEmpty { null } ?: uri.lastPathSegment?.substringAfterLast('/')?.ifEmpty { null } ?: "文件") to found?.second
    }

    /** 与 res/xml/shared_files.xml 里的一致。 */
    private const val OPENED = "open"
    private const val CLOUD_POLL_MS = 1_500L
    private const val CLOUD_TRIES = 20
}
