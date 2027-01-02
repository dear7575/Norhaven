package com.norhaven.app

import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.sin

/** 示例服务器里的管理中心：接入的服务、节点、通知和来源。 */
class FakeHub(private val now: Instant) {
    /** ClawEmail 的管理密码换过，要重新登录。 */
    var mailLost = false

    /** ClawEmail 连不上的原因。 */
    var mailError: String? = null

    /** “邮件”里要处理的问题，例如 Claw 账号断开。 */
    val mailIssues = JSONArray()

    /** 服务读取失败的原因。 */
    var serviceError: String? = null
    val services = CopyOnWriteArrayList<JSONObject>()
    val nodes = CopyOnWriteArrayList<JSONObject>()
    val notices = CopyOnWriteArrayList<JSONObject>()
    val sources = CopyOnWriteArrayList<JSONObject>()
    val npm = FakeNpm(now)
    val store = FakeSubStore(now)
    val renewlet = FakeRenewlet()
    val komari = FakeKomari(now, nodes)
    val pit = FakeMailpit(now)
    val watched = FakeSites(now)
    val containers = FakeContainers(now)

    /** 还没结束的离线，以及各次的经过。 */
    val incidents = CopyOnWriteArrayList<JSONObject>()

    /** 正在发生的告警。 */
    val alerts = CopyOnWriteArrayList<JSONObject>()

    fun fire(node: String, metric: String, value: Int?, seconds: Long) {
        alerts += JSONObject().put("service", "k1").put("node", node).put("name", nodes.first { it.getString("id") == node }.getString("name")).put("metric", metric).put("value", value ?: JSONObject.NULL).put("seconds", seconds)
    }
    val actions = CopyOnWriteArrayList<JSONObject>()

    /** 服务器能否保存账号登录信息。 */
    var encryption = true

    /** 正在等验证码的服务。 */
    private var waiting = "npm"

    /** 已接入的服务登录失效。 */
    var loginLost = false

    /** 用管理员账号登录 Komari。 */
    fun signKomari() {
        services.first { it.getString("kind") == "komari" }.put("method", "account").put("account", "admin")
    }

    private fun addMail() {
        services += JSONObject("""{"id":"$MAIL","kind":"clawemail","name":"邮件","baseUrl":"https://mail.example.com","hasSecret":true,"account":"","method":"account","shareUrl":"https://mail.example.com"}""")
        source("svc-$MAIL", "clawemail", "邮件", "ring", null, 60)
    }

    private fun addKomari() {
        services += JSONObject("""{"id":"k1","kind":"komari","name":"Komari","baseUrl":"https://status.example.com","hasSecret":true,"account":"","method":"key"}""")
    }

    fun addNpm() {
        services += JSONObject("""{"id":"n1","kind":"npm","name":"反向代理","baseUrl":"https://npm.example.com","hasSecret":true,"account":"admin@example.com","method":"account"}""")
    }

    fun addSubStore() {
        services += JSONObject("""{"id":"s1","kind":"substore","name":"我的订阅","baseUrl":"https://sub.example.com","hasSecret":true,"account":"","method":"address","shareUrl":"https://sub.example.com"}""")
    }

    fun addRenewlet() {
        services += JSONObject("""{"id":"r1","kind":"renewlet","name":"Renewlet","baseUrl":"https://renew.example.com","hasSecret":true,"account":"me@example.com","method":"account","shareUrl":"https://renew.example.com"}""")
    }

    fun addSites() {
        services += JSONObject("""{"id":"w1","kind":"sites","name":"网址监测","baseUrl":"","hasSecret":false,"account":"","method":"open"}""")
        source("svc-w1", "sites", "网址监测", "ring", null, 60)
    }

    fun addDocker() {
        services += JSONObject("""{"id":"d1","kind":"docker","name":"容器","baseUrl":"","hasSecret":false,"account":"","method":"open"}""")
        source("svc-d1", "docker", "容器", "ring", null, 60)
    }

    val rules = FakeRules(now)
    val assistant = FakeAssistant(now)
    val drive = FakeDrive(now)

    /** 示例服务器自己的地址，网盘的下载地址也指到这里。 */
    var address = ""

    fun addDrive() {
        services += JSONObject("""{"id":"o1","kind":"openlist","name":"网盘","baseUrl":"https://drive.example.com","hasSecret":true,"account":"norhaven","method":"account"}""")
        source("svc-o1", "openlist", "网盘", "ring", null, 60)
    }

