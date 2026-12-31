package com.norhaven.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import java.time.Instant
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONArray
import org.json.JSONObject

/** 本机设置。登录信息用系统密钥库里的密钥加密，密钥无法导出，也不参与备份。 */
class Store(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("norhaven", Context.MODE_PRIVATE)

    var notify by flag("notify", true)
    var codeOnLockScreen by flag("codeOnLockScreen", true)
    var autoCopy by flag("autoCopy", false)
    var fingerprint by flag("fingerprint", false)

    /** 选用的图标，如 H-dark；1.x 只存了深浅，A 是 2.0 默认的一款。 */
    var icon: String
        get() = prefs.getString("icon", null) ?: if (prefs.getBoolean("lightIcon", true)) "A-light" else "A-dark"
        set(value) = prefs.edit { putString("icon", value) }

    /** 模块的顺序和隐藏了哪些，格式见 ModuleOrder。 */
    var modules: String?
        get() = prefs.getString("modules", null)
        set(value) = prefs.edit { putString("modules", value) }

    /** 在用的邮件模块的编号和名称；打开 App 时服务列表还没读到，靠它先把邮件读出来。 */
    var mail: String?
        get() = prefs.getString("mailService", null)
        set(value) = prefs.edit { putString("mailService", value) }

    /** 总览上卡片的顺序和隐藏了哪些，格式与 [modules] 相同；为 null 时跟随模块。 */
    var board: String?
        get() = prefs.getString("board", null)
        set(value) = prefs.edit { putString("board", value) }

    /** 总览上各张卡片显示几条，例如 mail=3,notices=2。 */
    var boardCounts: String?
        get() = prefs.getString("boardCounts", null)
        set(value) = prefs.edit { putString("boardCounts", value) }

    /** 在“需要处理”里忽略了的事项。 */
    var ignored: Set<String>
        get() = prefs.getStringSet("ignored", null).orEmpty().toSet()
        set(value) = prefs.edit { putStringSet("ignored", value) }

    /** 打开 App 时先显示的模块，为 null 时是总览。 */
    var start: String?
        get() = prefs.getString("start", null)
        set(value) = prefs.edit { putString("start", value) }

    /** 为真时与服务器保持连接（有常驻通知），为假时使用系统推送。 */
    var keepConnected by flag("keepConnected", false)

    /** 模块的顺序、总览的卡片这类设置，放到服务器上一起备份。 */
    fun layout(): JSONObject = JSONObject().put("modules", modules).put("board", board).put("boardCounts", boardCounts).put("ignored", JSONArray(ignored.toList()))
        .put("start", start).put("nodeSeconds", nodeSeconds).put("widgetSkin", widgetSkin).put("mapHome", mapHome)

    /** 用上备份里的设置，没有的不动。 */
    fun applyLayout(value: JSONObject) {
        value.text("modules")?.let { modules = it }
        value.text("board")?.let { board = it }
        value.text("boardCounts")?.let { boardCounts = it }
        value.optJSONArray("ignored")?.let { list -> ignored = List(list.length()) { list.getString(it) }.toSet() }
        value.text("start")?.let { start = it }
        value.optInt("nodeSeconds").takeIf { it > 0 }?.let { nodeSeconds = it }
        value.text("widgetSkin")?.let { widgetSkin = it }
        value.text("mapHome")?.let { mapHome = it }
    }

    /** 还没有调整过模块和总览。 */
    val plainLayout get() = !prefs.contains("modules") && !prefs.contains("board")

    /** 桌面组件上次读到的内容，里面有邮件标题和验证码，加密保存；解不开时当作没有。 */
    var widgets: String?
        get() = prefs.getString("widgets", null)?.let { runCatching { decrypt(it) }.getOrNull() }
        set(value) = prefs.edit { putString("widgets", value?.let(::encrypt)) }

    /** 打开了 AI 助手；分享时用，不用等服务器。 */
    var assistant by flag("assistant", false)

    /** 4.5 时和 AI 助手的对话，挪到 Talks 以后就没有了。 */
    var chat: String?
        get() = prefs.getString("chat", null)?.let { runCatching { decrypt(it) }.getOrNull() }
        set(value) = prefs.edit { putString("chat", value?.let(::encrypt)) }

    /** App 闪退和读取失败的记录，新的在前，格式见 Problems。 */
    var problems: String
        get() = prefs.getString("problems", null).orEmpty()
        // 闪退时马上就要退出，等它写完。
        set(value) = prefs.edit(commit = true) { putString("problems", value) }

    /** 桌面组件不显示邮件、通知、验证码和续费的内容；没有选过时，开了指纹解锁就隐藏。 */
    var widgetPrivate: Boolean
        get() = prefs.getBoolean("widgetPrivate", fingerprint)
        set(value) = prefs.edit { putBoolean("widgetPrivate", value) }

    /** 桌面组件的背景，格式见 Skin。 */
    var widgetSkin: String?
        get() = prefs.getString("widgetSkin", null)
        set(value) = prefs.edit { putString("widgetSkin", value) }

    /** 桌面上一个组件里选了什么，格式见 Pick。 */
    fun widgetPick(id: Int): String? = prefs.getString("widget-$id", null)

    fun pickWidget(id: Int, value: String?) = prefs.edit { putString("widget-$id", value) }

    /** 添加了哪些模块；下拉栏和分享时用，不用等服务器。 */
    var kinds: Set<String>
        get() = prefs.getStringSet("kinds", null).orEmpty()
        set(value) = prefs.edit { putStringSet("kinds", value) }
    val mailService: String get() = mail?.substringBefore('\n').orEmpty()

    /** 这台手机暂停提醒到什么时候，没有暂停时为空；手机时间往回调了也不会一直停着。 */
    fun pausedUntil(now: Instant = Instant.now()): Instant? =
        Instant.ofEpochMilli(prefs.getLong("pausedUntil", 0)).takeIf { it.isAfter(now) && it.isBefore(now.plusSeconds(PAUSE_SECONDS + 60)) }

    fun pause(on: Boolean) = prefs.edit { if (on) putLong("pausedUntil", Instant.now().plusSeconds(PAUSE_SECONDS).toEpochMilli()) else remove("pausedUntil") }

    /** 网盘里文件的排序：recent、name 或 size。 */
    var driveSort: String
        get() = prefs.getString("driveSort", null) ?: "recent"
        set(value) = prefs.edit { putString("driveSort", value) }

    /** 一个网盘里上次打开的文件夹。 */
    fun driveFolder(service: String): String? = prefs.getString("drive-$service", null)

    fun openDrive(service: String, folder: String) = prefs.edit { putString("drive-$service", folder) }

    /** 最近往一个网盘的哪些文件夹里存过，新的在前。 */
    fun drivePlaces(service: String): List<String> = prefs.getString("drive-places-$service", null).orEmpty().split('\n').filter { it.isNotEmpty() }

    fun usePlace(service: String, folder: String) = prefs.edit { putString("drive-places-$service", (listOf(folder) + drivePlaces(service)).distinct().take(3).joinToString("\n")) }

    /** 地图上看的是哪条监测线路，为空时是平均值。 */
    var mapLine: String
        get() = prefs.getString("mapLine", null).orEmpty()
        set(value) = prefs.edit { putString("mapLine", value) }

    /** 地图上“我在哪”，为空时用默认的。 */
    var mapHome: String?
        get() = prefs.getString("mapHome", null)
        set(value) = prefs.edit { putString("mapHome", value) }

    /** 停在节点页面时每隔几秒刷新。 */
    var nodeSeconds: Int
        get() = prefs.getInt("nodeSeconds", 5)
        set(value) = prefs.edit { putInt("nodeSeconds", value) }

    /** 有新版本时，打开 App 提醒。 */
    var updateRemind by flag("updateRemind", true)

    /** 选了“以后再说”的版本，不再提醒。 */
    var skippedUpdate: String?
        get() = prefs.getString("skippedUpdate", null)
        set(value) = prefs.edit { putString("skippedUpdate", value) }

    /** 点按时震动。 */
    var feel by flag("feel", true)

    /** 新验证码显示在状态栏胶囊（岛）上。 */
    var island by flag("island", true)

    /** 系统推送已验证可用。 */
    var pushReady by flag("pushReady", false)

    var pushCheckedAt: Long
        get() = prefs.getLong("pushCheckedAt", 0)
        set(value) = prefs.edit { putLong("pushCheckedAt", value) }

    /** 服务器上登记的设备编号。 */
    var pushId: String?
        get() = prefs.getString("pushId", null)
        set(value) = prefs.edit { putString("pushId", value) }

    fun clearPush() = prefs.edit {
        remove("pushId")
        remove("pushReady")
        remove("pushCheckedAt")
    }

    /** 最近已提醒过的通知，避免推送和查询重复提醒。 */
    var notifiedNotices: List<Long>
        get() = prefs.getString("notifiedNotices", null).orEmpty().split(',').mapNotNull { it.toLongOrNull() }
        set(value) = prefs.edit { putString("notifiedNotices", value.takeLast(100).joinToString(",")) }

    /** 已处理过的最大通知编号，-1 表示还没有记录。 */
    var lastNoticeId: Long
        get() = prefs.getLong("lastNoticeId", -1)
        set(value) = prefs.edit { putLong("lastNoticeId", value) }

    /** 最近收到的推送，新的在前；用来判断提醒丢在哪一步。 */
    val pushLog: List<PushRecord>
        get() = prefs.getString("pushLog", null).orEmpty().lines().mapNotNull { line ->
            val part = line.split('|', limit = 3)
            if (part.size == 3) PushRecord(part[0].toLongOrNull() ?: 0, part[1].toLongOrNull() ?: 0, part[2]) else null
        }

    /** [notice] 为 0 表示不知道是哪条通知。 */
    fun logPush(notice: Long, result: String) = synchronized(Store::class.java) {
        val lines = listOf("${System.currentTimeMillis()}|$notice|$result") + prefs.getString("pushLog", null).orEmpty().lines().filter(String::isNotEmpty)
        prefs.edit { putString("pushLog", lines.take(20).joinToString("\n")) }
    }

    /** system、light 或 dark。 */
    var theme: String
        get() = prefs.getString("theme", null) ?: "system"
        set(value) = prefs.edit { putString("theme", value) }

    /** 读取已保存的登录信息；密钥失效时返回 null，需要重新登录。 */
    fun session(): Session? {
        val url = prefs.getString("address", null) ?: return null
        val token = prefs.getString("token", null) ?: return session("address", "secret")
        return runCatching { Session(url, "", decrypt(token)) }.getOrNull()
    }

    /** 4.0 以前存的是后台密码。 */
    private fun session(server: String, password: String): Session? {
        val url = prefs.getString(server, null) ?: return null
        val secret = prefs.getString(password, null) ?: return null
        return runCatching { Session(url, decrypt(secret)) }.getOrNull()
    }

    /** 换成这台手机自己的 Token，后台密码随即删掉。 */
    fun saveToken(token: String) {
        val secret = encrypt(token)
        prefs.edit {
            putString("token", secret)
            remove("secret")
        }
    }

    /** 3.0 以前登录的是邮件服务器，不能接着用；取出一次后就删掉，用来通知它别再给这台手机推送。 */
    fun takeOldSession(): Session? {
        if (!prefs.contains("server")) return null
        val old = session("server", "password")
        prefs.edit { listOf("server", "password", "mail", "lastMailId", "lastNoticeId", "notified", "notifiedNotices", "pushLog").forEach(::remove) }
        return old
    }

    fun saveSession(session: Session) {
        val secret = encrypt(session.token.ifEmpty { session.password })
        prefs.edit {
            // 换了服务器，记下的邮件模块也不对了。
            if (session.baseUrl != lastServer()) remove("mailService")
            putString("address", session.baseUrl)
            putString(if (session.token.isEmpty()) "secret" else "token", secret)
            remove(if (session.token.isEmpty()) "token" else "secret")
            putLong("lastNoticeId", -1)
            remove("widgets")
            remove("notifiedNotices")
            remove("pushLog")
        }
    }

    /** 上次使用的服务器地址，重新登录时预先填好。 */
    fun lastServer(): String = prefs.getString("address", null).orEmpty()

    fun clearSession() = prefs.edit {
        remove("secret")
        remove("token")
        remove("widgets")
        remove("lastNoticeId")
        remove("kinds")
        remove("chat")
        remove("assistant")
    }

    internal fun encrypt(value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        return Base64.encodeToString(cipher.iv + cipher.doFinal(value.toByteArray()), Base64.NO_WRAP)
    }

    internal fun decrypt(value: String): String {
        val bytes = Base64.decode(value, Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, IV_LENGTH))
        return String(cipher.doFinal(bytes, IV_LENGTH, bytes.size - IV_LENGTH))
    }

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).run {
            init(
                KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
            generateKey()
        }
    }

    private fun flag(name: String, default: Boolean) = object : kotlin.properties.ReadWriteProperty<Any?, Boolean> {
        override fun getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>) = prefs.getBoolean(name, default)
        override fun setValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>, value: Boolean) =
            prefs.edit { putBoolean(name, value) }
    }

    private companion object {
        const val PAUSE_SECONDS = 3600L
        const val KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "norhaven-session"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_LENGTH = 12
    }
}

/** 一条推送的接收结果。 */
data class PushRecord(val at: Long, val notice: Long, val result: String)
