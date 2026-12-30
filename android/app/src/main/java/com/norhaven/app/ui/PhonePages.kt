package com.norhaven.app.ui

import android.os.Build
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.norhaven.app.AppModel
import com.norhaven.app.SettingsPage
import com.norhaven.app.data.Brief
import com.norhaven.app.data.Phone
import com.norhaven.app.data.PushDevice
import com.norhaven.app.data.Watcher
import com.norhaven.app.data.addWatcher
import com.norhaven.app.data.brief
import com.norhaven.app.data.removeWatcher
import com.norhaven.app.data.saveBrief
import com.norhaven.app.data.shortTime
import com.norhaven.app.data.spaced
import com.norhaven.app.data.testBrief
import com.norhaven.app.data.testWatcher
import com.norhaven.app.data.watchers
import java.time.Instant
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 登录过的手机；退出一台后它马上失效。 */
@Composable
fun PhonesPage(model: AppModel, onBack: () -> Unit) {
    var opened by rememberSaveable { mutableStateOf<String?>(null) }
    var naming by remember { mutableStateOf<Phone?>(null) }
    var removing by remember { mutableStateOf<Phone?>(null) }
    var old by remember { mutableStateOf<PushDevice?>(null) }
    var clearing by remember { mutableStateOf(false) }
    PageFrame("登录的手机", onBack) {
        val phones = model.server.phones
        if (phones == null) {
            item { model.server.error?.let { EmptyState("读取失败", it, "重试", model::loadServer) } ?: Loading() }
            return@PageFrame
        }
        val mine = phones.items.firstOrNull { it.current }
        val others = phones.items.filter { !it.current }
        block(14.dp) {
            Group("本机") {
                // 服务器还是旧版时，这台手机仍在用密码登录。
                SettingRow(mine?.name ?: Build.MODEL, Glyph.Phone, note = "正在使用 · ${pushNote(mine)}", go = if (mine != null) Go.NEXT else null, onClick = mine?.let { { naming = it } })
            }
        }
        if (others.isNotEmpty()) block {
            Group("其他手机", "退出后那台手机马上失效，其他手机不受影响。") {
                others.forEachIndexed { index, phone ->
                    if (index > 0) Divider()
                    SettingRow(phone.name, Glyph.Phone, note = listOf(phone.lastAt?.let { "上次使用 ${shortTime(it)}" }, pushNote(phone)).filterNotNull().joinToString(" · "), go = Go.NEXT) { opened = phone.id }
                }
            }
        }
        if (phones.others.isNotEmpty()) block {
            Group("旧版 App 和浏览器", "还没有升级到 4.0 的设备，仍然会收到通知。") {
                phones.others.forEachIndexed { index, device ->
                    if (index > 0) Divider()
                    SettingRow(device.label, Glyph.Bell, note = device.lastSentAt?.let { "最近通知 ${shortTime(it)}" } ?: "还没有发过通知", go = Go.NEXT) { old = device }
                }
            }
        }
        if (others.isNotEmpty()) block { AppButton("退出其他全部手机", Modifier.fillMaxWidth(), ButtonKind.DANGER, Glyph.Leave, feel = Feel.HEAVY) { clearing = true } }
    }
    model.server.phones?.items?.firstOrNull { it.id == opened }?.let { phone ->
        Sheet(phone.name, { opened = null }) {
            Card(radius = 16.dp) {
                SettingRow("改名称", Glyph.Edit, go = Go.NEXT) {
                    opened = null
                    naming = phone
                }
            }
            AppButton("退出这台手机", Modifier.fillMaxWidth(), ButtonKind.DANGER, Glyph.Leave, feel = Feel.HEAVY) {
                opened = null
                removing = phone
            }
        }
    }
    naming?.let { phone -> NameSheet("改名称", phone.name, "保存", { naming = null }, "例如 工作手机") { model.renamePhone(phone, it) } }
    removing?.let { phone -> ConfirmDialog(spaced("退出", phone.name) + "？", "那台手机马上失效，也不再收到通知，要重新输入后台密码才能使用。", "退出", { removing = null }) { model.removePhone(phone) } }
    old?.let { device -> ConfirmDialog(spaced("移除", device.label) + "？", "它将不再收到通知，可以在那台设备上重新开启。", "移除", { old = null }) { model.removeDevice(device) } }
    if (clearing) ConfirmDialog("退出其他全部手机？", "只留下正在使用的这一台，其他的要重新输入后台密码才能使用。", "退出", { clearing = false }) { model.removeOtherPhones() }
}

private fun pushNote(phone: Phone?) = if (phone?.pushId != null) "系统推送已开启" else "没有用系统推送"

