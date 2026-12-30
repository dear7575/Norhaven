package com.norhaven.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.norhaven.app.data.Renewal
import com.norhaven.app.data.RenewletHome
import com.norhaven.app.data.parsing
import com.norhaven.app.data.readable
import org.json.JSONObject
import java.io.IOException
import java.time.LocalDate

/** 项目列表的筛选，每一项包含哪些状态。 */
enum class RenewalFilter(val label: String, val states: Set<String>) {
    ALL("全部", emptySet()), ACTIVE("使用中", setOf("active")), TRIAL("试用中", setOf("trial")), EXPIRED("已到期", setOf("expired")), STOPPED("已停用", setOf("paused", "cancelled"));

    fun has(item: Renewal) = this == ALL || item.status in states
}

enum class RenewalSort(val label: String) { DUE("到期时间"), PRICE("价格"), NAME("名称") }

/** Renewlet 的续费项目、统计和自定义内容。 */
class RenewletModel(private val panel: PanelModel) {
    /** 为空时还没读到。 */
    var home by mutableStateOf<RenewletHome?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    var filter by mutableStateOf(RenewalFilter.ALL)
    var category by mutableStateOf("")
    var sort by mutableStateOf(RenewalSort.DUE)
    var keyword by mutableStateOf("")

    /** 筛选和排序后的项目，置顶的在前。 */
    val shown: List<Renewal>
        get() {
            val found = home?.items.orEmpty().filter { filter.has(it) && (category.isEmpty() || it.category == category) && it.matches(keyword) }
            val order = when (sort) {
                RenewalSort.DUE -> compareBy<Renewal> { it.due ?: LocalDate.MAX }
                RenewalSort.PRICE -> compareByDescending { it.worth }
                RenewalSort.NAME -> compareBy { it.name.lowercase() }
            }
            return found.sortedWith(compareByDescending<Renewal> { it.pinned }.then(order))
        }

    fun clear() {
        home = null
        error = null
        filter = RenewalFilter.ALL
        category = ""
        sort = RenewalSort.DUE
        keyword = ""
    }

    fun item(id: String): Renewal? = home?.items?.firstOrNull { it.id == id }

    suspend fun load() {
        val from = panel.service?.id
        val found = try {
            Result.success(parsing { RenewletHome(panel.read("home") as JSONObject) })
        } catch (failure: IOException) {
            Result.failure(failure)
        }
        // 读取期间可能已经打开了别的服务。
        if (panel.service?.id != from) return
        found.onSuccess { home = it }
        error = (found.exceptionOrNull() as? IOException)?.readable()
    }
}
