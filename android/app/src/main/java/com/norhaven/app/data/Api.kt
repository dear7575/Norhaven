package com.norhaven.app.data

import java.io.ByteArrayOutputStream
import android.util.Base64
import com.norhaven.app.notify.PushTarget
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URLEncoder
import java.security.MessageDigest
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONException
import org.json.JSONObject

/** 登录信息：[token] 是这台手机自己的；从旧版升级上来、还没换成 Token 时用 [password]。 */
data class Session(val baseUrl: String, val password: String, val token: String = "") {
    val host get() = baseUrl.toHttpUrlOrNull()?.host ?: baseUrl
}

/** 服务器返回的错误，[message] 可直接显示给用户。 */
class ApiException(val code: Int, message: String) : IOException(message) {
    /** 地址能打开，但后面的 Norhaven 没有运行，由前面的反向代理回答。 */
    val down get() = code in 502..504 && message == serverError(code)
}

/** 手机自己取不到，可以改由服务器转发。 */
class OutOfReach(message: String) : IOException(message)

private fun serverError(code: Int) = "服务器返回错误（$code）"

/**
 * 整理用户输入的服务器地址，只保留协议、域名和端口。
 * 密码随每次请求发送，因此正式版只接受 https。
 */
fun normalizeServer(input: String, allowHttp: Boolean): String? {
    val raw = input.trim().ifEmpty { return null }
    val url = (if ("://" in raw) raw else "https://$raw").toHttpUrlOrNull() ?: return null
    if (!url.isHttps && !allowHttp) return null
    return HttpUrl.Builder().scheme(url.scheme).host(url.host).port(url.port).build().toString().trimEnd('/')
}

/** [kept] 不为空时，连不上服务器就用上次读到的内容。 */
class Api(private val session: Session, private val kept: Kept? = null) {

    /** 登录前确认地址后面是 Norhaven 服务器，密码也正确。 */
    suspend fun check() {
        val fine = try {
            call("GET", "/api/server") { it.optString("name") == "Norhaven" }
        } catch (error: ApiException) {
            // 密码不对和服务器出错照原样提示，其余说明那里是别的网站。
            if (error.code == 401 || error.code == 429 || error.code >= 500) throw error
            false
        }
        if (!fine) throw ApiException(0, NOT_NORHAVEN)
    }

    suspend fun serverVersion(): String? = call("GET", "/api/server") { it.text("version") }

    /** App 发布过的版本；[fresh] 让服务器重新去查一次。 */
    suspend fun releases(fresh: Boolean): ReleaseList = call("GET", "/api/app/releases", mapOf("fresh" to if (fresh) "true" else null)) { it.toReleaseList() }

    /**
     * 下载安装包到 [target]，[onProgress] 得到已下载的字节数；大小或校验码不对时抛出异常。
     * 平时由手机直接从 GitHub 下载；[relay] 表示改由 Norhaven 服务器转发，给连不上 GitHub 的手机用。
     */
    suspend fun downloadRelease(release: AppRelease, target: File, relay: Boolean, onProgress: (Long) -> Unit) = onIo {
        val digest = MessageDigest.getInstance("SHA-256")
        var done = 0L
        val opened = if (relay) execute(slow.newCall(request("GET", url("/api/app/releases/${segment(release.version)}/apk")))) else openGitHub(release.version)
        opened.use { response ->
            val source = response.body.byteStream()
            val buffer = ByteArray(64 * 1024)
            target.outputStream().use { out ->
                while (true) {
                    val count = try {
                        source.read(buffer)
                    } catch (_: IOException) {
                        throw ApiException(0, "下载中断了，请检查网络")
                    }
                    if (count < 0) break
                    done += count
                    if (done > release.size) break
                    digest.update(buffer, 0, count)
                    out.write(buffer, 0, count)
                    onProgress(done)
                }
            }
        }
        if (done != release.size || digest.digest().joinToString("") { "%02x".format(it) } != release.sha256) throw ApiException(0, "安装包不完整，请重新下载")
    }