    /** 东京 02 离线，影响两个网址和一台机器的小程序；[over] 时已经恢复。 */
    fun addIncident(over: Boolean = false) {
        fun at(seconds: Long) = now.minusSeconds(seconds).epochSecond
        fun one(kind: String, name: String, from: Long, about: JSONObject?) = JSONObject().put("kind", kind).put("name", name).put("note", "").put("started", at(from)).put("ended", if (over) at(60) else JSONObject.NULL).put("about", about ?: JSONObject.NULL)
        incidents += JSONObject().put("id", 7).put("service", "k1").put("node", "n1").put("name", "东京 02").put("started", at(730)).put("told", at(600)).put("ended", if (over) at(90) else JSONObject.NULL).put("seconds", if (over) 640 else 730)
            .put("items", JSONArray(listOf(
                one("site", "博客", 640, JSONObject("""{"type":"site","service":"w1","id":"1","name":"博客"}""")), one("site", "网盘", 635, JSONObject("""{"type":"site","service":"w1","id":"2","name":"网盘"}""")),
                one("docker", "东京 02", 420, JSONObject("""{"type":"docker","service":"d1","id":"h2","name":"东京 02"}""")), one("script", "备份脚本", 300, JSONObject("""{"type":"script","service":"","id":"backup","name":"备份脚本"}""")),
            )))
        add("svc-k1", if (over) "东京 02 已恢复在线" else "东京 02 离线，影响 2 个网址", if (over) "离线 11 分钟，2 个网址都恢复了" else "博客、网盘", 10, alert = !over)
            .put("about", JSONObject("""{"type":"node","service":"k1","id":"n1","name":"东京 02","incident":7}"""))
    }

    /** 自动处理在问要不要执行。 */
    fun addRuleNotice() {
        source("norhaven", "norhaven", "Norhaven", "ring", null, 4)
        add("norhaven", "流量快用完就换线路", "香港 01 的本月流量到 90%，要执行吗？", 4, alert = true).put("about", JSONObject("""{"type":"rule","service":"","id":"r1","name":"流量快用完就换线路"}"""))
    }

    fun addMailpit() {
        services += JSONObject("""{"id":"p1","kind":"mailpit","name":"Mailpit","baseUrl":"http://mailpit:8025","hasSecret":true,"account":"","method":"open"}""")
        source("svc-p1", "mailpit", "Mailpit", "ring", null, 60)
    }

    /** Mailpit 收到新邮件时的提醒。 */
    fun addPitNotice(mail: String, title: String, body: String, code: String?) = addMailNotice(mail, title, body, code, "p1")

    /** 邮件收到新邮件时的提醒。 */
    fun addMailNotice(mail: String, title: String, body: String, code: String?, service: String = MAIL) =
        add("svc-$service", title, body, 0).put("mail", JSONObject().put("id", mail).put("serviceId", service).put("code", code ?: JSONObject.NULL))

    /** 推送里的内容，与 [notice] 相同。 */
    fun payload(notice: JSONObject) = JSONObject().put("title", notice.getString("title")).put("body", notice.getString("body")).put("noticeId", notice.getLong("id"))
        .put("sourceName", notice.getString("sourceName")).put("kind", notice.getString("kind")).put("alert", notice.getBoolean("alert")).put("silent", notice.getBoolean("silent"))
        .put("nightMute", notice.getBoolean("nightMute")).put("code", notice.optJSONObject("mail")?.get("code") ?: JSONObject.NULL).put("mail", notice.opt("mail") ?: JSONObject.NULL)
        .toString().toByteArray()

