package com.norhaven.app.data

import java.io.OutputStream
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** 邮件模块的接口，由 Norhaven 服务器转给 [service] 指的那个 ClawEmail。 */
class MailApi(private val api: Api, private val service: String) {

    suspend fun mails(
        limit: Int,
        offset: Int = 0,
        unread: Boolean = false,
        keyword: String = "",
        connectionId: String? = null,
        mailbox: String? = null,
        sync: Boolean = false,
    ): MailPage = call("GET", "mails", mapOf(
            "limit" to "$limit",
            "offset" to "$offset",
            "codes" to "true",
            "unread" to if (unread) "true" else null,
            "keyword" to keyword.trim().ifEmpty { null },
            "connectionId" to connectionId,
            "mailbox" to mailbox,
            "sync" to if (sync) "true" else null,
        )) { body -> MailPage(body.getJSONArray("items").mapObjects { it.toMail() }, body.optInt("total")) }

    /** 读取邮件详情，ClawEmail 会同时把它标记为已读。 */
    suspend fun mail(id: Long): MailDetail = call("GET", "mails/$id") { body ->
        MailDetail(
            mail = body.toMail(),
            text = body.text("text").orEmpty().trim(),
            html = body.text("html")?.ifBlank { null },
            attachments = body.optJSONArray("attachments")?.mapObjects {
                Attachment(
                    partId = it.getString("provider_part_id"),
                    name = it.text("filename")?.ifBlank { null } ?: "附件",
                    type = it.text("content_type") ?: "application/octet-stream",
                    size = if (it.isNull("size")) null else it.getLong("size"),
                )
            }.orEmpty(),
        )
    }

    suspend fun deleteMail(id: Long) {
        call("DELETE", "mails/$id") {}
    }

    suspend fun reply(id: Long, body: String, toAll: Boolean, html: Boolean) {
        call("POST", "reply", body = JSONObject().put("mailId", id).put("body", body).put("toAll", toAll).put("html", html)) {}
    }

    suspend fun mailboxes(): List<Mailbox> = call("GET", "mailboxes") { body ->
        body.getJSONArray("items").mapObjects { it.toMailbox() }.filter { it.status != "deleted" }
    }

    /** 让 ClawEmail 从 Claw 重新读取这个连接的邮箱。 */
    suspend fun syncMailboxes(connectionId: String) {
        call("GET", "mailboxes", mapOf("sync" to "true", "connectionId" to connectionId)) {}
    }

    suspend fun createMailbox(connectionId: String, suffix: String): Mailbox =
        call("POST", "mailboxes", body = JSONObject().put("connectionId", connectionId).put("suffix", suffix)) { it.toMailbox() }

    suspend fun deleteMailbox(id: String) {
        call("DELETE", "mailboxes/${segment(id)}") {}
    }

    suspend fun saveRules(id: String, level: Int, receiveAll: Boolean, sendAll: Boolean) {
        val body = JSONObject().put("commLevel", level)
        if (level == 2) body.put("extReceiveType", if (receiveAll) 1 else 0).put("extSendType", if (sendAll) 1 else 0)
        call("POST", "mailboxes/${segment(id)}/comm-settings", body = body) {}
    }

    /** 各邮箱的邮件数和最近主题，一次最多 100 个。 */
    suspend fun mailboxSummaries(connectionId: String, emails: List<String>): List<MailboxSummary> =
        call("GET", "mails/mailbox-summary", mapOf("connectionId" to connectionId, "mailbox" to emails.joinToString(","))) { body ->
            body.getJSONArray("items").mapObjects { MailboxSummary(it.getString("email"), it.optInt("total"), it.optInt("unread"), it.text("latest_subject")) }
        }

    // ---------- 写信和批量操作 ----------

    suspend fun send(from: String, to: List<String>, cc: List<String>, bcc: List<String>, subject: String, text: String, html: Boolean) {
        val body = JSONObject().put("from", from).put("to", JSONArray(to)).put("html", html)
        if (cc.isNotEmpty()) body.put("cc", JSONArray(cc))
        if (bcc.isNotEmpty()) body.put("bcc", JSONArray(bcc))
        if (subject.isNotBlank()) body.put("subject", subject.trim())
        if (text.isNotEmpty()) body.put("body", text)
        call("POST", "send", body = body) {}
    }

    /** 返回标记的封数。 */
    suspend fun markRead(keyword: String, connectionId: String?, mailbox: String?): Int =
        call("POST", "mails/mark-read", range(keyword, connectionId, mailbox)) { it.optInt("updated") }

