package com.norhaven.app

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/** 示例服务器里的网址监测。 */
class FakeSites(private val now: Instant) {
    val items = CopyOnWriteArrayList<JSONObject>()
    val bodies = java.util.concurrent.ConcurrentHashMap<String, JSONObject>()

    init {
        site("博客", "https://blog.example.com", 86, 100.0)
        site("网盘", "https://files.example.com", null, 97.4).put("state", "down").put("error", "10 秒内没有回应").put("seconds", 380)
        site("邮件", "https://mail.example.com", 142, 99.9)
        site("数据库", "192.0.2.8:5432", 12, 100.0).put("certDays", JSONObject.NULL)
        site("相册", "https://photo.example.com", 330, 99.7).put("certDays", 9)
    }

    private fun site(name: String, url: String, ms: Int?, share: Double): JSONObject {
        val order = items.size
        val hours = JSONArray(List(24) { if (order == 1 && it >= 23) 0.6 else if (order == 2 && it == 9) 0.2 else 0.0 })
        return JSONObject().put("id", "${items.size + 1}").put("name", name).put("url", url).put("every", 60).put("keyword", "").put("slow", 5000).put("enabled", true).put("state", "up").put("error", "")
            .put("ms", ms ?: JSONObject.NULL).put("seconds", 86_400 * 9).put("ago", 24).put("certDays", 62).put("share", share).put("average", ms ?: JSONObject.NULL).put("hours", hours).also { items += it }
    }

    private fun detail(item: JSONObject): JSONObject {
        val down = item.getString("state") == "down"
        return JSONObject(item.toString())
            .put("days", JSONArray(List(30) { if (it < 4) JSONObject.NULL else if (it == 17) 0.08 else if (it == 29 && down) 0.6 else 0.0 }))
            .put("speeds", JSONArray(List(24) { if (it == 23 && down) JSONObject.NULL else 80 + it * 7 % 60 })).put("downSeconds", if (down) 2_580 else 0)
            .put("breaks", JSONArray(if (down) listOf(
                JSONObject().put("at", now.minusSeconds(380).epochSecond).put("seconds", 380).put("over", false).put("error", "10 秒内没有回应"),
                JSONObject().put("at", now.minusSeconds(12 * 86_400L).epochSecond).put("seconds", 2_200).put("over", true).put("error", "返回 502"),
            ) else emptyList<JSONObject>()))
    }

    private fun candidates() = listOf("wiki.example.com", "git.example.com").filter { host -> items.none { host in it.getString("url") } }

    fun answer(method: String, path: String, body: JSONObject): Any {
        val part = path.split('/')
        val item = items.firstOrNull { it.getString("id") == part.getOrNull(1) }
        bodies["$method $path"] = body
        return when {
            path == "candidates" -> JSONArray(candidates().map { JSONObject().put("name", it).put("url", "https://$it") })
            method == "GET" && path == "sites" -> JSONObject().put("items", JSONArray(items)).put("share", 99.4).put("average", 142)
            method == "POST" && path == "sites" -> {
                if ("bad" in body.getString("url") && !body.optBoolean("force")) return JSONObject().put("error", "找不到这个域名")
                detail(site(body.optString("name").ifEmpty { "网页标题" }, body.getString("url"), 95, 100.0))
            }
            item == null -> "这个网址已被删除"
            method == "GET" -> detail(item)
            method == "DELETE" -> JSONObject().put("success", true).also { items.remove(item) }
            part.getOrNull(2) == "check" -> detail(item.put("state", "up").put("error", "").put("ms", 120).put("seconds", 1))
            else -> detail(item.also { target -> body.keys().forEach { target.put(it, body.get(it)) } })
        }
    }
}
