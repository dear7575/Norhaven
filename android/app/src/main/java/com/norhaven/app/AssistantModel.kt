package com.norhaven.app

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.norhaven.app.data.AiAction
import com.norhaven.app.data.ApiException
import com.norhaven.app.data.Asked
import com.norhaven.app.data.AssistantHome
import com.norhaven.app.data.AssistantRef
import com.norhaven.app.data.AssistantReply
import com.norhaven.app.data.AssistantTurn
import com.norhaven.app.data.ChatFile
import com.norhaven.app.data.ChatMode
import com.norhaven.app.data.ChatPlan
import com.norhaven.app.data.Did
import com.norhaven.app.data.DriveItem
import com.norhaven.app.data.HubService
import com.norhaven.app.data.ModelForm
import com.norhaven.app.data.PlanStep
import com.norhaven.app.data.Rule
import com.norhaven.app.data.RulePart
import com.norhaven.app.data.SentRecord
import com.norhaven.app.data.Talk
import com.norhaven.app.data.TalkHead
import com.norhaven.app.data.Talks
import com.norhaven.app.data.Usage
import com.norhaven.app.data.addChatFile
import com.norhaven.app.data.addDriveFile
import com.norhaven.app.data.aiActions
import com.norhaven.app.data.ask
import com.norhaven.app.data.assistant
import com.norhaven.app.data.assistantModels
import com.norhaven.app.data.carryOut
import com.norhaven.app.data.changeAssistant
import com.norhaven.app.data.clearSent
import com.norhaven.app.data.compact
import com.norhaven.app.data.dropModel
import com.norhaven.app.data.parsing
import com.norhaven.app.data.sentRecord
import com.norhaven.app.data.sentRecords
import com.norhaven.app.data.spaced
import com.norhaven.app.data.stopRun
import com.norhaven.app.data.summarizeMail
import com.norhaven.app.data.testModel
import com.norhaven.app.data.text
import com.norhaven.app.data.toPlan
import com.norhaven.app.data.toReply
import com.norhaven.app.data.tokenText
import com.norhaven.app.data.usage
import com.norhaven.app.data.useModel
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** AI 助手：设置和密钥在服务器上，对话只存在这台手机里。要改什么都先列成单子，用户确认了服务器才执行。 */
class AssistantModel(private val app: AppModel, private val scope: CoroutineScope) {
    var home by mutableStateOf<AssistantHome?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    /** 打开着，可以问。 */
    val on get() = home?.on == true

    /** 正在看的一次发送。 */
    var openRecord by mutableStateOf<Long?>(null)

    /** 正在修改哪个模式的提示词。 */
    var prompting by mutableStateOf(ChatMode.CHAT)

    /** 各封邮件的总结，按邮件编号；离开 App 后不留。 */
    var summaries by mutableStateOf<Map<Long, String>>(emptyMap())
        private set

    /** 接口给出的模型列表，读过一次就留着。 */
    var models by mutableStateOf<List<String>?>(null)
        private set

    // ---------- 对话 ----------

    private val talks = Talks(app.getApplication(), app.store)

    var mode by mutableStateOf(ChatMode.CHAT)
        private set

    /** 打开过的对话；离开后还在回答的，接着收。 */
    private var opened by mutableStateOf<Map<String, Talk>>(emptyMap())

    /** 两个模式各自停在哪个对话。 */
    private var places by mutableStateOf(ChatMode.entries.associateWith { blank(it) })
    val talk: Talk get() = opened[places.getValue(mode).id] ?: places.getValue(mode)

    /** 全部对话，新的在前；没有读完时为空。 */
    var heads by mutableStateOf<List<TalkHead>?>(null)
        private set
    private val removed = Removed<String, TalkHead>()
    val shownHeads get() = heads.orEmpty().filter { it.id !in removed }

    /** 各个对话现在在做什么，例如“正在查看 Komari”。 */
    var doing by mutableStateOf<Map<String, String>>(emptyMap())
        private set

    /** 今天用到上限了，等用户决定要不要继续。 */
    var limited by mutableStateOf<Asked.Limited?>(null)
    private var overDay: LocalDate? = null
    private val jobs = HashMap<String, Job>()

    // ---------- 输入框 ----------

