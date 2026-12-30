package com.norhaven.app

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import com.norhaven.app.data.ApiException
import com.norhaven.app.data.AppRelease
import com.norhaven.app.data.ReleaseList
import com.norhaven.app.data.compareVersions
import com.norhaven.app.data.serverBehind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException

/** 检查、下载和安装 App 的新版本。版本信息由 Norhaven 服务器查好，安装包由手机直接从 GitHub 下载。 */
class UpdateModel(private val model: AppModel, private val scope: CoroutineScope) {
    private val folder = File(model.getApplication<android.app.Application>().cacheDir, FOLDER)

    var found by mutableStateOf<ReleaseList?>(null)
        private set
    var checking by mutableStateOf(false)
        private set

    /** 比现在用的新的版本，没有时为空。 */
    val latest: AppRelease? get() = found?.items?.firstOrNull()?.takeIf { compareVersions(it.version, BuildConfig.VERSION_NAME) > 0 }

    /** 服务器太旧，新功能用不了。 */
    val serverOld: Boolean get() = found?.server?.let { serverBehind(it, latest?.version ?: BuildConfig.VERSION_NAME) } == true

    var remind by mutableStateOf(model.store.updateRemind)
        private set

    /** 已经下载的字节数，没有在下载时为空。 */
    var received by mutableStateOf<Long?>(null)
        private set

    /** 没有下载完的原因。 */
    var problem by mutableStateOf<String?>(null)
        private set

    /** 直接下载没有成功或被取消，可以改从服务器下载。 */
    var canRelay by mutableStateOf(false)
        private set

    /** 下载好、核对过的安装包。 */
    var ready by mutableStateOf<File?>(null)
        private set

    /** 正在提醒的新版本。 */
    var asking by mutableStateOf<AppRelease?>(null)
        private set

    /** 刚下载好，还没有问过要不要安装。 */
    var offering by mutableStateOf(false)
        private set

    /** 每次打开 App 有一次提醒的机会，记下打开的时间；从通知等处进来时没有。 */
    private var openedAt by mutableStateOf<Long?>(SystemClock.elapsedRealtime())
    private var checkedAt = 0L
    private var checkJob: Job? = null
    private var download: Job? = null

    /** App 回到屏幕上；[plain] 为假表示是来看某一项内容的，不打扰。 */
    fun opened(plain: Boolean) {
        openedAt = if (plain) SystemClock.elapsedRealtime() else null
        if (model.session != null) check()
    }

    /** [now] 表示用户点了检查；否则隔一阵才查一次。 */
    fun check(now: Boolean = false) {
        val api = model.api() ?: return
        if (checking || !now && found?.problem == null && checkedAt > 0 && SystemClock.elapsedRealtime() - checkedAt < CHECK_EVERY_MS) return
        checking = true
        checkJob = scope.launch {
            try {
                val next = api.releases(now)
                // 这次没查到时，保留上次查到的版本。
                found = if (next.problem != null) next.copy(items = found?.items.orEmpty()) else next
                checkedAt = SystemClock.elapsedRealtime()
                // 没有新版本，这次打开就不用提醒了，免得过一会突然弹出来。
                if (latest == null) openedAt = null
                tidy()
            } catch (error: IOException) {
                val old = (error as? ApiException)?.code == 404
                val server = if (old) runCatching { api.serverVersion() }.getOrNull() else found?.server
                found = ReleaseList(found?.items.orEmpty(), server, if (old) OLD_SERVER else model.failure(error))
            } finally {
                checking = false
            }
        }
    }

    /** 该不该提醒：[clear] 表示没有打开别的内容。只在刚打开 App 时提醒，错过就等下次。 */
    fun consider(clear: Boolean) {
        val at = openedAt ?: return
        val release = latest ?: return
        openedAt = null
        if (clear && remind && received == null && ready == null && model.store.skippedUpdate != release.version && SystemClock.elapsedRealtime() - at < ASK_WITHIN_MS) asking = release
    }

    /** 有没有还没用掉的提醒机会。 */
    val waiting: Boolean get() = openedAt != null && latest != null

    /** 以后再说：同一个版本不再提醒。 */
    fun later() {
        asking?.let { model.store.skippedUpdate = it.version }
        asking = null
        offering = false
    }

    fun setReminder(on: Boolean) {
        remind = on
        model.store.updateRemind = on
    }

    /** 开始下载，已经下载好时直接安装；[relay] 表示从 Norhaven 服务器下载。 */
    fun start(relay: Boolean = false) {
        val release = latest ?: return
        val api = model.api() ?: return
        asking = null
        if (ready != null) return install()
        if (received != null) return
        problem = null
        received = 0
        canRelay = true
        download = scope.launch {
            val part = File(folder, "${release.version}.part")
            try {
                folder.mkdirs()
                api.downloadRelease(release, part, relay) { received = it }
                val target = File(folder, name(release))
                if (!part.renameTo(target)) throw IOException("没有空间保存安装包")
                ready = target
                offering = true
                canRelay = false
            } catch (error: IOException) {
                problem = model.failure(error)
            } finally {
                part.delete()
                received = null
            }
        }
    }

    fun cancel() {
        download?.cancel()
    }

    /** 交给系统安装，由用户在系统界面里确认。 */
    fun install() {
        offering = false
        val file = ready?.takeIf { it.exists() }
        if (file == null) {
            ready = null
            return model.show("安装包已被清理，请重新下载")
        }
        val app = model.getApplication<android.app.Application>()
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(FileProvider.getUriForFile(app, "${app.packageName}.files", file), "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            app.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            model.show("系统不允许安装应用")
        }
    }

    /** 退出登录时停下来；下载好的安装包留着。 */
    fun clear() {
        checkJob?.cancel()
        download?.cancel()
        found = null
        checking = false
        checkedAt = 0
        asking = null
        offering = false
        problem = null
        canRelay = false
        ready = null
    }

    /** 找回上次下载好的安装包，删掉已经用不上的。 */
    private fun tidy() {
        if (received != null) return
        val wanted = latest?.let { release -> File(folder, name(release)).takeIf { it.length() == release.size } }
        folder.listFiles()?.forEach { if (it != wanted) it.delete() }
        ready = wanted
    }

    private fun name(release: AppRelease) = "Norhaven-${release.version}.apk"

    companion object {
        const val OLD_SERVER = "服务器版本较旧，请先更新服务器镜像"

        /** 与 res/xml/shared_files.xml 里的一致。 */
        private const val FOLDER = "update"
        private const val CHECK_EVERY_MS = 30 * 60_000L

        /** 服务器查得慢时，用户已经在做别的事，不再弹出。 */
        private const val ASK_WITHIN_MS = 10_000L
    }
}
