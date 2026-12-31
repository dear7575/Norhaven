package com.norhaven.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.norhaven.app.data.AlertKind
import com.norhaven.app.data.Quiet
import com.norhaven.app.data.Rule
import com.norhaven.app.data.RuleChoices
import com.norhaven.app.data.RuleHome
import com.norhaven.app.data.RulePart
import com.norhaven.app.data.RuleRun
import com.norhaven.app.data.answerRun
import com.norhaven.app.data.deleteRule
import com.norhaven.app.data.lastText
import com.norhaven.app.data.ruleChoices
import com.norhaven.app.data.ruleRun
import com.norhaven.app.data.rules
import com.norhaven.app.data.saveQuiet
import com.norhaven.app.data.saveRule
import com.norhaven.app.data.spaced
import com.norhaven.app.data.turnRule
import java.io.IOException

/** 自动处理：规则、最近的运行，以及正在编辑的一条。判断和执行都在服务器上。 */
class RuleModel(private val app: AppModel) {
    var home by mutableStateOf<RuleHome?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var choices by mutableStateOf<RuleChoices?>(null)
        private set
    var choicesError by mutableStateOf<String?>(null)
        private set

    /** 正在编辑的规则，没有编号的是新建的。 */
    var draft by mutableStateOf(Rule())

    /** 正在看的一次运行。 */
    var openRun by mutableStateOf<String?>(null)

    /** 从通知打开的，不一定在最近的列表里。 */
    private var found by mutableStateOf<RuleRun?>(null)
    val run: RuleRun? get() = openRun?.let { id -> found?.takeIf { it.id == id } ?: home?.runs?.firstOrNull { it.id == id } }

    suspend fun load() {
        val api = app.api() ?: return
        try {
            home = api.rules()
            error = null
            // 列表里的更新，不再用单独读到的。
            if (home?.runs?.any { it.id == found?.id } == true) found = null
        } catch (failure: IOException) {
            error = app.failure(failure)
        }
    }

    suspend fun loadChoices() {
        val api = app.api() ?: return
        try {
            choices = api.ruleChoices()
            choicesError = null
        } catch (failure: IOException) {
            choicesError = app.failure(failure)
        }
    }

    /** 读一次打开的运行；已经清理掉时提示。 */
    suspend fun loadRun() {
        val id = openRun ?: return
        if (run != null) return
        val api = app.api() ?: return
        try {
            found = api.ruleRun(id)
        } catch (failure: IOException) {
            openRun = null
            app.show(app.failure(failure))
        }
    }

    fun edit(rule: Rule) {
        draft = rule
        app.openSettings(SettingsPage.RULE)
    }

    suspend fun save(): String? = app.action { api ->
        api.saveRule(draft)
        home = api.rules()
        app.show("已保存")
    }

    /** 先按改好的显示，失败时改回来。 */
    suspend fun turn(rule: Rule, on: Boolean) {
        val before = home ?: return
        home = before.copy(items = before.items.map { if (it.id == rule.id) it.copy(on = on, note = "") else it })
        app.action { home = it.turnRule(rule.id, on) }?.let {
            home = before
            app.show(it)
        }
    }

    suspend fun delete(rule: Rule): String? = app.action { api ->
        api.deleteRule(rule.id)
        home = api.rules()
        app.show(spaced("已删除", rule.name))
    }

    suspend fun quiet(value: Quiet) {
        val before = home ?: return
        home = before.copy(quiet = value)
        app.action { api -> api.saveQuiet(value).let { home = home?.copy(quiet = it) } }?.let {
            home = before
            app.show(it)
        }
    }

    suspend fun answer(run: RuleRun, answer: String): String? = app.action { api ->
        val after = api.answerRun(run.id, answer)
        // 状态一变，按钮就从页面上消失，它后面的步骤也会中断，所以等全部读完再换。
        val latest = api.rules()
        found = after
        home = latest
    }

    fun clear() {
        home = null
        choices = null
        error = null
        choicesError = null
        draft = Rule()
        openRun = null
        found = null
    }

    companion object {
        /** 条件的标题和说明，例如“香港 01 的本月流量”和“用到 90%”。 */
        fun whenText(part: RulePart): Pair<String, String> {
            val name = part.name.ifEmpty { if (part.open) "请选择" else "" }
            val last = lastText(part.seconds)
            return when (part.type) {
                RulePart.NODE -> {
                    val kind = AlertKind.of(part.metric) ?: AlertKind.OFFLINE
                    if (kind == AlertKind.OFFLINE) name.ifEmpty { "任何节点" } to "离线${last?.let { " $it" }.orEmpty()}"
                    else "${name.ifEmpty { "任何节点" }} 的${kind.label.let { if (it[0].code < 128) " $it" else it }}" to listOfNotNull(if (kind == AlertKind.TRAFFIC || kind == AlertKind.DISK) "用到 ${part.limit}%" else "到 ${part.limit}%", last?.let { "持续 $it" }).joinToString("，")
                }
                RulePart.CONTAINER -> name.ifEmpty { "任何容器" } to (when (part.state) {
                    "update" -> "有新镜像"
                    "trouble" -> "反复重启或没有通过健康检查"
                    else -> "停了"
                } + last?.let { " $it" }.orEmpty())
                RulePart.SITE -> name.ifEmpty { "任何网址" } to "打不开${last?.let { " $it" }.orEmpty()}"
                RulePart.CERT -> "${name.ifEmpty { "任何证书" }}${if (name.isEmpty()) "" else " 的证书"}" to "还剩 ${part.days} 天"
                RulePart.RENEW -> name.ifEmpty { "任何续费项目" } to "还剩 ${part.days} 天到期"
                RulePart.RESET -> "离流量重置还有" to "${part.days} 天以上"
                RulePart.HOURS -> "时间在" to "${part.from} 到 ${part.to}"
                else -> "每天" to part.at
            }
        }

        /** 要做的事的标题和说明。 */
        fun thenText(part: RulePart, trigger: RulePart?): Pair<String, String> {
            val same = trigger?.name?.ifEmpty { null } ?: "触发的那个"
            val name = if (part.open) "请选择" else part.name.ifEmpty { same }
            return when (part.type) {
                RulePart.NOTIFY -> "通知我" to if (part.level == "silent") "静音" else "响铃"
                RulePart.SCRIPT -> (if (part.open) "运行脚本" else "运行脚本“${part.name}”") to if (part.open) "请选择" else part.steps.joinToString(" › ") { it.label }.ifEmpty { "打开菜单" }
                RulePart.CERT -> "续期证书" to name
                else -> "${ACTIONS.firstOrNull { it.first == part.action }?.second ?: "重启"}容器" to name
            }
        }

        val ACTIONS = listOf("restart" to "重启", "start" to "启动", "update" to "更新")
    }
}
