package com.norhaven.app.data

import org.json.JSONObject
import java.time.Instant
import java.time.ZoneOffset

/** 一个容器现在的样子。 */
data class Box(
    val host: String, val hostName: String, val name: String, val image: String,
    /** running、exited、restarting 等，与 Docker 的写法相同。 */
    val state: String,
    /** exit 异常退出、loop 反复重启、sick 健康检查不过，正常时为空。 */
    val trouble: String,
    val note: String,
    val exitCode: Int?, val startedAt: Instant?, val finishedAt: Instant?,
    /** 占整台机器处理器的百分比。 */
    val cpu: Double?,
    val memory: Long?, val ports: List<String>,
    /** Compose 项目的名称，不是用它启动的为空。 */
    val project: String,
    val version: String,
    /** 不能在 App 里更新的原因。 */
    val blocked: String,
    /** server 是 Norhaven 自己，agent 是装在机器上的小程序。 */
    val role: String,
    val policy: String, val update: Boolean,
    /** 查不到新版本的原因。 */
    val updateNote: String,
    /** GitHub 上的项目地址。 */
    val source: String,
    /** 正在进行的操作。 */
    val task: String,
) {
    val key get() = "$host/containers/$name"
    val running get() = state == "running"

    /** 停掉以后会自己再启动。 */
    val comesBack get() = policy.isNotEmpty() && policy != "no"

    fun matches(word: String) = name.contains(word, true) || image.contains(word, true) || hostName.contains(word, true)
}

/** 装了小程序的一台机器；[ago] 是多少秒前来过，还没装好时为空。 */
data class DockerHost(val id: String, val name: String, val allow: Set<String>, val ago: Long?, val down: Boolean, val total: Int) {
    val canRestart get() = "restart" in allow
    val canUpdate get() = "update" in allow
}

/** 一次操作；[steps] 是更新走过的每一步和开始的时间。 */
data class DockerTask(
    val id: String, val host: String, val hostName: String, val container: String, val action: String,
    /** waiting 排在后面、queued 等机器来取、running、done 或 failed。 */
    val state: String,
    val steps: List<Pair<String, Instant>>, val error: String, val note: String, val oldVersion: String, val newVersion: String, val ago: Long, val batch: String,
) {
    val over get() = state == "done" || state == "failed"
    val verb get() = VERBS[action] ?: "操作"

    companion object {
        val VERBS = mapOf("start" to "启动", "stop" to "停止", "restart" to "重启", "update" to "更新", "check" to "检查新版本")
    }
}

class DockerHome(val hosts: List<DockerHost>, val boxes: List<Box>, val tasks: List<DockerTask>) {
    val running get() = boxes.count { it.running }
    val stopped get() = boxes.size - running
    val broken get() = boxes.filter { box -> box.trouble.isNotEmpty() && host(box.host)?.down != true }
    val updates get() = boxes.filter { it.update }

    fun host(id: String) = hosts.firstOrNull { it.id == id }
}

/** 一个容器的详细情况；[hours] 是最近 24 小时每小时用的内存。 */
class BoxDetail(val box: Box, val allow: Set<String>, val hostDown: Boolean, val hours: List<Double?>, val tasks: List<DockerTask>)

class LogLine(val at: Instant?, val text: String, val error: Boolean)

/** 刚添加的机器；[token] 只出现这一次。 */
class NewHost(val id: String, val name: String, val token: String, val allow: Set<String>)

private fun JSONObject.number(name: String) = if (isNull(name)) null else optDouble(name).takeIf { !it.isNaN() }

// 还没有启动或结束过时，Docker 写的是公元 1 年。
private fun JSONObject.moment(name: String) = parseTime(text(name), ZoneOffset.UTC)?.takeIf { it.epochSecond > 0 }