    /** 登录服务：密码错误、需要验证码和成功三种情况。 */
    private fun login(body: JSONObject): JSONObject {
        if (body.getString("kind") == "substore") {
            if (body.getString("baseUrl").endsWith("/wrong")) return error("没有找到 Sub-Store 后台，请填写带后台路径的完整地址")
            if (services.none { it.getString("kind") == "substore" }) addSubStore()
            return JSONObject().put("service", overview(services.first { it.getString("kind") == "substore" }.put("name", body.getString("name"))))
        }
        if (body.getString("kind") == "clawemail") {
            if (body.getString("password") == "wrong") return error("管理密码不正确")
            if ("nothing" in body.getString("baseUrl")) return error("这个地址没有找到 ClawEmail，请检查地址")
            mailLost = false
            if (services.none { it.getString("id") == MAIL }) addMail()
            return JSONObject().put("service", overview(services.first { it.getString("id") == MAIL }.put("name", body.getString("name")).put("baseUrl", body.getString("baseUrl"))))
        }
        if (body.getString("kind") == "sites") {
            if (services.none { it.getString("kind") == "sites" }) addSites()
            return JSONObject().put("service", overview(services.first { it.getString("kind") == "sites" }))
        }
        if (body.getString("kind") == "docker") {
            if (services.none { it.getString("kind") == "docker" }) addDocker()
            return JSONObject().put("service", overview(services.first { it.getString("kind") == "docker" }))
        }
        if (body.getString("password") == "wrong") return error(if (body.getString("kind") == "komari") "用户名或密码不正确" else "邮箱或密码不正确")
        waiting = body.getString("kind")
        if (body.getString("password") == "need-code") return JSONObject().put("ticket", "t1").put("seconds", 300).put("recovery", false)
        return entered(body)
    }

    private fun entered(body: JSONObject): JSONObject {
        loginLost = false
        renewlet.readonly("", "")
        val kind = body.optString("kind", waiting)
        if (services.none { it.getString("kind") == kind }) if (kind == "npm") addNpm() else if (kind == "komari") addKomari() else if (kind == "mailpit") addMailpit() else if (kind == "openlist") addDrive() else addRenewlet()
        if (kind == "komari") signKomari()
        val target = services.first { it.getString("kind") == kind }
        if (body.has("name")) target.put("name", body.getString("name")).put("baseUrl", body.getString("baseUrl"))
        return JSONObject().put("service", overview(target))
    }

    private fun overview(service: JSONObject): JSONObject {
        val item = JSONObject(service.toString()).put("error", serviceError ?: JSONObject.NULL).put("nodes", if (serviceError == null && service.getString("id") == "k1") JSONArray(nodes) else JSONArray())
        if (service.getString("kind") == "clawemail") return when {
            mailLost -> item.put("state", "login").put("error", MAIL_LOST)
            mailError != null -> item.put("state", "down").put("error", mailError)
            else -> item.put("error", JSONObject.NULL).put("state", "ok").put("summary", "4 封未读").put("issues", mailIssues)
        }
        if (service.getString("kind") == "substore") return item.put("state", "ok").put("summary", "${store.rows("subs").size} 条订阅 · ${store.rows("collections").size} 个组合").put("issues", store.issues())
        if (service.getString("kind") == "sites") {
            val down = watched.items.filter { it.getBoolean("enabled") && it.getString("state") == "down" }
            return item.put("state", "ok").put("summary", "${watched.items.size - down.size} 个能打开 · ${down.size} 个打不开")
                .put("issues", JSONArray(down.map { JSONObject().put("key", "site:${it.getString("id")}").put("title", "${it.getString("name")} 打不开").put("detail", it.getString("error")).put("target", "sites/${it.getString("id")}") }))
        }
        if (service.getString("kind") == "docker") return item.put("state", "ok").put("summary", containers.summary).put("issues", containers.issues)
        if (service.getString("kind") == "openlist") return if (loginLost) item.put("state", "login").put("error", "登录已到期，需要输入验证码") else item.put("state", "ok").put("summary", "3 个存储").put("issues", JSONArray())
        if (service.getString("kind") == "mailpit") return item.put("state", "ok").put("summary", pit.summary).put("counts", pit.counts)
        if (service.getString("kind") == "renewlet") {
            item.put("state", "ok").put("summary", "6 项使用中 · 30 天内 5 项要付").put("issues", renewlet.issues())
            return if (loginLost) item.put("state", "login").put("error", "登录已到期，需要输入验证码") else item
        }
        if (service.getString("kind") == "komari") return if (loginLost && service.optString("method") == "account") item.put("state", "login").put("error", "登录已到期，需要输入验证码") else item
        return if (loginLost) item.put("state", "login").put("error", "登录已失效，请重新登录").put("issues", JSONArray())
        else item.put("state", "ok").put("summary", "${npm.rows("proxy-hosts").size + 2} 个站点 · ${npm.rows("certificates").size} 张证书").put("issues", npm.issues())
    }

    /** 模拟脚本返回的页面，由后端测试里的机器人生成。 */
    private val menu = JSONObject(FakeHub::class.java.getResource("/menu.json")!!.readText())
    val presses = CopyOnWriteArrayList<String>()
    var menuError: String? = null
    private var version = 1L