    var words by mutableStateOf("")
    var drafts by mutableStateOf<List<ChatDraft>>(emptyList())
        private set

    /** 正在修改第几个问题，发出去后它后面的都去掉。 */
    var editing by mutableStateOf<Int?>(null)
        private set
    private var lastDraft = 0

    fun clear() {
        jobs.values.toList().forEach { it.cancel() }
        jobs.clear()
        home = null
        error = null
        openRecord = null
        models = null
        summaries = emptyMap()
        opened = emptyMap()
        doing = emptyMap()
        heads = null
        limited = null
        overDay = null
        removed.clear()
        mode = ChatMode.CHAT
        places = ChatMode.entries.associateWith { blank(it) }
        resetInput()
        scope.launch { talks.clear() }
    }

    suspend fun load() {
        val api = app.api() ?: return
        try {
            keep(parsing { api.assistant() })
            error = null
        } catch (failure: IOException) {
            error = app.failure(failure)
        }
        if (heads == null) heads = talks.heads()
        // 在后台时断开的，回来接着收。
        opened.values.forEach { resume(it.id) }
    }

    private fun keep(next: AssistantHome) {
        if (next.url != home?.url || next.style != home?.style) models = null
        home = next
        app.store.assistant = next.on
        if (!next.manage) mode = ChatMode.CHAT
    }

    // ---------- 打开和切换 ----------

    private fun blank(mode: ChatMode) = Talk(UUID.randomUUID().toString(), mode)

    /** 从别处打开 AI 助手：总是先到聊天，隔得久了就开新对话，不带着旧内容。 */
    fun enter() {
        mode = ChatMode.CHAT
        val now = talk
        if (now.turns.isNotEmpty() && !now.busy && Duration.between(now.at, Instant.now()) > STALE) renew()
        app.openSettings(SettingsPage.CHAT)
    }

    fun switch(to: ChatMode) {
        if (to == mode) return
        mode = to
        stopEditing()
    }

    /** 开新对话；这个模式选的模型不带过去。 */
    fun renew() {
        places = places + (mode to blank(mode))
        stopEditing()
        forget()
    }

    suspend fun openTalk(head: TalkHead) {
        val found = opened[head.id] ?: talks.read(head.id) ?: return app.show("这个对话打不开了")
        opened = opened + (head.id to found)
        mode = head.mode
        places = places + (mode to found)
        stopEditing()
        forget()
        resume(head.id)
    }

    /** 不再看、也没有在回答的，不用一直留在内存里。 */
    private fun forget() {
        val used = places.values.map { it.id }.toSet()
        opened = opened.filter { (id, talk) -> id in used || talk.busy }
    }

    fun remove(head: TalkHead) = app.later("已删除“${head.title}”", removed, head.id, head) {
        jobs.remove(head.id)?.cancel()
        places.forEach { (mode, talk) -> if (talk.id == head.id) places = places + (mode to blank(mode)) }
        opened = opened - head.id
        heads = heads.orEmpty().filterNot { it.id == head.id }
        talks.remove(head.id, heads.orEmpty())
        removed.settle(head.id)
    }

    /** 两个模式的对话全部删掉。 */
    suspend fun forgetAll() {
        app.finishUndo()
        jobs.values.toList().forEach { it.cancel() }
        jobs.clear()
        opened = emptyMap()
        doing = emptyMap()
        heads = emptyList()
        places = ChatMode.entries.associateWith { blank(it) }
        resetInput()
        talks.clear()
    }

    suspend fun search(word: String): Set<String> = talks.find(word, shownHeads)

    private fun change(id: String, save: Boolean = false, block: (Talk) -> Talk) {
        val old = opened[id] ?: places.values.firstOrNull { it.id == id } ?: return
        val next = block(old)
        opened = opened + (id to next)
        if (save && next.turns.isNotEmpty()) scope.launch { store(next) }
    }

    private suspend fun store(talk: Talk) {
        val list = (listOf(talk.head) + (heads ?: talks.heads()).filterNot { it.id == talk.id }).sortedByDescending { it.at }
        heads = list
        talks.save(talk, list)
    }

