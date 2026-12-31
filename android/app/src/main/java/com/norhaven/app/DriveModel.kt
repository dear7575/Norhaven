package com.norhaven.app

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.norhaven.app.data.ApiException
import com.norhaven.app.data.DriveFolder
import com.norhaven.app.data.DriveItem
import com.norhaven.app.data.MailSave
import com.norhaven.app.data.addMailSave
import com.norhaven.app.data.deleteMailSave
import com.norhaven.app.data.folder
import com.norhaven.app.data.keepFiles
import com.norhaven.app.data.mailSaves
import com.norhaven.app.data.parentOf
import com.norhaven.app.data.readable
import com.norhaven.app.data.searchDrive
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

/** 网盘：浏览和整理 OpenList 里的文件；上传和下载在 [Transfers] 里。 */
class DriveModel(private val model: AppModel, private val panel: PanelModel) {
    /** 读到过的文件夹，以位置为键；再次打开时先显示上次的内容。 */
    var folders by mutableStateOf<Map<String, DriveFolder>>(emptyMap())
        private set
    var errors by mutableStateOf<Map<String, String>>(emptyMap())
        private set
    var sort by mutableStateOf(model.store.driveSort)
        private set

    /** 首页下半部分显示的文件夹：上次打开的，没有时是第一个存储。 */
    var last by mutableStateOf<String?>(null)
        private set
    var keyword by mutableStateOf("")

    /** 搜到的；为空时还没有搜完。 */
    var found by mutableStateOf<List<DriveItem>?>(null)
        private set
    var searchError by mutableStateOf<String?>(null)
        private set

    /** 点开的文件或文件夹，显示能对它做什么。 */
    var opened by mutableStateOf<DriveItem?>(null)

    /** 自动存附件的发件人，为空时还没读到。 */
    var saves by mutableStateOf<List<MailSave>?>(null)
        private set

    val root get() = folders["/"]

    /** 最上面一层放的是各个存储。 */
    val mounts: List<DriveItem> get() = root?.takeIf { it.mounts }?.items.orEmpty()

    fun clear() {
        folders = emptyMap()
        errors = emptyMap()
        last = null
        keyword = ""
        found = null
        searchError = null
        opened = null
        saves = null
    }

    /** 文件夹总在前面。 */
    fun sorted(items: List<DriveItem>): List<DriveItem> = when (sort) {
        "name" -> items.sortedWith(compareBy({ !it.folder }, { it.name.lowercase() }))
        "size" -> items.sortedWith(compareBy<DriveItem> { !it.folder }.thenByDescending { it.size }.thenBy { it.name.lowercase() })
        else -> items.sortedWith(compareBy<DriveItem> { !it.folder }.thenByDescending { it.at }.thenBy { it.name.lowercase() })
    }

    fun sortBy(value: String) {
        sort = value
        model.store.driveSort = value
    }

    /** 首页：各个存储，以及上次打开的文件夹。 */
    suspend fun load() {
        val service = panel.service?.id ?: return
        val fresh = model.refreshing
        read("/", fresh)
        if (panel.service?.id != service) return
        val top = root ?: return
        if (!top.mounts) {
            last = null
            return
        }
        val known = model.store.driveFolder(service)?.takeIf { path -> top.items.any { path == it.path || path.startsWith("${it.path}/") } }
        val target = known ?: top.items.firstOrNull()?.path
        last = target
        if (target == null) return
        read(target, fresh)
        // 上次打开的已经删掉了，换成它所在的存储。
        if (known != null && errors[known] != null && folders[known] == null) {
            model.store.openDrive(service, "/${known.trim('/').substringBefore('/')}")
            last = "/${known.trim('/').substringBefore('/')}".also { read(it, false) }
        }
    }

    /** 读取一个文件夹；[fresh] 让 OpenList 重新去存储里读一次。 */
    suspend fun read(path: String, fresh: Boolean = false) {
        val service = panel.service?.id ?: return
        val api = model.api() ?: return
        try {
            val folder = api.folder(service, path, fresh)
            if (panel.service?.id != service) return
            folders = folders + (path to folder)
            errors = errors - path
        } catch (error: IOException) {
            if (panel.service?.id != service) return
            // 文件夹已经不在了，不再显示原来的内容。
            if ((error as? ApiException)?.code == 404) folders = folders - path
            errors = errors + (path to model.failure(error))
        }
    }

    /** 记下打开过的文件夹，回到首页时接着看。 */
    fun visit(path: String) {
        if (path == "/") return
        panel.service?.id?.let { model.store.openDrive(it, path) }
        last = path
    }