    private fun page(name: String, id: Long) = JSONObject(menu.getJSONObject(name).toString()).put("messageId", id).put("version", ++version)

    /** 第一个来源带上菜单，并有一条能处理的登录提醒。 */
    fun addMenu() {
        sources.first().put("menu", true).put("online", true).put("chatId", "10086")
        val alert = menu.getJSONObject("alert")
        val item = add("ssh", alert.getString("title"), "密钥指纹未登记，请核对", 1)
        item.put("page", page("alert", item.getLong("id")))
    }

    private fun press(body: JSONObject): JSONObject {
        menuError?.let { return error(it) }
        if (body.isNull("data")) return JSONObject().put("page", page("start", 1_800_000_000)).put("toast", JSONObject.NULL)
        val data = body.getString("data")
        presses += data
        val name = when (data.substringBefore(':')) {
            "add" -> "confirm"
            "yes", "ignore", "cancel" -> "done"
            "del" -> "removing"
            "drop" -> "removed"
            "run_backup_a", "run_backup_b" -> "started"
            else -> data.removePrefix("refresh_")
        }
        val id = body.getLong("messageId")
        notices.firstOrNull { it.getLong("id") == id }?.let { it.put("page", it.getJSONObject("page").put("buttons", menu.getJSONObject(name).getJSONArray("buttons"))) }
        return JSONObject().put("page", page(name, id)).put("toast", JSONObject.NULL)
    }

    init {
        addMail()
        addKomari()
        node("东京 02", "JP", "日常", 0, 0.0, 0.0, 0.0, null, online = false)
        node("香港 01", "HK", "日常", 42, 18.0, 0.61, 0.88, 36.0, 8_600_000, 1_990_000)
        node("洛杉矶 01", "US", "落地", 118, 6.0, 0.34, 0.47, 158.0, 2_700_000, 840_000)
        node("法兰克福 01", "DE", "落地", 9, 11.0, 0.52, 0.29, 203.0, 940_000, 310_000)
        node("新加坡 01", "SG", "日常", 76, 9.0, 0.45, 0.38, 62.0, 620_000, 104_000)
        node("首尔 01", "KR", "日常", 31, 14.0, 0.57, 0.42, 48.0, 100_000, 90_000)
        node("伦敦 01", "GB", "落地", 0, 97.0, 0.96, 0.33, null, 0, 0)
        node("圣何塞 01", "US", "落地", 220, 3.0, 0.21, 0.12, 149.0, 30_000, 12_000)
        komari.start()
        source("ssh", "script", "SSH 登录提醒", "ring", "1234567890:abcdefghijklmnopqrstuvwxyzABCDEFGHI", 14)
        source("backup", "script", "备份脚本", "list", "2234567890:abcdefghijklmnopqrstuvwxyzABCDEFGHI", 700)
        source("svc-k1", "komari", "Komari", "ring", null, 3)
        // 排在最后，与服务器上先添加的在前不同，免得测试里数来源时受影响。
        sources += sources.removeAt(0)
        add("backup", "数据库备份完成", "1.2 GB，用时 48 秒", 1560, unread = false)
        add("svc-k1", "洛杉矶 01 恢复在线", "离线 2 分钟", 1500, unread = false)
        add("backup", "流量日报", "昨日共 91 GB", 700, unread = false)
        add("ssh", "SSH 登录提醒", "洛杉矶 01\ndeploy 登录成功\n来源 203.0.113.8", 172)
        add("ssh", "SSH 登录提醒", "香港 01\nroot 登录成功\n来源 203.0.113.8", 14)
        add("svc-k1", "东京 02 离线", "最后在线 21:03", 3, alert = true)
    }