    /** 打开 GitHub 发布页上的安装包。这个请求不带登录信息。 */
    private fun openGitHub(version: String): Response {
        val address = "$releasePage/download/v${segment(version)}/Norhaven-${segment(version)}.apk"
        val response = try {
            github.newCall(Request.Builder().url(address).build()).execute()
        } catch (_: IOException) {
            throw ApiException(0, "手机连不上 GitHub")
        }
        if (response.isSuccessful) return response
        response.close()
        throw ApiException(0, "GitHub 没有返回安装包（${response.code}）")
    }

    // ---------- 服务器设置 ----------

    suspend fun network(): NetworkSettings = call("GET", "/api/system/network-settings") { it.toNetwork() }

    suspend fun save(value: NetworkSettings): NetworkSettings = call("PUT", "/api/system/network-settings", body = value.toBody()) { it.toNetwork() }

    suspend fun telegram(): TelegramSettings = call("GET", "/api/telegram/settings") { it.toTelegram() }

    /** [token] 为空时保留原来的 Token。 */
    suspend fun saveTelegram(value: TelegramSettings, token: String): TelegramSettings = call("PUT", "/api/telegram/settings", body = value.toBody(token)) { it.toTelegram() }

    suspend fun sendTelegram(text: String) {
        call("POST", "/api/telegram/send", body = JSONObject().put("text", text)) {}
    }

    // ---------- 服务和通知 ----------

    /** 接入的服务和它们的节点。 */
    suspend fun hubOverview(): Overview = call("GET", "/api/hub/overview") { body ->
        Overview(body.getJSONArray("items").mapObjects { it.toHubService() }, body.optBoolean("encryption"), body.objects("alerts").mapNotNull { it.toFiring() },
            body.objects("incidents").map { OpenIncident(it.getLong("id"), "${it.text("service")}/${it.text("node")}") })
    }

    /** 用账号或密钥登录服务；[id] 不为空时重新登录已有的服务。 */
    suspend fun loginService(id: String?, form: LoginForm): LoginReply = call(
        "POST", "/api/hub/services/login",
        body = JSONObject().put("id", id ?: JSONObject.NULL).put("kind", form.kind).put("name", form.name.trim()).put("baseUrl", form.url.trim())
            .put("account", form.account.trim()).put("password", form.password).put("token", form.token.trim())
            .apply { if (form.shareUrl != null) put("shareUrl", form.shareUrl.trim()) },
    ) { it.toLoginReply() }

    suspend fun enterServiceCode(ticket: String, code: String): LoginReply =
        call("POST", "/api/hub/services/login/${segment(ticket)}", body = JSONObject().put("code", code.trim())) { it.toLoginReply() }

    suspend fun serviceActions(id: String): List<ServiceAction> =
        call("GET", "/api/hub/services/${segment(id)}/actions") { body -> body.getJSONArray("items").mapObjects { it.toServiceAction() } }

    /** 调用服务自己的接口，登录信息由服务器带上；[path] 里的名称要先编码，[body] 是 JSON 对象或列表。较慢的操作会等到完成。 */
    suspend fun outside(id: String, method: String, path: String, body: Any? = null, query: Map<String, String?> = emptyMap()): Any? {
        var reply = call(method, "/api/hub/services/${segment(id)}/api/$path", query, body ?: if (method == "PUT" || method == "PATCH") JSONObject() else null) { it }
        while (reply.has("job")) {
            val job = reply.getString("job")
            reply = call("GET", "/api/hub/jobs/${segment(job)}") { it }
        }
        return reply.opt("data")
    }

    /** 验证能否连上，返回读到的节点数。 */
    suspend fun testService(url: String, secret: String): Int = call("POST", "/api/hub/services/test", body = service(url, secret)) { it.getInt("nodes") }

    /** [id] 为空时新建；[secret] 为 null 时保留原来的密钥。 */
    suspend fun saveService(id: String?, name: String, url: String, secret: String?): HubService {
        val body = service(url, secret).put("name", name.trim())
        return if (id == null) call("POST", "/api/hub/services", body = body) { it.toHubService() }
        else call("PUT", "/api/hub/services/${segment(id)}", body = body) { it.toHubService() }
    }

    private fun service(url: String, secret: String?) = JSONObject().put("baseUrl", url.trim()).apply { if (secret != null) put("secret", secret.trim()) }