    /** 从邮箱服务器上删除范围内的全部邮件，返回成功和失败的封数。 */
    suspend fun clear(keyword: String, connectionId: String?, mailbox: String?): Pair<Int, Int> =
        call("DELETE", "mails", range(keyword, connectionId, mailbox)) { it.optInt("deleted") to it.optInt("failed") }

    private fun range(keyword: String, connectionId: String?, mailbox: String?) =
        mapOf("keyword" to keyword.trim().ifEmpty { null }, "connectionId" to connectionId, "mailbox" to mailbox)

    /** 最近 [days] 天每天收到几封，最后一天是今天。 */
    suspend fun daily(days: Int): List<DayCount> {
        val offset = ZoneId.systemDefault().rules.getOffset(Instant.now()).totalSeconds / 60
        return call("GET", "mails/daily", mapOf("days" to "$days", "utcOffset" to "$offset")) { body ->
            body.getJSONArray("items").mapObjects { DayCount(LocalDate.parse(it.getString("date")), it.optInt("count")) }
        }
    }

    suspend fun stats(): MailStats {
        val days = daily(14)
        val duck = duckAddresses(null, "", 1, 0).total
        return call("GET", "mails/stats") { MailStats(it.optInt("total"), it.optInt("unread"), duck, days) }
    }

    // ---------- Claw 连接 ----------

    suspend fun connections(): List<Connection> = call("GET", "connections") { body ->
        body.getJSONArray("items").mapObjects { it.toConnection() }.filter { it.id.isNotEmpty() }
    }

    suspend fun listeners(): List<Listener> = call("GET", "listeners") { body ->
        body.getJSONArray("items").mapObjects { Listener(it.text("connectionId"), it.getString("email"), it.text("status").orEmpty(), it.text("error")?.ifBlank { null }) }
    }

    suspend fun sendLoginCode(email: String) {
        call("POST", "connections/send-code", body = JSONObject().put("email", email)) {}
    }

    /** 绑定成功返回同步到的邮箱数。 */
    suspend fun bind(email: String, code: String): Int =
        call("POST", "connections/verify-code", body = JSONObject().put("email", email).put("code", code)) { it.optInt("syncedMailboxes") }

    suspend fun refreshConnection(id: String): Int = call("POST", "connections/${segment(id)}/refresh") { it.optInt("syncedMailboxes") }

    suspend fun disconnect(id: String) {
        call("POST", "connections/${segment(id)}/logout") {}
    }

    suspend fun deleteConnection(id: String) {
        call("POST", "connections/${segment(id)}/delete") {}
    }

    // ---------- 收信设置 ----------

    suspend fun syncSettings(): SyncSettings = call("GET", "listener-settings", parse = ::syncSettings)

    suspend fun save(value: SyncSettings): SyncSettings = call(
        "PUT", "listener-settings",
        body = JSONObject().put("inboxSyncInterval", value.interval).put("logMode", value.log).put("reconnectMode", value.reconnect), parse = ::syncSettings,
    )

    private fun syncSettings(body: JSONObject) = SyncSettings(body.getString("inboxSyncInterval"), body.getString("logMode"), body.getString("reconnectMode"))

    suspend fun network(): NetworkSettings = call("GET", "system/network-settings") { it.toNetwork() }

    suspend fun save(value: NetworkSettings): NetworkSettings = call("PUT", "system/network-settings", body = value.toBody()) { it.toNetwork() }

    suspend fun telegram(): TelegramSettings = call("GET", "telegram/settings") { it.toTelegram() }

    /** [token] 为空时保留原来的 Token。 */
    suspend fun saveTelegram(value: TelegramSettings, token: String): TelegramSettings = call("PUT", "telegram/settings", body = value.toBody(token)) { it.toTelegram() }

    suspend fun setTelegramCommands(on: Boolean) {
        if (on) call("POST", "telegram/commands/install") {} else call("DELETE", "telegram/commands") {}
    }

    suspend fun sendTelegram(text: String) {
        call("POST", "telegram/send", body = JSONObject().put("text", text)) {}
    }

    // ---------- Duck ----------

    suspend fun duckAccounts(): List<DuckAccount> = call("GET", "duck/accounts") { body ->
        body.getJSONArray("items").mapObjects {
            val mask = it.text("token_prefix")?.let { head -> "$head···${it.text("token_suffix") ?: "****"}" }
            DuckAccount(it.getString("id"), it.getString("label"), it.text("status") != "disabled", mask, it.text("last_error")?.ifBlank { null })
        }
    }

