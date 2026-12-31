package com.norhaven.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.norhaven.app.data.Box
import com.norhaven.app.data.BoxDetail
import com.norhaven.app.data.DockerHome
import com.norhaven.app.data.DockerTask
import com.norhaven.app.data.LogLine
import com.norhaven.app.data.NewHost
import com.norhaven.app.data.parsing
import com.norhaven.app.data.readable
import com.norhaven.app.data.saveLinks
import com.norhaven.app.data.toBoxDetail
import com.norhaven.app.data.toDockerHome
import com.norhaven.app.data.toDockerTask
import com.norhaven.app.data.toLogLines
import com.norhaven.app.data.toNewHost
import com.norhaven.app.data.objects
import java.io.IOException
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

/** 容器：由装在各台机器上的小程序报告状态、执行操作，这里只和 Norhaven 服务器打交道。 */
class DockerModel(private val model: AppModel, private val panel: PanelModel) {
    /** 为空时还没读到。 */
    var home by mutableStateOf<DockerHome?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var keyword by mutableStateOf("")

    /** 只看这台机器上的，为空时看全部。 */
    var host by mutableStateOf("")

    /** 只看 stopped 停了的或 update 可更新的。 */
    var only by mutableStateOf("")

    /** 刚生成的安装命令，离开后就看不到了。 */
    var fresh by mutableStateOf<NewHost?>(null)

    val shown: List<Box> get() = home?.boxes.orEmpty().filter { box ->
        val word = keyword.trim()
        if (word.isNotEmpty()) box.matches(word) else (host.isEmpty() || box.host == host) && (only != "stopped" || !box.running) && (only != "update" || box.update)
    }

    fun clear() {
        home = null
        error = null
        keyword = ""
        host = ""
        only = ""
        fresh = null
    }

    suspend fun load() {
        val from = panel.service?.id
        val found = try {
            Result.success(parsing { (panel.read("containers") as JSONObject).toDockerHome() })
        } catch (failure: IOException) {
            Result.failure(failure)
        }
        // 读取期间可能已经打开了别的服务。
        if (panel.service?.id != from) return
        found.onSuccess {
            home = it
            if (host.isNotEmpty() && it.host(host) == null) host = ""
        }
        error = (found.exceptionOrNull() as? IOException)?.readable()
    }

    suspend fun detail(key: String): BoxDetail = (panel.read("hosts/$key") as JSONObject).toBoxDetail()

    suspend fun logs(key: String, lines: String): List<LogLine> = (panel.read("hosts/$key/logs", mapOf("lines" to lines)) as JSONObject).toLogLines()

    suspend fun task(id: String): DockerTask = (panel.read("tasks/$id") as JSONObject).toDockerTask()

    /** 启动、停止或重启，等到有结果；返回失败原因。 */
    suspend fun run(box: Box, action: String): String? {
        var id = ""
        panel.send("POST", "hosts/${box.key}/$action") { id = (it as JSONObject).getString("id") }?.let { return it }
        // 重启 Norhaven 自己时会断开一阵，读不到就接着等。
        repeat(POLLS) {
            delay(POLL_MS)
            val task = try {
                parsing { task(id) }
            } catch (_: IOException) {
                return@repeat
            }
            if (!task.over) return@repeat
            panel.reload()
            model.hub.refreshServices()
            return task.error.ifEmpty { null }
        }
        return "还没有结果，稍后再看"
    }

    /** 开始更新并打开过程页面。 */
    suspend fun update(box: Box): String? {
        var id = ""
        return panel.send("POST", "hosts/${box.key}/update") { id = (it as JSONObject).getString("id") }.also { if (it == null) panel.go("task", id) }
    }

    /** 一个一个更新 [boxes]，有一个不成功就停下。 */
    suspend fun updateAll(boxes: List<Box>): String? {
        var id = ""
        val body = JSONObject().put("items", JSONArray(boxes.map { "${it.host}/${it.name}" }))
        return panel.send("POST", "update-all", body) { id = (it as JSONObject).objects("tasks").first().getString("id") }.also { if (it == null) panel.go("task", id) }
    }

    /** 添加一台机器；[node] 是和它对应的 Komari 节点，机器离线时上面的提醒会合并。 */
    suspend fun addHost(name: String, allow: Set<String>, node: String): String? {
        val service = panel.service?.id ?: return "这个服务已关闭"
        return panel.send("POST", "hosts", JSONObject().put("name", name.trim()).put("allow", JSONArray(allow))) { fresh = (it as JSONObject).toNewHost() }.also { failed ->
            val made = fresh
            if (failed == null && made != null && node.isNotEmpty()) model.action { it.saveLinks(node, listOf("$service/${made.id}"), emptyList()) }?.let(model::show)
        }
    }

    /** 重新生成安装命令；机器上用新命令装好以前，原来的照常工作。 */
    suspend fun renew(host: String, allow: Set<String>): String? =
        panel.send("POST", "hosts/$host/token", JSONObject().put("allow", JSONArray(allow))) { fresh = (it as JSONObject).toNewHost() }

    private companion object {
        const val POLL_MS = 1_500L
        const val POLLS = 60
    }
}
