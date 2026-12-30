package com.norhaven.app.data

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/** 监测的一个网址。 */
data class Monitored(
    val id: String, val name: String, val url: String,
    /** 几秒检查一次。 */
    val every: Int,
    /** 网页里要有的文字。 */
    val keyword: String,
    /** 多少毫秒算太慢。 */
    val slow: Int,
    val enabled: Boolean,
    /** up、down，还没检查过时为空。 */
    val state: String,
    val error: String, val ms: Int?,
    /** 现在的状态持续了多久。 */
    val seconds: Long?,
    val ago: Long?, val certDays: Int?, val share: Double?, val average: Int?,
    /** 最近 24 小时每小时打不开的比例，没有检查过的为空。 */
    val hours: List<Double?>,
) {
    val down get() = state == "down"

    fun matches(word: String) = name.contains(word, true) || url.contains(word, true)
}

/** 一次打不开；[over] 为假时还没恢复。 */
data class Break(val at: Instant, val seconds: Long, val over: Boolean, val error: String)

/** 一个网址的详细记录；[days] 是最近 30 天每天打不开的比例，[speeds] 是最近 24 小时每小时的平均响应时间。 */
class MonitorDetail(val site: Monitored, val days: List<Double?>, val speeds: List<Int?>, val downSeconds: Long, val breaks: List<Break>)

class MonitorHome(val items: List<Monitored>, val share: Double?, val average: Int?) {
    val active get() = items.filter { it.enabled }
    val down get() = active.count { it.down }
}

private fun JSONObject.real(name: String) = if (isNull(name)) null else optDouble(name).takeIf { !it.isNaN() }

private fun JSONObject.reals(name: String): List<Double?> = (optJSONArray(name) ?: JSONArray()).let { list -> List(list.length()) { list.optDouble(it).takeIf { value -> !value.isNaN() } } }

fun JSONObject.toMonitored() = Monitored(
    get("id").toString(), text("name").orEmpty(), text("url").orEmpty(), optInt("every", 60), text("keyword").orEmpty(), optInt("slow", 5000), optBoolean("enabled", true), text("state").orEmpty(),
    text("error").orEmpty(), real("ms")?.toInt(), real("seconds")?.toLong(), real("ago")?.toLong(), real("certDays")?.toInt(), real("share"), real("average")?.toInt(), reals("hours"),
)

fun JSONObject.toMonitorHome() = MonitorHome(objects("items").map { it.toMonitored() }, real("share"), real("average")?.toInt())

fun JSONObject.toMonitorDetail() = MonitorDetail(
    toMonitored(), reals("days"), reals("speeds").map { it?.toInt() }, optLong("downSeconds"),
    objects("breaks").map { Break(Instant.ofEpochSecond(it.getLong("at")), it.optLong("seconds"), it.optBoolean("over"), it.text("error").orEmpty()) },
)

/** “99.8%”，整数不写小数。 */
fun shareText(share: Double?) = if (share == null) "—" else "${"%.1f".format(share).removeSuffix(".0")}%"