    /** 停用后服务器不再读取它，也不提醒。 */
    suspend fun enableService(id: String, on: Boolean) {
        call("PATCH", "/api/hub/services/${segment(id)}", body = JSONObject().put("enabled", on)) {}
    }

    suspend fun deleteService(id: String) {
        call("DELETE", "/api/hub/services/${segment(id)}") {}
    }

    suspend fun nodeHistory(node: Node, hours: Int): NodeHistory =
        call("GET", "/api/hub/services/${segment(node.serviceId)}/nodes/${segment(node.id)}/history", mapOf("hours" to "$hours")) { it.toHistory() }

    /** 一个 Komari 里全部节点最近一小时的走势。 */
    suspend fun nodeTrends(service: String): Map<String, NodeTrend> = call("GET", "/api/hub/services/${segment(service)}/trends") { it.toTrends() }

    /** [after] 只取编号更大的通知，用来补上没推送到的。 */
    suspend fun notices(limit: Int, offset: Int = 0, after: Long? = null, unread: Boolean = false, alert: Boolean = false, sourceId: String? = null, keyword: String = "", mails: Boolean = false): NoticePage =
        call("GET", "/api/notices", mapOf(
            "limit" to "$limit",
            "offset" to "$offset",
            "after" to after?.toString(),
            "unread" to if (unread) "true" else null,
            "alert" to if (alert) "true" else null,
            "sourceId" to sourceId,
            "keyword" to keyword.trim().ifEmpty { null },
            "mails" to if (mails) "true" else null,
        )) { body -> NoticePage(body.getJSONArray("items").mapObjects { it.toNotice() }, body.optInt("total"), body.optInt("unread")) }

    /** 标记已读；两项都为空时表示全部，返回标记的条数。 */
    suspend fun readNotices(id: Long? = null, sourceId: String? = null): Int =
        call("POST", "/api/notices/read", body = JSONObject().put("id", id ?: JSONObject.NULL).put("sourceId", sourceId ?: JSONObject.NULL)) { it.optInt("updated") }

    suspend fun deleteNotice(id: Long) {
        call("DELETE", "/api/notices/$id") {}
    }

    suspend fun noticeSources(): List<NoticeSource> = call("GET", "/api/notice-sources") { body -> body.getJSONArray("items").mapObjects { it.toNoticeSource() } }

    suspend fun addSource(name: String): NoticeSource = call("POST", "/api/notice-sources", body = JSONObject().put("name", name.trim())) { it.toNoticeSource() }

    suspend fun saveSource(value: NoticeSource): NoticeSource = call(
        "PATCH", "/api/notice-sources/${segment(value.id)}",
        body = JSONObject().put("name", value.name).put("level", value.level.value).put("forwardTelegram", value.telegram).put("nightMute", value.nightMute)
            .apply { if (value.chatId != null) put("chatId", value.chatId) },
    ) { it.toNoticeSource() }

    /** 换图标和颜色，传空的恢复自动；有 [picture] 时用图片，[icon] 是已经存着的图片时只换颜色。 */
    suspend fun styleSource(id: String, icon: String, hue: String, picture: ByteArray? = null): NoticeSource =
        call("PATCH", "/api/notice-sources/${segment(id)}", body = JSONObject().put("hue", hue).apply {
            if (picture != null) put("picture", Base64.encodeToString(picture, Base64.NO_WRAP)) else if (Look.pictureOf(icon) == null) put("icon", icon)
        }) { it.toNoticeSource() }

    /** 来源的图片。 */
    suspend fun picture(source: String): ByteArray = ByteArrayOutputStream().also { download("/api/notice-sources/${segment(source)}/picture", it) }.toByteArray()

    /** 让服务器取网站的图标，[url] 为空时取这个服务自己的。 */
    suspend fun siteIcon(source: String, url: String): ByteArray =
        call("POST", "/api/notice-sources/${segment(source)}/site-icon", body = JSONObject().put("url", url)) { Base64.decode(it.getString("picture"), Base64.DEFAULT) }

    /** 停用后脚本照常能发，但服务器不保存也不提醒。 */
    suspend fun enableSource(id: String, on: Boolean): NoticeSource =
        call("PATCH", "/api/notice-sources/${segment(id)}", body = JSONObject().put("enabled", on)) { it.toNoticeSource() }

