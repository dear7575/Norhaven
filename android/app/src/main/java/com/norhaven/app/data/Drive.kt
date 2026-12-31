package com.norhaven.app.data

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneOffset

/** 网盘里的一个文件或文件夹；[parent] 是它所在的文件夹。 */
data class DriveItem(
    val name: String, val parent: String, val folder: Boolean, val size: Long, val at: Instant?,
    /** folder、video、audio、text、image 或 file。 */
    val kind: String,
    /** 存储的容量，只有部分存储提供。 */
    val used: Long? = null, val total: Long? = null,
) {
    val path get() = within(parent, name)
}

/** 一个文件夹里的内容；[write] 表示能往里放东西，[mounts] 表示这一层放的是各个存储。 */
class DriveFolder(val path: String, val items: List<DriveItem>, val write: Boolean, val mounts: Boolean)

/** 临时的下载地址，手机直接去那里下载。 */
class DriveLink(val url: String, val name: String, val size: Long)

/** 某个发件人的附件自动存进 [folder]；[mail] 是收信的那个模块。 */
data class MailSave(val id: Long, val mail: String, val sender: String, val folder: String)

/** 网盘把文件传到存储的进度。 */
class CloudState(val state: String, val share: Double, val error: String)

fun within(folder: String, name: String) = "${folder.trimEnd('/')}/$name"

/** 上一级文件夹；最上面一层的还是它自己。 */
fun parentOf(path: String): String = path.substringBeforeLast('/').ifEmpty { "/" }

fun nameOf(path: String): String = path.trimEnd('/').substringAfterLast('/')

/** 界面上写的位置：“本地硬盘 / 备份”。 */
fun placeText(path: String): String = path.trim('/').split('/').filter { it.isNotEmpty() }.joinToString(" / ").ifEmpty { "最上层" }

private fun JSONObject.count(name: String) = if (isNull(name)) null else optLong(name)

fun JSONObject.toDriveItem(parent: String) = DriveItem(
    getString("name"), parent, optBoolean("folder"), optLong("size"), parseTime(text("at"), ZoneOffset.UTC)?.takeIf { it.epochSecond > 0 }, text("kind") ?: "file", count("used"), count("total"),
)

fun JSONObject.toDriveFolder(path: String) = DriveFolder(path, objects("items").map { it.toDriveItem(path) }, optBoolean("write"), optBoolean("mounts"))

private fun JSONObject.toSaves() = objects("items").map { MailSave(it.getLong("id"), it.getString("mail"), it.getString("sender"), it.getString("folder")) }

/** [fresh] 让 OpenList 重新去存储里读一次。 */
suspend fun Api.folder(service: String, path: String, fresh: Boolean = false): DriveFolder =
    parsing { (outside(service, "GET", "list", query = mapOf("path" to path, "fresh" to if (fresh) "true" else null)) as JSONObject).toDriveFolder(path) }

suspend fun Api.searchDrive(service: String, path: String, keyword: String): List<DriveItem> =
    parsing { (outside(service, "GET", "search", query = mapOf("path" to path, "keyword" to keyword)) as JSONObject).objects("items").map { it.toDriveItem(it.text("path") ?: "/") } }

suspend fun Api.driveLink(service: String, path: String): DriveLink =
    parsing { (outside(service, "GET", "link", query = mapOf("path" to path)) as JSONObject).let { DriveLink(it.getString("url"), it.getString("name"), it.optLong("size")) } }

suspend fun Api.cloudState(service: String, task: String): CloudState =
    parsing { (outside(service, "GET", "uploads/${segment(task)}") as JSONObject).let { CloudState(it.getString("state"), it.optDouble("progress", 0.0) / 100, it.text("error").orEmpty()) } }

/** 把一封邮件里的附件 [parts] 存进网盘，内容由服务器直接传；返回最后的名称。 */
suspend fun Api.keepFiles(drive: String, folder: String, mail: String, message: String, parts: List<String>): List<String> = parsing {
    val body = JSONObject().put("folder", folder).put("service", mail).put("message", message).put("names", JSONArray(parts))
    (outside(drive, "POST", "save", body) as JSONObject).strings("names")
}

suspend fun Api.mailSaves(drive: String): List<MailSave> = call("GET", "/api/hub/services/${segment(drive)}/saves") { it.toSaves() }

/** 以后 [sender] 的附件都存进 [folder]。 */
suspend fun Api.addMailSave(drive: String, mail: String, sender: String, folder: String): List<MailSave> =
    call("POST", "/api/hub/services/${segment(drive)}/saves", body = JSONObject().put("mail", mail).put("sender", sender).put("folder", folder)) { it.toSaves() }

suspend fun Api.deleteMailSave(drive: String, id: Long): List<MailSave> = call("DELETE", "/api/hub/services/${segment(drive)}/saves/$id") { it.toSaves() }
