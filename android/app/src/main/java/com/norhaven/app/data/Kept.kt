package com.norhaven.app.data

import android.content.Context
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.time.Instant

/**
 * 上次读到的内容，连不上服务器时先显示它，只能看不能改。
 *
 * 只留总览和各模块第一页用到的，邮件正文、密码和 Token 不在里面；离开 App 时加密存进手机，退出登录时删掉。
 */
class Kept(context: Context, private val store: Store, private val onLost: (Instant?) -> Unit) {
    private class Item(val at: Instant, val body: String)

    private val file = File(context.filesDir, "kept.bin")
    private val items = HashMap<String, Item>()
    private var loaded = false
    private var changed = false

    /** 从服务器读到了 [body]；读到各模块的概况说明已经恢复。 */
    fun put(path: String, query: Map<String, String?>, body: String) {
        val key = keyOf(path, query) ?: return
        synchronized(this) {
            load()
            items[key] = Item(Instant.now(), body)
            changed = true
            if (items.size > MOST) items.minByOrNull { it.value.at }?.let { items.remove(it.key) }
        }
        if (path == OVERVIEW) onLost(null)
    }

    /** 连不上时用的内容，没有时为空。 */
    fun take(path: String, query: Map<String, String?>): String? {
        val key = keyOf(path, query) ?: return null
        val found = synchronized(this) {
            load()
            items[key]
        } ?: return null
        if (path == OVERVIEW) onLost(found.at)
        return found.body
    }

    private fun load() {
        if (loaded) return
        loaded = true
        try {
            val saved = JSONObject(store.decrypt(file.readText()))
            saved.keys().forEach { key -> saved.getJSONObject(key).let { items[key] = Item(Instant.ofEpochMilli(it.getLong("at")), it.getString("body")) } }
        } catch (_: IOException) {
            // 还没有存过。
        } catch (_: JSONException) {
            items.clear()
        } catch (_: java.security.GeneralSecurityException) {
            items.clear()
        } catch (_: IllegalArgumentException) {
            items.clear()
        }
    }

    /** 存进手机；没有变化时不写。 */
    fun save() {
        val text = synchronized(this) {
            if (!changed) return
            changed = false
            JSONObject().also { all -> items.forEach { (key, item) -> if (item.body.length <= LARGEST) all.put(key, JSONObject().put("at", item.at.toEpochMilli()).put("body", item.body)) } }.toString()
        }
        try {
            file.writeText(store.encrypt(text))
        } catch (_: IOException) {
            // 手机空间不够时不存，不影响使用。
        } catch (_: java.security.GeneralSecurityException) {
            // 系统密钥库出错时也不存。
        }
    }

    fun clear() = synchronized(this) {
        items.clear()
        loaded = true
        changed = false
        file.delete()
        onLost(null)
    }

    companion object {
        const val OVERVIEW = "/api/hub/overview"
        private const val MOST = 60
        private const val LARGEST = 400_000
        private val PATHS = Regex("/api/(hub/overview|notices|notice-sources|hub/services/[^/]+/api/(mails|mailboxes|home|messages|subs|collections|files|flows|sites|nginx/[a-z-]+))")

        /** 不在名单里、带了搜索或翻过页的不留。 */
        private fun keyOf(path: String, query: Map<String, String?>): String? {
            if (!PATHS.matches(path)) return null
            val rest = query.filter { (name, value) -> value != null && name != "since" && name != "fresh" }
            if (rest.keys.any { it in setOf("keyword", "after", "sync") } || rest["offset"].let { it != null && it != "0" }) return null
            return path + rest.toSortedMap().entries.joinToString("&", "?") { "${it.key}=${it.value}" }
        }
    }
}