    private fun node(name: String, region: String, group: String, days: Long, cpu: Double, ram: Double, disk: Double, ping: Double?, down: Long = 0, up: Long = 0, online: Boolean = true) {
        val total = 8L shl 30
        val space = 80L shl 30
        nodes += JSONObject().put("id", "n${nodes.size + 1}").put("name", name).put("region", region).put("group", group).put("os", "Debian 13").put("cores", 4)
            .put("online", online).put("lastSeen", now.minusSeconds(if (online) 2 else 190).toString()).put("uptime", days * 86_400 + 7_300)
            .put("cpu", cpu).put("ram", (total * ram).toLong()).put("ramTotal", total).put("disk", (space * disk).toLong()).put("diskTotal", space)
            .put("netIn", down).put("netOut", up).put("ping", ping ?: JSONObject.NULL).put("loss", if (ping == null) JSONObject.NULL else 0)
            .put("pings", if (ping == null) JSONArray() else JSONArray(LINES.map { (name, more) -> JSONObject().put("id", name).put("name", name).put("latest", if (more == null) JSONObject.NULL else ping + more).put("loss", if (more == null) 100 else 0) }))
            .put("trafficUsed", 612L shl 30).put("trafficLimit", 1L shl 40).put("trafficResetAt", now.plus(Duration.ofDays(4)).toString())
    }

    /** 各来源存下的图片，和能取到图标的网站；服务自己的网站写空。 */
    val pictures = mutableMapOf<String, ByteArray>()
    val siteIcons = mutableMapOf<String, ByteArray>()

    private fun restyle(target: JSONObject, body: JSONObject) {
        check(!body.optString("icon").startsWith("image:")) { "服务器不收图片的编号" }
        body.keys().forEach { if (it != "picture") target.put(it, body.get(it)) }
        val picture = body.optString("picture").ifEmpty { null }?.let { java.util.Base64.getDecoder().decode(it) }
        if (picture != null) {
            pictures[target.getString("id")] = picture
            target.put("icon", "image:" + java.security.MessageDigest.getInstance("SHA-256").digest(picture).joinToString("") { "%02x".format(it) }.take(16))
        } else if (body.has("icon")) pictures -= target.getString("id")
    }

    private fun source(id: String, kind: String, name: String, level: String, token: String?, minutesAgo: Long) {
        sources += JSONObject().put("id", id).put("kind", kind).put("name", name).put("level", level).put("forwardTelegram", false).put("nightMute", false)
            .put("token", token ?: JSONObject.NULL).put("lastAt", now.minusSeconds(minutesAgo * 60).toString())
            .put("pictures", true).put("icon", "").put("hue", "").put("autoHue", if (kind == "script") COLOURS[sources.count { it.getString("kind") == "script" }] else "")
    }

    fun add(source: String, title: String, body: String, minutesAgo: Long, unread: Boolean = true, alert: Boolean = false): JSONObject {
        val from = sources.first { it.getString("id") == source }
        val level = from.getString("level")
        val item = JSONObject().put("id", (notices.maxOfOrNull { it.getLong("id") } ?: 0) + 1).put("sourceId", source).put("sourceName", from.getString("name")).put("kind", from.getString("kind"))
            .put("title", title).put("body", body).put("alert", alert).put("unread", unread).put("createdAt", now.minusSeconds(minutesAgo * 60).toString())
            .put("remind", level != "list").put("silent", level == "silent").put("nightMute", from.getBoolean("nightMute"))
        notices += item
        return item
    }

    private fun outside(method: String, service: String, path: String, body: JSONObject, raw: String, query: (String) -> String?): Any =
        when (services.first { it.getString("id") == service }.getString("kind")) {
            "komari" -> komari.answer(method, path, body, query)
            "npm" -> npm.answer(method, path, body, query)
            "renewlet" -> renewlet.answer(method, path, body, query)
            "mailpit" -> pit.answer(method, path, body, query)
            "sites" -> watched.answer(method, path, body)
            "docker" -> containers.answer(method, path, body, query)
            "openlist" -> drive.answer(method, path, body, address, query)
            else -> store.answer(method, path, if (raw.startsWith("[")) JSONArray(raw) else body, query)
        }