    /** 打开脚本的菜单首页。 */
    suspend fun openMenu(id: String): MenuReply = call("POST", "/api/notice-sources/${segment(id)}/menu", body = JSONObject()) { it.toMenuReply() }

    /** 按下页面上的按钮。 */
    suspend fun pressMenu(id: String, messageId: Long, data: String): MenuReply =
        call("POST", "/api/notice-sources/${segment(id)}/menu", body = JSONObject().put("messageId", messageId).put("data", data)) { it.toMenuReply() }

    /** 页面的最新内容，服务器已经不记得时为空。 */
    suspend fun menuPage(id: String, messageId: Long): MenuPage? = call("GET", "/api/notice-sources/${segment(id)}/menu/$messageId") { it.toMenuReply().page }

    suspend fun renewToken(id: String): NoticeSource = call("POST", "/api/notice-sources/${segment(id)}/token") { it.toNoticeSource() }

    suspend fun testSource(id: String) {
        call("POST", "/api/notice-sources/${segment(id)}/test") {}
    }

    suspend fun deleteSource(id: String) {
        call("DELETE", "/api/notice-sources/${segment(id)}") {}
    }

    /** 服务器推送用的公钥，申请推送地址时需要。 */
    suspend fun pushKey(): String = call("GET", "/api/push") { it.getString("publicKey") }

    suspend fun pushDevices(): List<PushDevice> = call("GET", "/api/push") { body ->
        body.getJSONArray("devices").mapObjects {
            PushDevice(it.getString("id"), it.getString("label"), parseTime(it.text("createdAt"), ZoneOffset.UTC), parseTime(it.text("lastSentAt"), ZoneOffset.UTC))
        }
    }

    /** 登记这台手机，返回设备编号。 */
    suspend fun savePush(target: PushTarget, label: String): String {
        val keys = JSONObject().put("p256dh", target.publicKey).put("auth", target.auth)
        val body = JSONObject().put("endpoint", target.url).put("keys", keys).put("label", label)
        return call("POST", "/api/push/subscriptions", body = body) { it.getString("id") }
    }

    suspend fun deletePush(id: String) {
        call("DELETE", "/api/push/subscriptions/$id") {}
    }

    /** 让服务器立即推送一条测试消息；服务器连不上推送服务时会抛出带原因的异常。 */
    suspend fun testPush(id: String) {
        call("POST", "/api/push/subscriptions/$id/test", body = JSONObject()) {}
    }

    /** 下载邮件里的附件。 */
    suspend fun downloadFile(service: String, mail: String, file: String, target: OutputStream) = download("/api/hub/services/${segment(service)}/files/${segment(mail)}/${segment(file)}", target)