    private fun changeTurn(id: String, at: Int, save: Boolean = false, block: (AssistantTurn) -> AssistantTurn) =
        change(id, save) { talk -> if (at !in talk.turns.indices) talk else talk.copy(turns = talk.turns.toMutableList().also { it[at] = block(it[at]) }) }

    // ---------- 提问 ----------

    val ready get() = !talk.busy && drafts.none { it.file == null } && (words.isNotBlank() || drafts.isNotEmpty())

    /** 把输入框里的发出去。 */
    fun send() {
        if (!ready) return
        val question = words.trim()
        val files = drafts.mapNotNull { it.file }
        val at = editing
        resetInput()
        val now = talk
        ask(now.id, question, files, if (at == null) now.turns else now.turns.take(at))
    }

    /** 直接问一句，不动输入框。 */
    fun say(question: String) {
        if (!talk.busy) ask(talk.id, question, emptyList(), talk.turns)
    }

    /** 最后一个问题再问一次。 */
    fun again() {
        val now = talk
        val last = now.turns.lastOrNull() ?: return
        if (now.busy) return
        // 只是没收到，不用重新问。
        if (last.run != null) {
            changeTurn(now.id, now.turns.lastIndex) { it.copy(error = null) }
            return resume(now.id)
        }
        ask(now.id, last.question, last.files, now.turns.dropLast(1))
    }

    private fun ask(id: String, question: String, files: List<ChatFile>, earlier: List<AssistantTurn>) {
        val api = app.api() ?: return
        // 没答出来的不留着。
        val before = earlier.filter { it.reply != null }
        val turn = AssistantTurn(question, files = files)
        change(id, save = true) { talk ->
            val kept = if (before.size < talk.folded) talk.copy(summary = "", folded = 0) else talk
            kept.copy(title = talk.title.takeIf { before.isNotEmpty() } ?: Talks.titleOf(question.ifEmpty { files.joinToString("、") { it.name } }), at = Instant.now(), turns = before + turn)
        }
        val at = before.size
        val talk = opened.getValue(id)
        jobs[id]?.cancel()
        jobs[id] = scope.launch {
            try {
                when (val asked = parsing { api.ask(talk, turn, before.drop(talk.folded), talk.model, overDay == LocalDate.now()) }) {
                    is Asked.Limited -> {
                        limited = asked
                        changeTurn(id, at, save = true) { it.copy(error = "今天用了 ${tokenText(asked.used.toLong())} token，到你设的上限了") }
                    }
                    is Asked.Started -> {
                        changeTurn(id, at, save = true) { it.copy(run = asked.run) }
                        listen(id, at, asked.run)
                    }
                }
            } catch (failure: IOException) {
                lost(id, at, failure)
            }
        }
    }

    /** 到上限了仍要继续，今天不再问。 */
    fun goOver() {
        limited = null
        overDay = LocalDate.now()
        again()
    }

    /** 接着收没收完的；App 退出过也能接上，只要服务器还留着。 */
    private fun resume(id: String) {
        if (jobs[id]?.isActive == true) return
        val talk = opened[id] ?: return
        val at = talk.turns.indexOfLast { it.run != null }
        if (at < 0) {
            // 还没发出去 App 就退出了。
            if (talk.busy) changeTurn(id, talk.turns.lastIndex, save = true) { it.copy(error = "没有发出去") }
            return
        }
        val turn = talk.turns[at]
        val run = turn.run ?: return
        val executing = turn.reply?.plan?.state == PlanStep.RUNNING
        // 从头再收一遍，先去掉收到一半的。
        changeTurn(id, at) { it.copy(error = null, reply = if (executing) it.reply else null) }
        jobs[id] = scope.launch {
            try {
                if (executing) watch(id, at, run) else listen(id, at, run)
            } catch (failure: IOException) {
                lost(id, at, failure)
            }
        }
    }

