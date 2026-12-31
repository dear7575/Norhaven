package com.norhaven.app

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** 示例服务器里的容器管理：两台机器，一个异常退出，两个能更新。 */
class FakeContainers(private val now: Instant) {
    val hosts = CopyOnWriteArrayList<JSONObject>()
    val boxes = CopyOnWriteArrayList<JSONObject>()
    val tasks = CopyOnWriteArrayList<JSONObject>()
    val bodies = ConcurrentHashMap<String, JSONObject>()

    /** 操作最后的结果，[error] 不为空时没有成功，[note] 是说明。 */
    var error = ""
    var note = ""

    /** 每查一次走一步；为 false 时停在当前这一步。 */
    var moving = true

    init {
        host("h1", "香港 01", listOf("restart", "update"))
        host("h2", "东京 02", listOf("restart"))
        box("h1", "norhaven", "ghcr.io/dear7575/norhaven:3", 1.2, 180, "3080 → 8000", role = "server", version = "4.1.0", update = true, source = "https://github.com/dear7575/Norhaven")
        box("h1", "openlist", "openlistteam/openlist:latest", 0.4, 96, "5244 → 5244", version = "4.1.0", update = true, source = "https://github.com/OpenListTeam/OpenList")
        box("h1", "backup-job", "example/backup:2", null, null, state = "exited", trouble = "exit", note = "退出码 1")
        box("h1", "mysql", "mysql:8.4", 2.6, 420, "3306 → 3306", project = "blog")
        box("h1", "blog", "blog:local", 0.3, 64, "2368 → 2368", project = "blog", blocked = "本机构建的镜像")
        box("h2", "norhaven-agent", "ghcr.io/dear7575/norhaven:3", 0.1, 41, role = "agent")
        box("h2", "mailpit", "axllent/mailpit:latest", 0.2, 28, "8025 → 8025")
    }

    fun host(id: String, name: String, allow: List<String>, ago: Int? = 20) = JSONObject().put("id", id).put("name", name).put("allow", JSONArray(allow)).put("ago", ago ?: JSONObject.NULL).put("down", false).also { hosts += it }

    private fun box(
        host: String, name: String, image: String, cpu: Double?, megabytes: Int?, port: String? = null, state: String = "running", trouble: String = "", note: String = "", role: String = "",
        version: String = "", update: Boolean = false, project: String = "", blocked: String = "", source: String = "",
    ) {
        boxes += JSONObject().put("host", host).put("hostName", hosts.first { it.getString("id") == host }.getString("name")).put("name", name).put("image", image).put("state", state).put("health", "")
            .put("exitCode", if (state == "exited") 1 else 0).put("startedAt", now.minusSeconds(86_400L * 12).toString()).put("finishedAt", if (state == "exited") now.minusSeconds(7_300).toString() else "0001-01-01T00:00:00Z")
            .put("cpu", cpu ?: JSONObject.NULL).put("memory", megabytes?.let { it * 1024L * 1024 } ?: JSONObject.NULL).put("ports", JSONArray(listOfNotNull(port))).put("project", project).put("version", version)
            .put("blocked", blocked).put("role", role).put("policy", if (state == "exited") "no" else "unless-stopped").put("update", update).put("updateNote", "").put("source", source).put("trouble", trouble).put("note", note)
            .put("seconds", JSONObject.NULL).put("task", "")
    }

    fun find(name: String) = boxes.first { it.getString("name") == name }

    private fun total(host: JSONObject) = JSONObject(host.toString()).put("total", boxes.count { it.getString("host") == host.getString("id") })

    private fun task(box: JSONObject, action: String, state: String = "queued", batch: String = "") = JSONObject()
        .put("id", "t${tasks.size + 1}").put("host", box.getString("host")).put("hostName", box.getString("hostName")).put("container", box.getString("name")).put("action", action).put("state", state)
        .put("steps", JSONArray()).put("error", "").put("note", "").put("oldVersion", if (action == "update") box.getString("version") else "").put("newVersion", "").put("ago", 3).put("batch", batch).also {
            tasks.add(0, it)
            box.put("task", it.getString("id"))
        }