    /** 不属于这些接口时返回 null；内容带 error 时表示失败。 */
    fun answer(route: String, body: JSONObject, raw: String, query: (String) -> String?): JSONObject? {
        val (method, path) = route.split(' ')
        val kinds = services.map { it.getString("kind") }.toSet()
        (rules.answer(method, path, body, kinds) ?: assistant.answer(method, path, body))?.let { return it }
        if (!Regex("/api/(hub|notices|notice-sources)(/.*)?").matches(path)) return null
        val part = path.split('/')
        val ok = JSONObject().put("success", true)
        return when {
            route == "GET /api/hub/overview" -> items(services.map(::overview)).put("encryption", encryption).put("alerts", JSONArray(alerts))
                .put("incidents", JSONArray(incidents.filter { it.isNull("ended") }.map { JSONObject().put("id", it.getLong("id")).put("service", it.getString("service")).put("node", it.getString("node")) }))
            path.startsWith("/api/hub/incidents/") -> incidents.firstOrNull { "${it.getLong("id")}" == part[4] } ?: error("没有找到这次离线的记录")
            route == "POST /api/hub/services/login" -> login(body)
            path.startsWith("/api/hub/services/login/") -> if (body.getString("code") == "123456") entered(JSONObject()) else error("验证码不正确")
            path.startsWith("/api/hub/jobs/") -> JSONObject().put("data", npm.jobs.getValue(part[4]))
            "/files/" in path -> ok
            path.endsWith("/saves") || "/saves/" in path -> drive.answerSaves(method, part.getOrNull(6)?.toLong(), body)
            path.endsWith("/actions") -> items(actions)
            "/api/" in path.substringAfter("/services/", "") -> when (val reply = outside(method, part[4], path.substringAfter("/services/").substringAfter("/api/"), body, raw, query)) {
                is String -> error(reply)
                is JSONObject -> if (reply.has("job")) reply else JSONObject().put("data", reply)
                else -> JSONObject().put("data", reply)
            }
            route == "POST /api/hub/services/test" -> if ("bad" in body.getString("baseUrl")) error("连不上这个地址") else JSONObject().put("nodes", 8)
            route == "POST /api/hub/services" -> if ("bad" in body.getString("baseUrl")) error("连不上这个地址") else
                JSONObject().put("id", "k${services.size + 1}").put("kind", "komari").put("name", body.getString("name")).put("baseUrl", body.getString("baseUrl")).put("hasSecret", body.getString("secret").isNotEmpty()).also { services += it }
            path.startsWith("/api/hub/services/") && method == "PATCH" -> services.first { it.getString("id") == part[4] }.put("enabled", body.getBoolean("enabled"))
            path.endsWith("/history") -> history(query("hours")!!.toInt())
            path.endsWith("/trends") -> if (old) error("Not Found") else trends()
            path.startsWith("/api/hub/services/") && method == "PUT" -> services.first { it.getString("id") == part[4] }.put("name", body.getString("name")).put("baseUrl", body.getString("baseUrl"))
                .also { if (body.has("secret") && it.getString("kind") == "komari") it.put("method", if (body.getString("secret").isEmpty()) "guest" else "key").put("account", "") }
            path.startsWith("/api/hub/services/") && method == "DELETE" -> ok.also {
                services.removeIf { it.getString("id") == part[4] }
                sources.removeIf { it.getString("id") == "svc-${part[4]}" }
            }
            route == "GET /api/notices" -> {
                val all = notices.filter {
                    (query("mails") == "true" || it.isNull("mail")) && (query("unread") != "true" || it.getBoolean("unread")) && (query("alert") != "true" || it.getBoolean("alert")) &&
                        (query("after") == null || it.getLong("id") > query("after")!!.toLong()) && (query("sourceId") == null || it.getString("sourceId") == query("sourceId")) &&
                        (query("keyword") == null || query("keyword")!! in it.getString("title") + it.getString("body"))
                }.sortedByDescending { it.getLong("id") }
                items(all.drop(query("offset")!!.toInt()).take(query("limit")!!.toInt())).put("total", all.size).put("unread", notices.count { it.getBoolean("unread") && it.isNull("mail") })
            }
            route == "POST /api/notices/read" -> {
                val hit = notices.filter { it.getBoolean("unread") && (body.isNull("id") || it.getLong("id") == body.getLong("id")) && (body.isNull("sourceId") || it.getString("sourceId") == body.getString("sourceId")) }
                hit.forEach { it.put("unread", false) }
                JSONObject().put("updated", hit.size)
            }
            path.startsWith("/api/notices/") -> ok.also { notices.removeIf { "${it.getLong("id")}" == part[3] } }
            route == "GET /api/notice-sources" -> items(sources)
            route == "POST /api/notice-sources" -> {
                source("new", "script", body.getString("name"), "ring", "3234567890:abcdefghijklmnopqrstuvwxyzABCDEFGHI", 0)
                sources.last().put("lastAt", JSONObject.NULL)
            }
            path.endsWith("/menu") -> press(body)
            "/menu/" in path -> JSONObject().put("page", JSONObject.NULL).also { presses += "page ${path.substringAfterLast('/')}" }
            method == "PATCH" -> sources.first { it.getString("id") == part[3] }.also { target -> restyle(target, body) }
            path.endsWith("/site-icon") -> siteIcons[body.getString("url")]?.let { JSONObject().put("picture", java.util.Base64.getEncoder().encodeToString(it)) } ?: error("这个网站没有能用的图标，可以从相册选一张")
            path.endsWith("/token") -> sources.first { it.getString("id") == part[3] }.put("token", "9999999999:abcdefghijklmnopqrstuvwxyzABCDEFGHI")
            path.endsWith("/test") -> ok.also { add(part[3], "测试通知", "通知会这样显示。", 0) }
            method == "DELETE" -> ok.also { sources.removeIf { it.getString("id") == part[3] } }
            else -> error("Not Found")
        }
    }