    /** 收一次回答，边收边显示。 */
    private suspend fun listen(id: String, at: Int, run: String) {
        val api = app.api() ?: return
        fun reply(block: (AssistantReply) -> AssistantReply) = changeTurn(id, at) { it.copy(reply = block(it.reply ?: AssistantReply(""))) }
        api.follow(run) { step ->
            when (step.text("type")) {
                "text" -> {
                    doing = doing - id
                    reply { it.copy(answer = it.answer + step.optString("text")) }
                }
                "tool" -> doing = doing + (id to step.optString("text"))
                "did" -> reply { it.copy(did = it.did + Did(step.optString("title"), step.optString("target"))) }
                "plan" -> reply { it.copy(plan = parsing { step.getJSONObject("plan").toPlan() }) }
                "summary" -> change(id) { it.copy(summary = step.optString("text"), folded = it.folded + step.optInt("turns")) }
                "done" -> {
                    val done = parsing { step.toReply() }
                    changeTurn(id, at, save = true) { it.copy(run = null, reply = done.copy(did = it.reply?.did.orEmpty(), plan = it.reply?.plan)) }
                }
                "error" -> changeTurn(id, at, save = true) { it.copy(run = null, reply = null, error = step.optString("text")) }
            }
        }
        doing = doing - id
    }

    private fun lost(id: String, at: Int, failure: IOException) {
        doing = doing - id
        // 服务器说没有了就不能再接，其余的回头还能接着收。
        val gone = failure is ApiException && failure.code in 400..499
        changeTurn(id, at, save = true) { turn ->
            val plan = turn.reply?.plan?.takeIf { it.state == PlanStep.RUNNING }
            if (plan != null) turn.copy(run = null, reply = turn.reply.copy(plan = plan.copy(state = PlanStep.FAILED, result = "没有收到结果，做没做完请到模块里看"))) else turn.copy(run = turn.run.takeIf { !gone }, error = app.failure(failure))
        }
    }

    /** 停下来；已经写出来的留着。 */
    fun stop() {
        val now = talk
        val run = now.turns.lastOrNull { it.run != null }?.run
        if (run == null) {
            jobs[now.id]?.cancel()
            if (now.busy) changeTurn(now.id, now.turns.lastIndex, save = true) { it.copy(error = "已停下") }
            return
        }
        val api = app.api() ?: return
        scope.launch {
            try {
                api.stopRun(run)
            } catch (failure: IOException) {
                app.show(app.failure(failure))
            }
        }
    }

    // ---------- 确认后执行 ----------

    /** 执行选中的 [steps]，没有选的就不做。 */
    fun confirm(at: Int, steps: List<String>) {
        val api = app.api() ?: return
        val now = talk
        val plan = now.turns.getOrNull(at)?.reply?.plan ?: return
        if (now.busy || plan.state != PlanStep.WAITING || steps.isEmpty()) return
        changePlan(now.id, at) { it.copy(state = PlanStep.RUNNING, steps = it.steps.map { step -> if (step.id in steps) step else step.copy(state = PlanStep.SKIPPED) }) }
        jobs[now.id] = scope.launch {
            try {
                val run = parsing { api.carryOut(plan.id, steps) }
                changeTurn(now.id, at, save = true) { it.copy(run = run) }
                watch(now.id, at, run)
            } catch (failure: ApiException) {
                changePlan(now.id, at, save = true) { it.copy(state = PlanStep.FAILED, result = app.failure(failure)) }
                changeTurn(now.id, at, save = true) { it.copy(run = null) }
            } catch (failure: IOException) {
                lost(now.id, at, failure)
            }
        }
    }

    fun decline(at: Int) = changePlan(talk.id, at, save = true) { plan -> plan.copy(state = PlanStep.SKIPPED, steps = plan.steps.map { it.copy(state = PlanStep.SKIPPED) }) }

    private fun changePlan(id: String, at: Int, save: Boolean = false, block: (ChatPlan) -> ChatPlan) = changeTurn(id, at, save) { turn -> turn.copy(reply = turn.reply?.copy(plan = turn.reply.plan?.let(block))) }

    /** 看着一件一件做完。 */
    private suspend fun watch(id: String, at: Int, run: String) {
        val api = app.api() ?: return
        api.follow(run) { step ->
            when (step.text("type")) {
                "step" -> changePlan(id, at) { plan -> plan.copy(steps = plan.steps.map { if (it.id == step.optString("id")) it.copy(state = step.optString("state"), note = step.optString("note")) else it }) }
                "done", "error" -> {
                    changePlan(id, at) { it.copy(state = if (step.optBoolean("ok")) PlanStep.DONE else PlanStep.FAILED, result = step.optString("text")) }
                    changeTurn(id, at, save = true) { it.copy(run = null) }
                }
            }
        }
        app.hub.reload()
    }