    suspend fun search() {
        val word = keyword.trim()
        searchError = null
        if (word.isEmpty()) {
            found = null
            return
        }
        val service = panel.service?.id ?: return
        val api = model.api() ?: return
        try {
            found = api.searchDrive(service, "/", word)
        } catch (error: IOException) {
            found = emptyList()
            searchError = error.readable()
        }
    }

    // ---------- 整理 ----------

    suspend fun makeFolder(parent: String, name: String): String? {
        val path = com.norhaven.app.data.within(parent, name.trim())
        return panel.send("POST", "mkdir", JSONObject().put("path", path), "已新建 ${name.trim()}")
    }

    suspend fun rename(item: DriveItem, name: String): String? =
        panel.send("POST", "rename", JSONObject().put("path", item.path).put("name", name.trim()), "已改名").also { if (it == null) gone(item) }

    /** 移动或复制到 [target]。 */
    suspend fun move(item: DriveItem, target: String, copy: Boolean): String? {
        var later = false
        val body = JSONObject().put("folder", item.parent).put("names", JSONArray(listOf(item.name))).put("to", target)
        val failed = panel.send("POST", if (copy) "copy" else "move", body) { later = (it as? JSONObject)?.optBoolean("later") == true }
        if (failed != null) return failed
        // 跨存储的要在后台慢慢传，马上还看不到。
        model.show(if (later) "正在后台${if (copy) "复制" else "移动"}，过一会儿能看到" else if (copy) "已复制" else "已移动")
        if (!copy && !later) gone(item)
        return null
    }

    suspend fun remove(item: DriveItem): String? =
        panel.send("POST", "remove", JSONObject().put("folder", item.parent).put("names", JSONArray(listOf(item.name))), "已删除 ${item.name}").also { if (it == null) gone(item) }

    /** 文件不在原来的位置了：先从列表里去掉，正看着这个文件夹的话退回上一级。 */
    private fun gone(item: DriveItem) {
        folders = folders.filterKeys { it != item.path && !it.startsWith("${item.path}/") }.mapValues { (path, folder) ->
            if (path == item.parent) DriveFolder(path, folder.items.filter { it.name != item.name }, folder.write, folder.mounts) else folder
        }
        found = found?.filter { it.path != item.path }
        val service = panel.service?.id
        if (service != null && last?.let { it == item.path || it.startsWith("${item.path}/") } == true) {
            model.store.openDrive(service, item.parent)
            last = item.parent.takeIf { it != "/" }
        }
        val inside = panel.pages.indexOfFirst { it.page == "list" && (it.id == item.path || it.id.orEmpty().startsWith("${item.path}/")) }
        if (inside >= 0) panel.backTo(inside)
    }

    fun open(item: DriveItem) {
        if (item.folder) panel.go("list", item.path) else opened = item
    }

    /** 把手机里的文件传到 [folder]。 */
    fun upload(folder: String, uris: List<Uri>) {
        val service = panel.service?.id ?: return
        model.store.usePlace(service, folder)
        Transfers.upload(model.getApplication(), service, folder, uris)
    }

    // ---------- 邮件附件 ----------

    suspend fun loadSaves() {
        val service = panel.service?.id ?: return
        model.attempt { model.api()?.mailSaves(service)?.let { if (panel.service?.id == service) saves = it } }
    }

    suspend fun removeSave(save: MailSave): String? {
        val service = panel.service?.id ?: return "这个服务已关闭"
        return model.action { saves = it.deleteMailSave(service, save.id) }
    }

    /** 把邮件 [message] 里的 [parts] 存进 [drive] 的 [folder]；[sender] 不为空时，以后这个发件人的都存。 */
    suspend fun keep(drive: String, folder: String, mail: String, message: String, parts: List<String>, sender: String?): String? = model.action { api ->
        if (parts.isNotEmpty()) api.keepFiles(drive, folder, mail, message, parts)
        model.store.usePlace(drive, folder)
        if (sender != null) saves = api.addMailSave(drive, mail, sender, folder)
        model.show(if (parts.isEmpty()) "以后会自动存" else "已存 ${parts.size} 个文件")
        if (panel.service?.id == drive) panel.reload()
    }

    companion object {
        /** 能存文件的网盘。 */
        fun of(model: AppModel) = model.hub.services.orEmpty().filter { it.kind == "openlist" && it.enabled && it.viewable }

        /** 可以选的位置：最近存过的，没有时是上次打开的文件夹。 */
        fun places(model: AppModel, drive: String): List<String> = model.store.drivePlaces(drive).ifEmpty { listOfNotNull(model.store.driveFolder(drive)?.takeIf { parentOf(it) != it }) }
    }
}