    /**
     * 把 [open] 打开的内容传到网盘的 [path]，不先读进内存；[size] 为空表示不知道多大。
     * 返回最后的名称，以及网盘还要接着传时的任务编号。
     */
    suspend fun upload(service: String, path: String, size: Long?, open: () -> InputStream, onProgress: (Long) -> Unit): Pair<String, String?> = onIo {
        val content = object : RequestBody() {
            override fun contentType() = BINARY
            override fun contentLength() = size ?: -1

            // 断开后不自动重发，免得同一个文件传两份。
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                open().use { source ->
                    val buffer = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        val count = source.read(buffer)
                        if (count < 0) break
                        sink.write(buffer, 0, count)
                        done += count
                        onProgress(done)
                    }
                }
            }
        }
        val address = url("/api/hub/services/${segment(service)}/content") { addQueryParameter("path", path) }
        val reply = execute(patient.newCall(signed(address).put(content).build())).use { it.body.string() }
        read(reply) { it.getString("name") to it.text("task") }
    }

    /** 把 [content] 整个交过去。 */
    internal suspend fun <T> send(path: String, query: Map<String, String>, content: ByteArray, parse: (JSONObject) -> T): T {
        val address = url(path) { query.forEach { (key, value) -> addQueryParameter(key, value) } }
        val text = onIo { execute(patient.newCall(signed(address).post(content.toRequestBody(BINARY)).build())).use { it.body.string() } }
        return read(text, parse)
    }

    /**
     * 接收 AI 助手的一次回答或执行，直到结束。中途断开时自动接上，不会漏也不会重复。
     *
     * 每一步交给 [onStep]，在调用的线程上执行。
     */
    suspend fun follow(run: String, onStep: (JSONObject) -> Unit) = coroutineScope {
        val steps = Channel<JSONObject>(Channel.UNLIMITED)
        launch {
            var start = 0
            var tries = 0
            var over = false
            while (!over) {
                try {
                    onIo {
                        execute(talk.newCall(request("GET", url("/api/assistant/runs/${segment(run)}") { addQueryParameter("start", "$start") }))).use { response ->
                            val source = response.body.source()
                            while (!over) {
                                val line = source.readUtf8Line() ?: break
                                if (line.startsWith("id:")) start = line.removePrefix("id:").trim().toIntOrNull() ?: start
                                if (!line.startsWith("data:")) continue
                                val step = runCatching { JSONObject(line.removePrefix("data:").trim()) }.getOrNull() ?: continue
                                tries = 0
                                over = step.optString("type") in setOf("done", "error")
                                steps.trySend(step)
                            }
                        }
                    }
                } catch (error: IOException) {
                    // 服务器说没有这次回答时，再试也没用。
                    if (error is ApiException && error.code in 400..499 || tries >= FOLLOW_TRIES) throw error
                }
                if (over) break
                if (++tries > FOLLOW_TRIES) throw ApiException(0, "连接断开了，请重试")
                delay(tries * FOLLOW_WAIT_MS)
            }
            steps.close()
        }
        for (step in steps) onStep(step)
    }

    /** 从网盘下载 [link]：平时手机直接去取，不带登录信息；[relay] 表示改由服务器转发 [path]。 */
    suspend fun downloadDrive(service: String, path: String, link: DriveLink, relay: Boolean, target: OutputStream, onProgress: (Long) -> Unit) = onIo {
        val opened = if (relay) execute(patient.newCall(signed(url("/api/hub/services/${segment(service)}/content") { addQueryParameter("path", path) }).build())) else openAway(link.url)
        var done = 0L
        opened.use { response ->
            val source = response.body.byteStream()
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = try {
                    source.read(buffer)
                } catch (_: IOException) {
                    throw ApiException(0, "下载中断了，请重试")
                }
                if (count < 0) break
                target.write(buffer, 0, count)
                done += count
                onProgress(done)
            }
        }
        // 有的网盘出错时也说成功，给的却是一个网页。
        if (link.size > 0 && done != link.size) throw if (relay) ApiException(0, "没有下载完整，请重试") else OutOfReach("网盘没有给出完整的文件")
    }

    private fun openAway(address: String): Response {
        val target = address.toHttpUrlOrNull() ?: throw OutOfReach("网盘没有给出下载地址")
        val response = try {
            github.newCall(Request.Builder().url(target).build()).execute()
        } catch (_: IOException) {
            throw OutOfReach("手机连不上网盘")
        }
        if (response.isSuccessful) return response
        response.close()
        throw OutOfReach("网盘没有给出文件（${response.code}）")
    }

    /** 把 [path] 的内容写进 [target]。 */
    internal suspend fun download(path: String, target: OutputStream) = onIo {
        execute(slow.newCall(request("GET", url(path)))).use { it.body.byteStream().copyTo(target) }
        Unit
    }

    /**
     * 与服务器保持连接，直到断开。会阻塞当前线程，调用 [Call.cancel] 可提前结束。
     *
     * [onRead] 通知在别处被读过；参数为 null 表示不止一条。
     * [onChange] 收到新通知或状态变化。
     */
    fun listen(onCall: (Call) -> Unit, onOpen: () -> Unit, onRead: (id: Long?) -> Unit = {}, onChange: () -> Unit) {
        val call = stream.newCall(request("GET", url("/api/events")))
        onCall(call)
        execute(call).use { response ->
            onOpen()
            val source = response.body.source()
            while (true) {
                val line = source.readUtf8Line() ?: return
                if (!line.startsWith("data:")) continue
                val data = runCatching { JSONObject(line.removePrefix("data:").trim()) }.getOrNull() ?: continue
                if (data.optString("type") == "notice_read") onRead(data.optJSONObject("data")?.optLong("noticeId")?.takeIf { it > 0 })
                onChange()
            }
        }
    }

    internal suspend fun <T> call(
        method: String,
        path: String,
        query: Map<String, String?> = emptyMap(),
        body: Any? = null,
        client: OkHttpClient = slow,
        parse: (JSONObject) -> T,
    ): T {
        val old = kept.takeIf { method == "GET" }
        return try {
            onIo {
                val request = request(method, url(path) { query.forEach { (key, value) -> if (value != null) addQueryParameter(key, value) } }, body)
                val text = execute(client.newCall(request)).use { it.body.string() }
                read(text, parse).also { old?.put(path, query, text) }
            }
        } catch (error: IOException) {
            if (error is ApiException) {
                if (error.code >= 500 && !error.down) Problems.add("服务器出错（${error.code}）", "${method} ${plain(path)}\n${Problems.clean(error.message.orEmpty())}")
                if (!error.down) throw error
            }
            read(old?.let { onIo { it.take(path, query) } } ?: throw error, parse)
        }
    }

    private fun <T> read(text: String, parse: (JSONObject) -> T): T = try {
        parse(JSONObject(text))
    } catch (error: JSONException) {
        Problems.add("读取失败", Problems.trace(error))
        throw ApiException(200, NOT_NORHAVEN)
    }

    /** 去掉路径里的编号，只留下是哪个接口。 */
    private fun plain(path: String) = path.split('/').joinToString("/") { part -> if (part.any(Char::isDigit) || part.length > 24) "…" else part }

    private fun url(path: String, block: HttpUrl.Builder.() -> Unit = {}): HttpUrl =
        (session.baseUrl + path).toHttpUrlOrNull()?.newBuilder()?.apply(block)?.build()
            ?: throw ApiException(0, "服务器地址无效")

    private fun signed(url: HttpUrl) = Request.Builder().url(url)
        .run { if (session.token.isNotEmpty()) header("x-device-token", session.token) else header("x-admin-password", session.password) }

    private fun request(method: String, url: HttpUrl, body: Any? = null): Request = signed(url)
        .method(method, (body ?: if (method == "POST") JSONObject() else null)?.toString()?.toRequestBody(JSON))
        .build()

    private fun execute(call: Call): Response {
        val response = call.execute()
        if (response.isSuccessful) return response
        response.use {
            val body = runCatching { JSONObject(it.body.string()) }.getOrNull()
            val detail = body?.opt("error") as? String
            throw ApiException(it.code, when {
                // 手机被退出时，服务器会说明原因。
                it.code == 401 -> detail?.takeIf { text -> text.any { one -> one.code > 0x2E80 } } ?: "密码不正确"
                it.code == 503 && detail == "backend unavailable" -> "服务器正在启动或暂时不可用，请稍后再试"
                it.code == 422 || detail == "invalid input" -> invalid((body?.optJSONArray("detail") ?: body?.optJSONArray("details"))?.optJSONObject(0))
                !detail.isNullOrBlank() -> detail
                else -> serverError(it.code)
            })
        }
    }

    companion object {
        private val JSON = "application/json".toMediaType()
        private val BINARY = "application/octet-stream".toMediaType()

        // 不跟随跳转，避免把密码带到其他网站。
        private val base = OkHttpClient.Builder()
            .followRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .build()

        // 同步邮箱、生成地址要等上游响应，读取时间放宽。
        private val slow = base.newBuilder().readTimeout(90, TimeUnit.SECONDS).build()

        // 传文件时，服务器要等网盘收完才回答；手机网络慢时，一小块也可能要传很久。
        private val patient = base.newBuilder().readTimeout(150, TimeUnit.SECONDS).writeTimeout(120, TimeUnit.SECONDS).build()

        // 服务器每 50 秒发一次心跳，两次都没收到就视为连接已断。
        private val stream = base.newBuilder().readTimeout(110, TimeUnit.SECONDS).build()

        // 回答时服务器每 15 秒至少发一次。
        private val talk = base.newBuilder().readTimeout(40, TimeUnit.SECONDS).build()
        private const val FOLLOW_TRIES = 6
        private const val FOLLOW_WAIT_MS = 500L

        // GitHub 会跳转到存放文件的地址，这里要跟着走，但不接受从 https 跳到 http。
        private val github = base.newBuilder().followRedirects(true).followSslRedirects(false).readTimeout(30, TimeUnit.SECONDS).build()

        /** 发布页的地址，测试时换成模拟的。 */
        internal var releasePage = "https://github.com/dear7575/Norhaven/releases"

        private suspend fun <T> onIo(block: () -> T): T = try {
            runInterruptible(Dispatchers.IO, block)
        } catch (error: IOException) {
            // 主动取消请求也会抛出网络异常，此时应按取消处理，不能提示连接失败。
            currentCoroutineContext().ensureActive()
            throw error
        }
    }
}