    // ---------- 省 token ----------

    /** 这次对话每问一句大约要带多少，超过了设的数才有。 */
    val heavy: Int?
        get() {
            val now = talk
            val limit = home ?: return null
            if (now.busy || now.turns.size - now.folded < 2) return null
            return now.carried(limit.turns).takeIf { it >= limit.remind }
        }

    var compacting by mutableStateOf(false)
        private set

    /** 把前面的压缩成摘要，之后只带摘要。 */
    fun compact() {
        val api = app.api() ?: return
        val now = talk
        if (compacting || now.busy) return
        val turns = now.turns.filter { it.reply != null }
        compacting = true
        scope.launch {
            try {
                val summary = parsing { api.compact(now, turns.drop(now.folded), now.model) }
                change(now.id, save = true) { it.copy(summary = summary, folded = turns.size) }
                app.show("已压缩")
            } catch (failure: IOException) {
                app.show(app.failure(failure))
            }
            compacting = false
        }
    }

    // ---------- 修改问题和添加文件 ----------

    fun edit(at: Int) {
        val turn = talk.turns.getOrNull(at) ?: return
        if (talk.busy) return
        editing = at
        words = turn.question
        drafts = turn.files.map { ChatDraft(++lastDraft, it.name, it.kind, it.thumb, it) }
    }

    fun stopEditing() {
        if (editing != null) resetInput()
    }

    private fun resetInput() {
        words = ""
        drafts = emptyList()
        editing = null
    }

    fun drop(draft: ChatDraft) {
        drafts = drafts - draft
    }

    /** 还能再加几个。 */
    val room get() = (ChatFiles.MOST - drafts.size).coerceAtLeast(0)

    /** 添加手机里的图片和文件；选好就交给服务器，发的时候不用再等。 */
    fun attach(uris: List<Uri>) {
        if (uris.size > room) app.show("一次最多 ${ChatFiles.MOST} 个")
        uris.take(room).forEach { uri ->
            val context = app.getApplication<android.app.Application>()
            val (name, _) = Transfers.describe(context, uri)
            hand(name, if (ChatFiles.isImage(context, uri, name)) "image" else "text") { api, key ->
                val found = ChatFiles.read(context, uri)
                replace(key) { it.copy(thumb = found.thumb) }
                api.addChatFile(found.name, found.content, found.thumb)
            }
        }
    }

    /** 添加网盘里的文件，由服务器直接去取。 */
    fun attach(service: String, item: DriveItem) = if (room == 0) app.show("一次最多 ${ChatFiles.MOST} 个") else hand(item.name, "text") { api, _ -> api.addDriveFile(service, item.path) }

    /** 前面发过的再带上一次。 */
    fun attach(file: ChatFile) {
        if (room == 0) return app.show("一次最多 ${ChatFiles.MOST} 个")
        if (drafts.none { it.file?.id == file.id }) drafts = drafts + ChatDraft(++lastDraft, file.name, file.kind, file.thumb, file)
    }

    private fun hand(name: String, kind: String, action: suspend (com.norhaven.app.data.Api, Int) -> ChatFile) {
        val api = app.api() ?: return
        val key = ++lastDraft
        drafts = drafts + ChatDraft(key, name, kind)
        scope.launch {
            try {
                val file = parsing { action(api, key) }
                replace(key) { it.copy(name = file.name, kind = file.kind, file = file) }
            } catch (failure: IOException) {
                replace(key) { it.copy(error = if (failure is ApiException) app.failure(failure) else "没有传上去") }
            }
        }
    }

    private fun replace(key: Int, block: (ChatDraft) -> ChatDraft) {
        drafts = drafts.map { if (it.key == key) block(it) else it }
    }

    /** 从别的 App 分享过来：开一个新的聊天，填好等用户发。 */
    fun take(shared: Shared) {
        mode = ChatMode.CHAT
        renew()
        resetInput()
        words = shared.text
        attach(shared.files)
        app.openSettings(SettingsPage.CHAT)
    }

    // ---------- 模型 ----------

    val model get() = talk.model.ifEmpty { home?.modelOf(mode).orEmpty() }