    suspend fun addDuckAccount(label: String, token: String) {
        call("POST", "duck/accounts", body = JSONObject().put("label", label.trim()).put("token", token.trim())) {}
    }

    suspend fun updateDuckToken(id: String, token: String) {
        call("PATCH", "duck/accounts/${segment(id)}", body = JSONObject().put("token", token.trim())) {}
    }

    suspend fun deleteDuckAccount(id: String) {
        call("DELETE", "duck/accounts/${segment(id)}") {}
    }

    suspend fun duckPassword(id: Long): String = call("GET", "duck/addresses/$id/openai-password") { it.getString("password") }

    /** 保存目标邮箱、备注和 OpenAI 密码，留空表示清除。 */
    suspend fun saveDuckAddress(id: Long, forwardTo: String?, note: String, password: String): DuckAddress {
        val body = JSONObject().put("forwardingMailboxEmail", forwardTo ?: JSONObject.NULL).put("note", note.trim().ifEmpty { null } ?: JSONObject.NULL)
        call("PATCH", "duck/addresses/$id", body = body) {}
        return call("PATCH", "duck/addresses/$id/openai-password", body = JSONObject().put("password", password.ifEmpty { null } ?: JSONObject.NULL)) { it.toDuckAddress() }
    }

    suspend fun deleteDuckAddress(id: Long) {
        call("DELETE", "duck/addresses/$id") {}
    }

    suspend fun duckAddresses(accountId: String?, keyword: String, limit: Int, offset: Int): DuckPage =
        call("GET", "duck/addresses", mapOf(
            "accountId" to accountId,
            "keyword" to keyword.trim().ifEmpty { null },
            "limit" to "$limit",
            "offset" to "$offset",
        )) { body -> DuckPage(body.getJSONArray("items").mapObjects { it.toDuckAddress() }, body.optInt("total")) }

    suspend fun createDuckAddress(accountId: String, forwardTo: String?, note: String): DuckAddress {
        val body = JSONObject().put("note", note.trim())
        if (forwardTo != null) body.put("forwardingMailboxEmail", forwardTo)
        return call("POST", "duck/accounts/${segment(accountId)}/addresses", body = body) { it.toDuckAddress() }
    }

    suspend fun download(mailId: Long, partId: String, target: OutputStream) = api.downloadFile(service, "$mailId", partId, target)

    private suspend fun <T> call(method: String, path: String, query: Map<String, String?> = emptyMap(), body: JSONObject? = null, parse: (JSONObject) -> T): T = try {
        parse(api.outside(service, method, path, body, query) as? JSONObject ?: JSONObject())
    } catch (_: JSONException) {
        throw ApiException(0, "返回的内容无法识别，请更新 App 或 ClawEmail")
    }
}

private fun JSONObject.toMailbox() = Mailbox(
    email = getString("email"),
    connectionId = text("connection_id"),
    name = text("display_name"),
    id = text("id").orEmpty(),
    status = text("status")?.ifBlank { null } ?: "active",
    level = if (isNull("comm_level")) null else optInt("comm_level"),
    receiveAll = if (isNull("ext_receive_type")) null else optInt("ext_receive_type") == 1,
    sendAll = if (isNull("ext_send_type")) null else optInt("ext_send_type") == 1,
)

private fun JSONObject.toConnection() = Connection(
    id = text("id").orEmpty(),
    name = listOf("label", "userEmail", "workspaceName").firstNotNullOfOrNull { text(it)?.ifBlank { null } } ?: "未命名连接",
    workspace = (text("workspaceName") ?: text("workspaceId"))?.ifBlank { null },
    account = text("userEmail")?.ifBlank { null },
    rootPrefix = text("rootPrefix")?.ifBlank { null },
    domain = text("domain")?.ifBlank { null },
    rootMailboxId = text("parentMailboxId"),
    apiKey = text("apiKeyPrefix")?.let { "$it···${text("apiKeySuffix").orEmpty()}" },
    online = optBoolean("connected"),
    disconnected = text("status") == "disconnected",
    manageable = optBoolean("hasDashboardCookie"),
)

private fun JSONObject.toDuckAddress() = DuckAddress(
    id = getLong("id"),
    address = getString("address"),
    forwardTo = text("forwarding_mailbox_email")?.ifBlank { null },
    note = text("note")?.ifBlank { null },
    at = parseTime(text("created_at"), ZoneOffset.UTC),
    hasPassword = optBoolean("has_openai_password"),
)