    /** 旧版服务器没有走势接口。 */
    var old = false

    /** 每个节点最近一小时的走势；联通中途断过一次，IPv6 一直不通。 */
    private fun trends() = JSONObject().put("nodes", JSONObject().apply {
        nodes.filter { it.getBoolean("online") }.forEachIndexed { order, node ->
            fun speed(name: String, step: Double) = JSONArray(List(30) { (node.optDouble(name) * (0.7 + 0.3 * sin(it / step + order))).toLong() })
            val lines = node.getJSONArray("pings").let { list -> List(list.length()) { list.getJSONObject(it) } }
            put(node.getString("id"), JSONObject().put("netIn", speed("netIn", 2.2)).put("netOut", speed("netOut", 1.6)).put("pings", JSONArray(lines.mapIndexed { at, line ->
                val dead = line.isNull("latest")
                JSONObject().put("id", line.getString("id"))
                    .put("values", JSONArray(List(12) { if (dead) JSONObject.NULL else (line.getDouble("latest") * (1 + 0.12 * sin(it * 1.7 + at + order))).toInt() }))
                    .put("lost", JSONArray(List(12) { if (dead) 1 else if (at == 1 && it == 5) 0.4 else 0 }))
            })))
        }
    })

    /** 有起伏的曲线，中间空出一段表示当时没有数据。 */
    private fun history(hours: Int): JSONObject {
        val end = now.epochSecond
        val start = end - hours * 3600L
        val step = hours * 3600.0 / 120
        val spots = (0 until 120).filter { it !in 70..78 }
        fun at(index: Int) = (start + (index + 0.5) * step).toLong()
        return JSONObject().put("start", start).put("end", end).put("load", JSONArray(spots.map {
            JSONObject().put("t", at(it)).put("cpu", 18 + 12 * sin(it / 9.0) + if (it in 48..56) 32 else 0).put("ram", (4.5 + 0.4 * sin(it / 20.0)) * (1L shl 30))
                .put("disk", 70.0 * (1L shl 30)).put("netIn", (5 + 3 * sin(it / 7.0)) * 1_000_000).put("netOut", (1.6 + sin(it / 5.0)) * 1_000_000)
        })).put("ping", JSONArray(spots.map { JSONObject().put("t", at(it)).put("value", 36 + 6 * sin(it / 4.0)) }))
            .put("pings", JSONArray(LINES.mapIndexed { index, (name, more) ->
                val points = if (more == null) emptyList() else spots.map { JSONObject().put("t", at(it)).put("value", 36 + more + 5 * sin(it / (4.0 + index))) }
                JSONObject().put("id", name).put("name", name).put("latest", if (more == null) JSONObject.NULL else 36 + more).put("average", if (more == null) JSONObject.NULL else 36 + more)
                    .put("loss", if (more == null) 100 else index * 0.4).put("points", JSONArray(points))
            }))
    }

    private fun items(list: List<JSONObject>) = JSONObject().put("items", JSONArray(list))

    private fun error(text: String) = JSONObject().put("error", text).put("status", if (text == "Not Found") 404 else 502)

    companion object {
        /** 服务器依次分给脚本的颜色。 */
        private val COLOURS = listOf("teal", "amber", "purple", "green", "pink", "blue")

        /** 示例里“邮件”的编号。 */
        const val MAIL = "m1"
        const val MAIL_LOST = "管理密码已更换，请重新填写"

        /** 延迟监测，和平均值相差多少；null 表示连不通。 */
        private val LINES = listOf("上海电信" to -8, "上海联通" to 4, "广东移动" to 31, "IPv6" to null)
    }
}