fun JSONObject.toBox() = Box(
    text("host").orEmpty(), text("hostName").orEmpty(), text("name").orEmpty(), text("image").orEmpty(), text("state").orEmpty(), text("trouble").orEmpty(), text("note").orEmpty(),
    number("exitCode")?.toInt(), moment("startedAt"), moment("finishedAt"), number("cpu"), number("memory")?.toLong(), strings("ports"), text("project").orEmpty(), text("version").orEmpty(), text("blocked").orEmpty(),
    text("role").orEmpty(), text("policy").orEmpty(), optBoolean("update"), text("updateNote").orEmpty(), text("source").orEmpty(), text("task").orEmpty(),
)

fun JSONObject.toDockerHost() = DockerHost(getString("id"), text("name").orEmpty(), strings("allow").toSet(), number("ago")?.toLong(), optBoolean("down"), optInt("total"))

fun JSONObject.toDockerTask() = DockerTask(
    getString("id"), text("host").orEmpty(), text("hostName").orEmpty(), text("container").orEmpty(), text("action").orEmpty(), text("state").orEmpty(),
    objects("steps").map { it.text("step").orEmpty() to Instant.ofEpochSecond(it.optLong("at")) }, text("error").orEmpty(), text("note").orEmpty(),
    text("oldVersion").orEmpty(), text("newVersion").orEmpty(), optLong("ago"), text("batch").orEmpty(),
)

fun JSONObject.toDockerHome() = DockerHome(objects("hosts").map { it.toDockerHost() }, objects("containers").map { it.toBox() }, objects("tasks").map { it.toDockerTask() })

fun JSONObject.toBoxDetail() = BoxDetail(
    toBox(), strings("allow").toSet(), optBoolean("down"), getJSONArray("hours").let { list -> List(list.length()) { list.optDouble(it).takeIf { value -> !value.isNaN() } } },
    objects("tasks").map { it.toDockerTask() },
)

fun JSONObject.toLogLines() = objects("lines").map { LogLine(parseTime(it.text("at"), ZoneOffset.UTC), it.text("text").orEmpty(), it.optBoolean("error")) }

fun JSONObject.toNewHost() = NewHost(getString("id"), text("name").orEmpty(), getString("token"), strings("allow").toSet())

/** 在机器上运行的安装命令；[url] 是 Norhaven 的地址，[allow] 写在那台机器上，App 里改不了。 */
fun installCommand(url: String, token: String, allow: Set<String>): String =
    "curl -fsSL -H \"X-Docker-Token: $token\" $url/api/docker/install | sudo sh -s -- $url $token ${listOf("restart", "update").filter { it in allow }.joinToString(",")}".trim()

// ---------- 离线的经过 ----------

/** 一次离线里受影响的一项；[kind] 是 site、script 或 docker。 */
data class Affected(val kind: String, val name: String, val note: String, val started: Instant, val ended: Instant?, val about: About?)

/** 一台节点的一次离线，以及跟着它一起出问题的。 */
data class Incident(val id: Long, val service: String, val node: String, val name: String, val started: Instant, val told: Instant, val ended: Instant?, val seconds: Long, val items: List<Affected>)

/** 还没结束的一次离线是哪个节点的。 */
data class OpenIncident(val id: Long, val node: String)

private fun JSONObject.second(name: String): Instant? = if (isNull(name)) null else optLong(name).takeIf { it > 0 }?.let(Instant::ofEpochSecond)

suspend fun Api.incident(id: Long): Incident = call("GET", "/api/hub/incidents/$id") { body ->
    val started = body.second("started") ?: Instant.now()
    Incident(
        body.getLong("id"), body.text("service").orEmpty(), body.text("node").orEmpty(), body.text("name").orEmpty(), started, body.second("told") ?: started, body.second("ended"), body.optLong("seconds"),
        body.objects("items").map { Affected(it.text("kind").orEmpty(), it.text("name").orEmpty(), it.text("note").orEmpty(), it.second("started") ?: started, it.second("ended"), it.optJSONObject("about")?.toAbout()) },
    )
}
