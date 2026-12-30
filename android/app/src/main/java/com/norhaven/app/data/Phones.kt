package com.norhaven.app.data

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

// ---------- 登录的手机 ----------

/** 登录过的一台手机；[pushId] 为空表示没有开启系统推送。 */
data class Phone(val id: String, val name: String, val current: Boolean, val lastAt: Instant?, val createdAt: Instant?, val pushId: String?)

/** [others] 是旧版 App 登记的推送，不知道属于哪台手机。 */
data class Phones(val items: List<Phone>, val others: List<PushDevice>)

/** 用后台密码登录这台手机，得到它自己的 Token。 */
suspend fun Api.addPhone(name: String, pushId: String?): String = call("POST", "/api/devices", body = JSONObject().put("name", name).put("pushId", pushId.orEmpty())) { it.getString("token") }

suspend fun Api.phones(): Phones = call("GET", "/api/devices") { body ->
    Phones(
        body.objects("items").map { Phone(it.getString("id"), it.getString("name"), it.optBoolean("current"), it.time("lastAt"), it.time("createdAt"), it.text("pushId")) },
        body.objects("others").map { PushDevice(it.getString("id"), it.text("name").orEmpty(), it.time("createdAt"), it.time("lastSentAt")) },
    )
}

suspend fun Api.renamePhone(id: String, name: String) {
    call("PATCH", "/api/devices/${segment(id)}", body = JSONObject().put("name", name)) {}
}

/** 退出一台手机；current 是正在使用的这台，others 是其他全部。 */
suspend fun Api.removePhone(id: String) {
    call("DELETE", "/api/devices/${segment(id)}") {}
}

/** 时间可能是秒数，也可能是文字。 */
private fun JSONObject.time(name: String): Instant? = when (val value = opt(name)) {
    is Number -> value.toLong().takeIf { it > 0 }?.let(Instant::ofEpochSecond)
    null -> null
    else -> parseTime(text(name), ZoneOffset.UTC)
}

// ---------- 失联检查 ----------

/** 检查 Norhaven 的一台机器；[ago] 是多少秒前来检查过，还没来过时为空。 */
data class Watcher(val id: String, val name: String, val ago: Long?, val testing: Boolean, val quiet: Boolean)

/** [phones] 为能收到这种提醒的手机数量。 */
data class Watchers(val items: List<Watcher>, val phones: Int)

suspend fun Api.watchers(): Watchers = call("GET", "/api/watchers") { body ->
    Watchers(body.objects("items").map { Watcher(it.getString("id"), it.getString("name"), if (it.isNull("ago")) null else it.optLong("ago"), it.optBoolean("testing"), it.optBoolean("quiet")) }, body.optInt("phones"))
}

/** 添加一台，返回只出现一次的 Token。 */
suspend fun Api.addWatcher(name: String): String = call("POST", "/api/watchers", body = JSONObject().put("name", name.trim())) { it.getString("token") }

suspend fun Api.testWatcher(id: String) {
    call("POST", "/api/watchers/${segment(id)}/test") {}
}

suspend fun Api.removeWatcher(id: String) {
    call("DELETE", "/api/watchers/${segment(id)}") {}
}

// ---------- 每日简报和手机设置 ----------

data class Brief(val on: Boolean, val at: String, val skipQuiet: Boolean)

private fun JSONObject.toBrief() = Brief(optBoolean("on"), text("at") ?: "08:30", optBoolean("skipQuiet", true))

suspend fun Api.brief(): Brief = call("GET", "/api/brief") { it.toBrief() }

suspend fun Api.saveBrief(value: Brief): Brief = call("PUT", "/api/brief", body = JSONObject().put("on", value.on).put("at", value.at).put("skipQuiet", value.skipQuiet)) { it.toBrief() }

suspend fun Api.testBrief() {
    call("POST", "/api/brief/test") {}
}

/** 只存在手机里的设置，放到服务器上，一起备份。 */
suspend fun Api.savePhone(layout: JSONObject) {
    call("PUT", "/api/phone", body = JSONObject().put("zone", ZoneId.systemDefault().id).put("layout", layout)) {}
}

suspend fun Api.phoneLayout(): JSONObject? = call("GET", "/api/phone") { it.optJSONObject("layout") }

// ---------- 备份 ----------

data class Dav(val url: String, val user: String, val folder: String, val keep: Int)

/** 上次备份到一处的结果；[error] 为空表示成功。 */
data class BackupResult(val at: Instant?, val error: String?)

data class BackupSetup(val auto: Boolean, val password: Boolean, val serverKeep: Int, val dav: Dav?, val server: BackupResult?, val remote: BackupResult?)

/** 一份备份；[modules] 和 [scripts] 是里面有几个。 */
data class BackupFile(val name: String, val at: LocalDateTime?, val modules: Int, val scripts: Int)

private fun JSONObject.toResult() = BackupResult(time("at"), text("error")?.ifBlank { null })

private fun JSONObject.toBackup(): BackupSetup {
    val state = optJSONObject("state") ?: JSONObject()
    return BackupSetup(
        optBoolean("auto"), optBoolean("password"), optInt("serverKeep", 7),
        optJSONObject("dav")?.let { Dav(it.getString("url"), it.text("user").orEmpty(), it.text("folder").orEmpty(), it.optInt("keep", 30)) },
        state.optJSONObject("server")?.toResult(), state.optJSONObject("dav")?.toResult(),
    )
}

suspend fun Api.backup(): BackupSetup = call("GET", "/api/backup") { it.toBackup() }

suspend fun Api.saveBackup(auto: Boolean? = null, password: String? = null): BackupSetup = call(
    "PUT", "/api/backup", body = JSONObject().apply {
        if (auto != null) put("auto", auto)
        if (password != null) put("password", password)
    },
) { it.toBackup() }

/** [password] 为空时沿用原来的。 */
suspend fun Api.saveDav(value: Dav, password: String): BackupSetup = call(
    "PUT", "/api/backup/dav",
    body = JSONObject().put("url", value.url.trim()).put("user", value.user.trim()).put("password", password.ifEmpty { JSONObject.NULL }).put("folder", value.folder.trim()).put("keep", value.keep),
) { it.toBackup() }

suspend fun Api.removeDav(): BackupSetup = call("DELETE", "/api/backup/dav") { it.toBackup() }

suspend fun Api.runBackup(): BackupSetup = call("POST", "/api/backup/run") { it.toBackup() }

suspend fun Api.backupFiles(place: String): List<BackupFile> = call("GET", "/api/backup/files", mapOf("place" to place)) { body ->
    body.objects("items").map { BackupFile(it.getString("name"), runCatching { LocalDateTime.parse(it.getString("at")) }.getOrNull(), it.optInt("modules"), it.optInt("scripts")) }
}

suspend fun Api.exportBackup(target: java.io.OutputStream) = download("/api/backup/export", target)

/** 恢复一份备份，返回恢复了几个模块和脚本；[place] 为 file 时用 [content] 里的内容。 */
suspend fun Api.restoreBackup(place: String, name: String, content: String, password: String): Pair<Int, Int> = call(
    "POST", "/api/backup/restore", body = JSONObject().put("place", place).put("name", name).put("content", content).put("password", password),
) { it.optInt("modules") to it.optInt("scripts") }

internal fun List<String>.toJson() = JSONArray(this)
