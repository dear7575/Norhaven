package com.norhaven.app.data

import android.content.Context
import com.norhaven.app.BuildConfig
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.time.Instant

/** 记下的一次闪退或读取失败。 */
data class Problem(val at: Instant, val title: String, val version: String, val place: String, val detail: String) {
    val crashed get() = title == Problems.CRASH
}

/** App 闪退和读取失败的记录。只存在这台手机里，地址、密码和 Token 会先去掉。 */
object Problems {
    const val CRASH = "App 闪退"
    private const val MOST = 50
    private var store: Store? = null

    /** 现在打开着哪个页面。 */
    var place: () -> String = { "后台" }

    /** 进程启动时执行；闪退时先记下来，再交给系统处理。 */
    fun install(context: Context) {
        store = Store(context)
        val next = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { add(CRASH, trace(error)) }
            next?.uncaughtException(thread, error)
        }
    }

    fun list(): List<Problem> = try {
        JSONArray(store?.problems?.ifEmpty { null } ?: "[]").objects().map { Problem(Instant.ofEpochMilli(it.getLong("at")), it.getString("title"), it.optString("version"), it.optString("place"), it.optString("detail")) }
    } catch (_: JSONException) {
        emptyList()
    }

    /** 同一个问题连续出现时只更新时间。 */
    fun add(title: String, detail: String) {
        val store = store ?: return
        synchronized(this) {
            val before = list()
            val fresh = Problem(Instant.now(), title, BuildConfig.VERSION_NAME, runCatching(place).getOrDefault(""), detail)
            save(store, listOf(fresh) + (if (before.firstOrNull()?.let { it.title == title && it.detail == detail } == true) before.drop(1) else before).take(MOST - 1))
        }
    }

    fun clear() {
        store?.problems = ""
    }

    private fun save(store: Store, items: List<Problem>) {
        store.problems = JSONArray(items.map { JSONObject().put("at", it.at.toEpochMilli()).put("title", it.title).put("version", it.version).put("place", it.place).put("detail", it.detail) }).toString()
    }

    /** 错误的种类和发生的位置；只有说明文字里可能带有内容，去掉其中的地址和密码。 */
    fun trace(error: Throwable): String = generateSequence(error) { it.cause }.take(3).joinToString("\n") { one ->
        val lines = one.stackTrace.filter { it.className.startsWith("com.norhaven") }.ifEmpty { one.stackTrace.toList() }.take(8)
        (listOf("${one.javaClass.simpleName} ${clean(one.message.orEmpty())}".trim()) + lines.map { "  ${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }).joinToString("\n")
    }

    /** 去掉网址、域名、邮箱、IP、长串字符和数字，以及解析失败时带出来的原文。 */
    fun clean(text: String): String = text
        .replace(Regex("Value .* (at|of type) ", RegexOption.DOT_MATCHES_ALL), "Value … $1 ")
        .replace(Regex("[a-zA-Z][a-zA-Z0-9+.-]*://\\S+"), "‹地址›")
        .replace(Regex("[\\w.+-]+@[\\w.-]+"), "‹邮箱›")
        .replace(Regex("\\b(?:[a-zA-Z0-9-]+\\.)+[a-zA-Z]{2,}(?::\\d+)?\\b"), "‹地址›")
        .replace(Regex("\\b\\d{1,3}(?:\\.\\d{1,3}){3}(?::\\d+)?\\b"), "‹地址›")
        .replace(Regex("\\b(?:[0-9a-fA-F]{0,4}:){3,}[0-9a-fA-F]{0,4}"), "‹地址›")
        .replace(Regex("[A-Za-z0-9_+/=-]{16,}|\\d{5,}"), "‹已去掉›")
        .take(300)
}