/** 服务器校验没有通过的那一项；没有中文说明时按字段给出提示。 */
private fun invalid(detail: JSONObject?): String {
    val message = detail?.optString("msg").orEmpty().removePrefix("Value error, ")
    if (message.any { it.code > 0x2E80 }) return message
    val field = detail?.optJSONArray("loc")?.let { loc -> (0 until loc.length()).map { loc.optString(it) } }.orEmpty()
    return when {
        "proxyUrl" in field -> "代理地址格式不正确，要以 http:// 或 https:// 开头"
        "baseUrl" in field || "webhookBaseUrl" in field -> "地址格式不正确，要以 http:// 或 https:// 开头"
        field.any { it == "to" || it == "cc" || it == "bcc" } -> "收件地址格式不正确"
        "token" in field || "botToken" in field -> "Token 格式不正确"
        else -> "填写的内容不符合要求，请检查后重试"
    }
}

/** 解析各个服务返回的内容；服务升级后格式变了时，按读取失败处理，不能让 App 退出。 */
inline fun <T> parsing(block: () -> T): T = try {
    block()
} catch (error: JSONException) {
    throw unreadable(error)
} catch (error: ClassCastException) {
    throw unreadable(error)
}

fun unreadable(error: Exception): ApiException {
    Problems.add("读取失败", Problems.trace(error))
    return ApiException(0, UNREADABLE)
}

