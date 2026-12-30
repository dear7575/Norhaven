package com.norhaven.app.data

import org.json.JSONObject
import java.time.Instant
import java.time.ZoneOffset

/** App 发布过的一个版本，[notes] 是更新内容，一条一行。 */
data class AppRelease(val version: String, val at: Instant?, val size: Long, val sha256: String, val notes: List<String>)

/** 服务器查到的版本，新的在前；[problem] 是没查到的原因，[server] 是服务器自己的版本。 */
data class ReleaseList(val items: List<AppRelease>, val server: String?, val problem: String?)

fun JSONObject.toReleaseList() = ReleaseList(
    getJSONArray("items").mapObjects { item ->
        val notes = item.getJSONArray("notes")
        AppRelease(item.getString("version"), parseTime(item.text("publishedAt"), ZoneOffset.UTC), item.getLong("size"), item.getString("sha256"), List(notes.length()) { notes.getString(it) })
    }.sortedWith { a, b -> compareVersions(b.version, a.version) },
    text("server"), text("error"),
)

/** 按数字逐段比较，3.10.0 比 3.9.0 新。 */
fun compareVersions(a: String, b: String): Int {
    val left = a.split('.').map { it.toIntOrNull() ?: 0 }
    val right = b.split('.').map { it.toIntOrNull() ?: 0 }
    return (0 until maxOf(left.size, right.size)).map { left.getOrElse(it) { 0 }.compareTo(right.getOrElse(it) { 0 }) }.firstOrNull { it != 0 } ?: 0
}

/** 服务器比 App 旧。只改 App 的小版本不需要更新服务器，所以只比较前两段。 */
fun serverBehind(server: String, app: String): Boolean = compareVersions(server.minor(), app.minor()) < 0

private fun String.minor() = split('.').take(2).joinToString(".")
