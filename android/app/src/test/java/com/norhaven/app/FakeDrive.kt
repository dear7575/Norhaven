package com.norhaven.app

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** 示例服务器里的 OpenList：三个存储，只有本地硬盘知道容量。 */
class FakeDrive(private val now: Instant) {
    /** 以完整位置为键；文件夹的内容为空。 */
    val files = java.util.concurrent.ConcurrentSkipListMap<String, JSONObject>()
    val content = ConcurrentHashMap<String, ByteArray>()
    val saves = CopyOnWriteArrayList<JSONObject>()
    val bodies = ConcurrentHashMap<String, JSONObject>()

    /** 移动和复制是在后台慢慢做的。 */
    var later = false
    var indexed = true
    var write = true

    /** 存到网盘时，OpenList 自己接着传的进度，依次给出。 */
    var steps = listOf<Int>()
    var failed = ""

    init {
        add("/本地硬盘", null, 0, "folder").put("used", 412L shl 30).put("total", 960L shl 30)
        add("/对象存储", null, 0, "folder")
        add("/相册备份", null, 0, "folder")
        add("/本地硬盘/备份", null, 5, "folder")
        add("/本地硬盘/账单", null, 60, "folder")
        add("/本地硬盘/备份/norhaven", null, 400, "folder")
        add("/本地硬盘/备份/数据库", null, 402, "folder")
        add("/本地硬盘/备份/说明.md", 3_100, 4_000, "text")
        add("/本地硬盘/备份/录屏.mp4", 90_200_000, 15_000, "video")
        add("/本地硬盘/备份/旅行照片.jpg", 5_400_000, 30_000, "image")
        saves += JSONObject().put("id", 1).put("mail", "p1").put("sender", "billing@example.com").put("folder", "/本地硬盘/账单")
    }

    fun add(path: String, size: Long?, minutesAgo: Long, kind: String): JSONObject = JSONObject().put("name", path.substringAfterLast('/')).put("folder", size == null).put("size", size ?: 0)
        .put("at", now.minusSeconds(minutesAgo * 60).toString()).put("kind", kind).put("used", JSONObject.NULL).put("total", JSONObject.NULL).also { files[path] = it }

    private fun inside(folder: String) = files.filterKeys { it.substringBeforeLast('/').ifEmpty { "/" } == folder }

    /** 整个文件夹换位置。 */
    private fun shift(from: String, to: String, keep: Boolean) = files.keys.filter { it == from || it.startsWith("$from/") }.forEach { old ->
        val item = if (keep) JSONObject(files.getValue(old).toString()) else files.remove(old)!!
        val next = to + old.removePrefix(from)
        files[next] = item.put("name", next.substringAfterLast('/'))
    }

    fun answer(method: String, path: String, body: JSONObject, address: String, query: (String) -> String?): Any {
        if (method == "POST") bodies[path] = body
        return when {
            path == "list" -> query("path")!!.let { folder ->
                if (folder != "/" && files[folder]?.getBoolean("folder") != true) return "没有这个文件夹"
                JSONObject().put("items", JSONArray(inside(folder).values)).put("write", write && folder != "/").put("mounts", folder == "/")
            }
            path == "search" -> if (!indexed) "OpenList 还没有打开搜索，请先在它的后台建立索引" else
                JSONObject().put("items", JSONArray(files.filterKeys { query("keyword")!! in it.substringAfterLast('/') }.map { (at, item) -> JSONObject(item.toString()).put("path", at.substringBeforeLast('/').ifEmpty { "/" }) }))
            path == "link" -> query("path")!!.let { JSONObject().put("url", "$address/github-drive/${it.hashCode()}").put("name", it.substringAfterLast('/')).put("size", bytes(it).size) }
            path.startsWith("uploads/") -> steps.firstOrNull().let { step ->
                steps = steps.drop(1)
                JSONObject().put("state", if (failed.isNotEmpty()) "failed" else if (step == null) "done" else "running").put("progress", step ?: 100).put("error", failed)
            }
            path == "mkdir" -> JSONObject().also { add(body.getString("path"), null, 0, "folder") }
            path == "rename" -> body.getString("path").let { from -> JSONObject().also { shift(from, "${from.substringBeforeLast('/')}/${body.getString("name")}", keep = false) } }
            path == "move" || path == "copy" -> JSONObject().put("later", later).also {
                if (!later) body.getJSONArray("names").let { names -> List(names.length()) { at -> names.getString(at) } }.forEach { shift("${body.getString("folder")}/$it", "${body.getString("to")}/$it", path == "copy") }
            }
            path == "remove" -> JSONObject().also {
                body.getJSONArray("names").let { names -> List(names.length()) { at -> names.getString(at) } }.map { "${body.getString("folder")}/$it" }.forEach { gone -> files.keys.removeIf { it == gone || it.startsWith("$gone/") } }
            }
            path == "save" -> JSONObject().put("names", body.getJSONArray("names"))
            else -> "Not Found"
        }
    }

    fun bytes(path: String) = content.getOrPut(path) { ByteArray(4_000) { (it % 97).toByte() } }

    /** 手机传来的文件。 */
    fun take(path: String, data: ByteArray): JSONObject {
        add(path, data.size.toLong(), 0, "file")
        content[path] = data
        return JSONObject().put("name", path.substringAfterLast('/')).put("task", if (steps.isEmpty() && failed.isEmpty()) JSONObject.NULL else "t1")
    }

    fun answerSaves(method: String, id: Long?, body: JSONObject): JSONObject {
        if (method == "POST") saves += JSONObject(body.toString()).put("id", saves.size + 1)
        if (method == "DELETE") saves.removeIf { it.getLong("id") == id }
        return JSONObject().put("items", JSONArray(saves))
    }
}
