package com.norhaven.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.norhaven.app.data.MonitorHome
import com.norhaven.app.data.Monitored
import com.norhaven.app.data.objects
import com.norhaven.app.data.parsing
import com.norhaven.app.data.readable
import com.norhaven.app.data.text
import com.norhaven.app.data.toMonitorHome
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

/** 网址监测：由 Norhaven 服务器定时打开网址，这里只显示结果。 */
class MonitorModel(private val panel: PanelModel) {
    /** 为空时还没读到。 */
    var home by mutableStateOf<MonitorHome?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var keyword by mutableStateOf("")

    /** 反向代理里有、还没有监测的：名称和网址。 */
    var candidates by mutableStateOf<List<Pair<String, String>>>(emptyList())
        private set

    val shown: List<Monitored> get() = home?.items.orEmpty().filter { it.matches(keyword.trim()) }

    fun clear() {
        home = null
        error = null
        keyword = ""
        candidates = emptyList()
    }

    suspend fun load() {
        val from = panel.service?.id
        val found = try {
            Result.success(parsing { (panel.read("sites") as JSONObject).toMonitorHome() })
        } catch (failure: IOException) {
            Result.failure(failure)
        }
        // 读取期间可能已经打开了别的服务。
        if (panel.service?.id != from) return
        found.onSuccess { home = it }
        error = (found.exceptionOrNull() as? IOException)?.readable()
    }

    suspend fun loadCandidates() {
        try {
            candidates = parsing { (panel.read("candidates") as JSONArray).objects().map { it.text("name").orEmpty() to it.text("url").orEmpty() } }
        } catch (_: IOException) {
            // 读不到时不提示，照样可以自己填。
        }
    }
}