    /** 用保存了的接口。 */
    private fun form(model: String = "") = home.let { ModelForm(it?.style ?: AssistantHome.OPENAI, it?.url.orEmpty(), null, model) }

    suspend fun loadModels(): String? = app.action { models = it.assistantModels(form()) }

    /** 只换这次对话的模型。 */
    suspend fun useHere(name: String): String? = fit(mode, name) ?: run {
        change(talk.id, save = true) { it.copy(model = if (name == home?.modelOf(it.mode)) "" else name) }
        null
    }

    /** 换掉一个模式平时用的模型。 */
    suspend fun useAlways(mode: ChatMode, name: String): String? = fit(mode, name) ?: set(if (mode == ChatMode.CHAT) "model" to name else "manageModel" to if (name == home?.model) "" else name)

    /** Norhaven 模式要会用工具的模型，没试过的先试一下；不行时返回原因。 */
    private suspend fun fit(mode: ChatMode, name: String): String? {
        if (mode == ChatMode.CHAT) return null
        val known = home?.tools?.get(name)
        if (known != null) return if (known) null else NO_TOOLS
        var able = false
        return app.action { api ->
            able = api.testModel(form(name)).tools
            keep(api.assistant())
        } ?: if (able) null else NO_TOOLS
    }

    /** Norhaven 模式现在用的模型试过不行。 */
    val unable get() = mode == ChatMode.NORHAVEN && home?.tools?.get(model) == false

    /** 换用填好的接口和模型；第一次选好后就打开，不用再回去开。 */
    suspend fun use(form: ModelForm): String? = app.action { api ->
        val first = home?.model.isNullOrEmpty()
        keep(api.useModel(form).let { if (first) api.changeAssistant("on" to true) else it })
        app.show(if (first) "已打开 AI 助手" else "已保存")
    }

    suspend fun disconnect(): String? = app.action {
        keep(it.dropModel())
        app.show("已断开")
    }

    /** 打开一个模式的提示词。 */
    fun prompt(mode: ChatMode) {
        prompting = mode
        app.openSettings(SettingsPage.PROMPT)
    }

    /** 修改设置里的一项。 */
    suspend fun set(vararg changes: Pair<String, Any>): String? = app.action { keep(it.changeAssistant(*changes)) }

    // ---------- 用量、记录和总结 ----------

    suspend fun usage(days: Int): Usage = app.api()?.usage(days) ?: throw ApiException(0, "请先登录")

    suspend fun summarize(mail: Long, subject: String, text: String): String? = app.action { api -> summaries = summaries + (mail to api.summarizeMail(subject, text)) }

    suspend fun records(): List<SentRecord> = app.api()?.sentRecords().orEmpty()

    suspend fun record(id: Long): SentRecord? = app.api()?.sentRecord(id)

    suspend fun actions(): List<AiAction> = app.api()?.aiActions().orEmpty()

    suspend fun clearRecords(): String? = app.action { api ->
        api.clearSent()
        keep(api.assistant())
        app.show("已清空")
    }

    // ---------- 打开回答里提到的 ----------

    /** 只是打开，要改什么仍在那里确认。 */
    fun open(ref: AssistantRef) {
        if (ref.type == NOTICE) {
            app.closeLayers()
            app.tab = Tab.NOTICES
            app.hub.opened = app.hub.notices.items.firstOrNull { "${it.id}" == ref.id }
            return
        }
        val service = app.hub.services.orEmpty().firstOrNull { it.id == ref.service && it.enabled } ?: return app.show("这个模块已停用或移除")
        if (ref.type == NODE) {
            val node = app.hub.nodes.firstOrNull { it.serviceId == ref.service && it.id == ref.id } ?: return app.show(spaced("没有找到", ref.name))
            app.closeLayers()
            app.hub.openNode = node
            return
        }
        if (ref.type == MAIL) return app.openMail(if (service.isMail) HubService.MAIL else service.kind, service.id, ref.id)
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
        const val NOTICE = "notice"
        const val MAIL = "mail"
        private const val NO_TOOLS = "这个模型不会用工具，只能聊天，请换一个"

        /** 隔了这么久再打开，就开新对话。 */
        private val STALE = Duration.ofMinutes(30)
    }
}