const val UNREADABLE = "返回的内容无法识别，可能是版本有变化"

/** 把异常转成能看懂的提示。 */
fun Throwable.readable(): String = when (this) {
    is ApiException, is OutOfReach -> message.orEmpty()
    is java.net.UnknownHostException -> "找不到服务器，请检查地址和网络"
    is java.net.SocketTimeoutException -> "服务器响应超时，请稍后再试"
    is javax.net.ssl.SSLException -> "无法建立安全连接，请检查服务器的 HTTPS 证书"
    is IOException -> "连接不上服务器，请检查网络"
    else -> message ?: "操作失败"
}

const val NOT_NORHAVEN = "这不是 Norhaven 服务器的地址"

internal fun NetworkSettings.toBody() = JSONObject().put("proxyUrl", proxy).put("timeoutMs", timeoutMs)

internal fun JSONObject.toNetwork() = NetworkSettings(text("proxyUrl").orEmpty(), getInt("timeoutMs"))

internal fun TelegramSettings.toBody(token: String): JSONObject {
    val body = JSONObject().put("enabled", enabled).put("chatId", chatId.trim())
    if (mail != null) body.put("messageFormat", if (mail.html) "html" else "plain").put("webhookBaseUrl", mail.webhook.trim())
    if (token.isNotBlank()) body.put("botToken", token.trim())
    return body
}

internal fun JSONObject.toTelegram() = TelegramSettings(
    enabled = optBoolean("enabled"),
    chatId = text("chatId").orEmpty(),
    tokenPreview = text("botTokenPreview"),
    hasToken = optBoolean("hasBotToken"),
    mail = if (has("messageFormat")) TelegramMail(text("messageFormat") != "plain", text("webhookBaseUrl").orEmpty(), optBoolean("commandsInstalled")) else null,
)

/** 编码网址路径里的一段。 */
fun segment(id: String): String = URLEncoder.encode(id, "UTF-8").replace("+", "%20")
