package com.norhaven.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.norhaven.app.data.AssistantHome
import com.norhaven.app.data.AssistantRef
import com.norhaven.app.data.AssistantReply
import com.norhaven.app.data.AssistantTurn
import com.norhaven.app.data.ModelForm
import com.norhaven.app.data.Rule
import com.norhaven.app.data.RulePart
import com.norhaven.app.data.SentRecord
import com.norhaven.app.data.ask
import com.norhaven.app.data.assistant
import com.norhaven.app.data.changeAssistant
import com.norhaven.app.data.clearSent
import com.norhaven.app.data.dropModel
import com.norhaven.app.data.parsing
import com.norhaven.app.data.readTurns
import com.norhaven.app.data.saveTurns
import com.norhaven.app.data.sentRecord
import com.norhaven.app.data.sentRecords
import com.norhaven.app.data.spaced
import com.norhaven.app.data.summarizeMail
import com.norhaven.app.data.useModel
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** AI 助手：设置和密钥在服务器上，对话只存在这台手机里。它只回答，不能执行任何操作。 */
class AssistantModel(private val app: AppModel, private val scope: CoroutineScope) {
    var home by mutableStateOf<AssistantHome?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    /** 这次对话，旧的在前。 */
    var turns by mutableStateOf(readTurns(app.store.chat))
        private set
    val asking get() = turns.lastOrNull()?.let { it.reply == null && it.error == null } == true

    /** 正在看的一次发送。 */
    var openRecord by mutableStateOf<Long?>(null)

    /** 各封邮件的总结，按邮件编号；离开 App 后不留。 */
    var summaries by mutableStateOf<Map<Long, AssistantReply>>(emptyMap())
        private set
    private var job: Job? = null

    /** 打开着，可以问。 */
    val on get() = home?.on == true

    /** 勾选了邮件正文，可以总结。 */
    val readsMail get() = on && AssistantHome.MAILS in home?.sees.orEmpty()

    fun clear() {
        job?.cancel()
        home = null
        error = null
        openRecord = null
        summaries = emptyMap()
        turns = emptyList()
        app.store.chat = null
    }

    suspend fun load() {
        val api = app.api() ?: return
        try {
            home = parsing { api.assistant() }
            error = null
        } catch (failure: IOException) {
            error = app.failure(failure)
        }
    }

    suspend fun turn(on: Boolean): String? = app.action { home = it.changeAssistant(on = on) }

    /** 勾选或取消一项能看到的内容。 */
    suspend fun see(what: String, on: Boolean): String? = app.action { api ->
        val now = home?.sees.orEmpty()
        home = api.changeAssistant(sees = if (on) now + what else now - what)
    }

    suspend fun limit(count: Int): String? = app.action { home = it.changeAssistant(limit = count) }

    /** 换用选好的模型；第一次选好后就打开，不用再回去开。 */
    suspend fun use(form: ModelForm): String? = app.action { api ->
        val first = home?.model.isNullOrEmpty()
        home = api.useModel(form).let { if (first) api.changeAssistant(on = true) else it }
        app.show(if (first) "已打开 AI 助手" else "已保存")
    }

    suspend fun disconnect(): String? = app.action {
        home = it.dropModel()
        app.show("已断开")
    }

    /** 问一句；答不出来的留在对话里，可以重试。 */
    fun ask(question: String) {
        val text = question.trim()
        if (text.isEmpty() || asking) return
        val api = app.api() ?: return
        val before = turns.filter { it.reply != null }
        turns = before + AssistantTurn(text)
        job = scope.launch {
            val done = try {
                AssistantTurn(text, parsing { api.ask(text, before.takeLast(SENT_TURNS)) })
            } catch (failure: IOException) {
                AssistantTurn(text, error = app.failure(failure))
            }
            turns = (before + done).takeLast(KEPT_TURNS)
            app.store.chat = saveTurns(turns)
        }
    }

    fun retry() {
        turns.lastOrNull()?.takeIf { it.error != null }?.let { ask(it.question) }
    }

    fun forget() {
        job?.cancel()
        turns = emptyList()
        app.store.chat = null
    }

    suspend fun summarize(mail: Long, subject: String, text: String): String? = app.action { api -> summaries = summaries + (mail to api.summarizeMail(subject, text)) }

    suspend fun records(): List<SentRecord> = app.api()?.sentRecords().orEmpty()

    suspend fun record(id: Long): SentRecord? = app.api()?.sentRecord(id)

    suspend fun clearRecords(): String? = app.action { api ->
        api.clearSent()
        home = api.assistant()
        app.show("已清空")
    }

    /** 打开回答里提到的一项；只是打开，要改什么仍在那里确认。 */
    fun open(ref: AssistantRef) {
        val service = app.hub.services.orEmpty().firstOrNull { it.id == ref.service && it.enabled } ?: return app.show("这个模块已停用或移除")
        if (ref.type == NODE) {
            val node = app.hub.nodes.firstOrNull { it.serviceId == ref.service && it.id == ref.id } ?: return app.show(spaced("没有找到", ref.name))
            app.closeLayers()
            app.hub.openNode = node
            return
        }
        app.closeLayers()
        app.enter(service, when (ref.type) {
            RENEW -> "item/${ref.id}"
            "site" -> "sites/${ref.id}"
            "container" -> "hosts/" + ref.id.replaceFirst("/", "/containers/")
            else -> ref.id
        })
    }

    /** 填好一条到期前提醒的规则，由用户自己保存。 */
    fun remind(ref: AssistantRef) = app.rules.edit(
        Rule(name = "${ref.name} 到期前提醒", `when` = RulePart(RulePart.RENEW, ref.service, ref.id, ref.name), then = listOf(RulePart(RulePart.NOTIFY))),
    )

    companion object {
        const val NODE = "node"
        const val RENEW = "renew"
        private const val SENT_TURNS = 6
        private const val KEPT_TURNS = 30
    }
}