    /** 往前走一步：更新依次经过四步，其他的一步就完。 */
    private fun step(task: JSONObject) {
        val steps = task.getJSONArray("steps")
        val order = listOf("pull", "stop", "start", "check")
        val box = find(task.getString("container"))
        val update = task.getString("action") == "update"
        if (update && steps.length() < 4) {
            task.put("state", "running").put("newVersion", "4.2.0")
            steps.put(JSONObject().put("step", order[steps.length()]).put("at", now.epochSecond + steps.length() * 9))
            return
        }
        box.put("task", "")
        task.put("state", if (error.isEmpty()) "done" else "failed").put("error", error).put("note", note)
        if (error.isEmpty()) when (task.getString("action")) {
            "update" -> box.put("update", false).put("version", "4.2.0")
            "stop" -> box.put("state", "exited").put("finishedAt", now.toString()).put("exitCode", 0)
            else -> box.put("state", "running").put("startedAt", now.toString()).put("trouble", "").put("note", "").put("cpu", 0.5).put("memory", 50L * 1024 * 1024)
        }
        tasks.lastOrNull { it.getString("state") == "waiting" }?.put("state", "queued")
    }

    /** 直接放一次做到一半或做完的更新。 */
    fun updating(name: String, steps: Int, error: String = "", note: String = ""): String {
        moving = false
        val task = task(find(name), "update")
        repeat(steps) { step(task) }
        if (error.isNotEmpty()) {
            this.error = error
            this.note = note
            task.put("state", "failed").put("error", error).put("note", note)
            find(name).put("task", "")
        }
        return task.getString("id")
    }

    val issues: JSONArray
        get() = JSONArray(boxes.filter { it.getString("trouble").isNotEmpty() }.map {
            JSONObject().put("key", "${it.getString("trouble")}-${it.getString("host")}-${it.getString("name")}").put("title", "${it.getString("name")} 出了问题").put("detail", "${it.getString("hostName")}，${it.getString("note")}")
                .put("target", "hosts/${it.getString("host")}/containers/${it.getString("name")}").put("told", true)
        })
    val summary get() = "${boxes.count { it.getString("state") == "running" }} 个运行中 · ${boxes.count { it.getString("state") != "running" }} 个停了"

    fun answer(method: String, path: String, body: JSONObject, query: (String) -> String?): Any {
        val part = path.split('/')
        bodies["$method $path"] = body
        val host = hosts.firstOrNull { it.getString("id") == part.getOrNull(1) }
        return when {
            path == "containers" -> JSONObject().put("hosts", JSONArray(hosts.map(::total))).put("containers", JSONArray(boxes)).put("tasks", JSONArray(tasks))
            path == "check" -> JSONObject().put("tasks", JSONArray(hosts.map { it.getString("id") }))
            path == "update-all" -> JSONObject().put("tasks", JSONArray(body.getJSONArray("items").let { list -> List(list.length()) { task(find(list.getString(it).substringAfter('/')), "update", if (it == 0) "queued" else "waiting", "b1") } }))
            part[0] == "tasks" -> tasks.first { it.getString("id") == part[1] }.also { if (moving && it.getString("state") !in setOf("done", "failed", "waiting")) step(it) }
            method == "POST" && path == "hosts" -> total(host("h${hosts.size + 1}", body.getString("name"), body.getJSONArray("allow").let { list -> List(list.length()) { list.getString(it) } }, null)).put("token", "docker-token-for-tests")
            host == null -> "这台机器已经移除"
            part.size == 2 && method == "PUT" -> host.put("name", body.getString("name"))
            part.size == 2 && method == "DELETE" -> JSONObject().put("success", true).also {
                hosts.remove(host)
                boxes.removeIf { it.getString("host") == host.getString("id") }
            }
            part[2] == "token" -> total(host).put("allow", body.getJSONArray("allow")).put("token", "new-docker-token-for-tests")
            else -> {
                val box = boxes.firstOrNull { it.getString("host") == part[1] && it.getString("name") == part[3] } ?: return "没有这个容器"
                when (part.getOrNull(4)) {
                    null -> JSONObject(box.toString()).put("allow", host.getJSONArray("allow")).put("down", host.getBoolean("down"))
                        .put("hours", JSONArray(List(24) { if (box.isNull("memory") || it < 3) JSONObject.NULL else (box.getLong("memory") * (0.8 + it % 7 * 0.05)).toLong() }))
                        .put("tasks", JSONArray(tasks.filter { it.getString("container") == part[3] }))
                    "logs" -> JSONObject().put("lines", JSONArray(LOGS.mapIndexed { index, text -> JSONObject().put("at", now.minusSeconds(7_330L - index * 3).toString()).put("text", text).put("error", index > 3) }))
                    else -> task(box, part[4])
                }
            }
        }
    }

    private companion object {
        val LOGS = listOf(
            "backup started", "reading 14 tables from mysql:3306", "writing /backup/2026-12-30.sql.gz", "WARN disk usage 91%", "ERROR write /backup/2026-12-30.sql.gz: no space left on device", "exit with code 1",
        )
    }
}