/** 失联检查：由另一台机器看着 Norhaven，连不上时直接把提醒发到手机。 */
@Composable
fun WatchPage(model: AppModel, onBack: () -> Unit) {
    val work = rememberCoroutineScope()
    var version by remember { mutableIntStateOf(0) }
    val load = rememberLoad(version) { model.api()?.watchers() }
    var adding by rememberSaveable { mutableStateOf(false) }
    var command by rememberSaveable { mutableStateOf<String?>(null) }
    var opened by remember { mutableStateOf<Watcher?>(null) }
    var removing by remember { mutableStateOf<Watcher?>(null) }
    // 刚装好或刚点了试试时，等它来报到。
    LaunchedEffect(Unit) {
        while (true) {
            delay(15_000)
            version++
        }
    }
    PageFrame("失联检查", onBack) {
        loaded(load) { found ->
            val watchers = found ?: return@loaded
            if (model.store.keepConnected || !model.store.notify) block(14.dp) {
                Group { SettingRow("这台手机收不到这种提醒", Glyph.Alert, note = if (model.store.notify) "现在用的是常驻连接，Norhaven 停了它也会断。改用系统推送才能收到。" else "通知已经关闭。", tint = palette.warning, go = Go.NEXT) { model.openSettings(if (model.store.notify) SettingsPage.CONNECT else SettingsPage.NOTIFY) } }
            }
            block(14.dp) {
                Group("在哪些机器上检查", "Norhaven 停了或断网时，自己发不出提醒。让另一台机器每分钟看一次，连续 3 次连不上就通知手机。") {
                    watchers.items.forEach { watcher ->
                        val (text, color) = when {
                            watcher.testing -> "正在等它来取" to palette.text2
                            watcher.ago == null -> "还没有装好" to palette.text3
                            watcher.quiet || watcher.ago > 300 -> "停了" to palette.danger
                            else -> "正常" to palette.good
                        }
                        SettingRow(watcher.name, Glyph.Server, note = watcher.ago?.let { "上次检查 ${shortTime(Instant.now().minusSeconds(it))}" } ?: "在那台机器上运行安装命令后开始检查", value = text, dot = color, go = Go.NEXT) { opened = watcher }
                        Divider()
                    }
                    SettingRow(if (watchers.items.isEmpty()) "添加一台" else "再加一台", Glyph.Plus) { adding = true }
                }
            }
            block { Group("那台机器要满足") { Points("和 Norhaven 不在同一台上", "在组网里，打得开 Norhaven 的地址", "能访问 fcm.googleapis.com") } }
        }
    }
    if (adding) NameSheet("添加一台", "", "生成安装命令", { adding = false }, "例如 家里的 NAS") { name ->
        model.action { api ->
            val token = api.addWatcher(name)
            val url = model.session?.baseUrl.orEmpty()
            command = "curl -fsSL -H \"X-Watch-Token: $token\" $url/api/watch/install | sudo sh -s -- $url $token"
            version++
        }
    }
    command?.let { text ->
        Sheet("安装命令", { command = null }) {
            CopyField("在那台机器上运行", text, 6) { model.copy(text, "已复制安装命令", secret = true) }
            Label("只显示这一次。里面的 Token 只能用来检查，看不到任何内容。不用时在那台机器上运行 norhaven-watch uninstall。", Type.facts, color = palette.text3, lines = 5)
            AppButton("复制", Modifier.fillMaxWidth(), ButtonKind.SOLID, Glyph.Copy, feel = Feel.DONE) { model.copy(text, "已复制安装命令", secret = true) }
        }
    }
    opened?.let { watcher ->
        Sheet(watcher.name, { opened = null }) {
            Card(radius = 16.dp) {
                SettingRow("发一条试试", Glyph.Send, note = "一分钟内由它把提醒发到手机") {
                    opened = null
                    work.launch {
                        model.action { api ->
                            api.testWatcher(watcher.id)
                            model.show("一分钟内会收到")
                            version++
                        }?.let(model::show)
                    }
                }
            }
            AppButton("移除", Modifier.fillMaxWidth(), ButtonKind.DANGER, Glyph.Trash, feel = Feel.HEAVY) {
                opened = null
                removing = watcher
            }
        }
    }
    removing?.let { watcher ->
        ConfirmDialog(spaced("移除", watcher.name) + "？", "它不再检查 Norhaven。装在那台机器上的程序下次来时会自己卸载。", "移除", { removing = null }) {
            model.action { api ->
                api.removeWatcher(watcher.id)
                version++
            }
        }
    }
}

private val TIMES = (10..46).map { "%02d:%02d".format(it / 2, it % 2 * 30) }.map { it to it }

/** 每天早上发一条，说说有几件事要处理。 */
@Composable
fun BriefPage(model: AppModel, onBack: () -> Unit) {
    val work = rememberCoroutineScope()
    val load = rememberLoad(Unit) { model.api()?.brief() }
    var changed by remember { mutableStateOf<Brief?>(null) }
    fun save(value: Brief) {
        changed = value
        work.launch {
            val problem = model.action { changed = it.saveBrief(value) }
            if (problem != null) {
                changed = null
                model.show(problem)
            }
        }
    }
    PageFrame("每日简报", onBack) {
        loaded(load) { found ->
            val brief = changed ?: found ?: return@loaded
            block(14.dp) {
                Group(note = "只汇总已添加的模块。") {
                    SwitchRow("每天发一条", brief.on, Glyph.Calendar) { save(brief.copy(on = it)) }
                    if (brief.on) {
                        Divider()
                        ChooseRow("时间", TIMES, brief.at, Glyph.History) { save(brief.copy(at = it)) }
                        Divider()
                        SwitchRow("没事时不发", brief.skipQuiet, Glyph.BellOff) { save(brief.copy(skipQuiet = it)) }
                    }
                }
            }
            block { Group { SettingRow("现在发一条看看", Glyph.Send) { work.launch { (model.action { it.testBrief() } ?: "已发送").let(model::show) } } } }
        }
    }
}
