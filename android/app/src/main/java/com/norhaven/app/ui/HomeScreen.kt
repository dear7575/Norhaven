package com.norhaven.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.norhaven.app.AppModel
import com.norhaven.app.BoardCard
import com.norhaven.app.CardFacts
import com.norhaven.app.HubModel
import com.norhaven.app.MailModel
import com.norhaven.app.Module
import com.norhaven.app.SettingsPage
import com.norhaven.app.Tab
import com.norhaven.app.Trouble
import com.norhaven.app.data.HubService
import com.norhaven.app.data.Notice
import com.norhaven.app.data.byteText
import com.norhaven.app.data.prettyCode
import com.norhaven.app.data.shortTime
import com.norhaven.app.data.spaced
import com.norhaven.app.data.spanText
import com.norhaven.app.data.usageText
import java.time.Duration
import java.time.Instant
import java.time.LocalTime

fun greeting(hour: Int): String = when (hour) {
    in 5..10 -> "早上好"
    in 11..12 -> "中午好"
    in 13..17 -> "下午好"
    in 18..23 -> "晚上好"
    else -> "夜深了"
}

/** 总览：每个在用的模块一张卡片，一屏往下看完，没有底栏。 */
@Composable
fun HomeScreen(model: AppModel, list: LazyListState, top: Dp) {
    val hub = model.hub
    val home = model.mail.home
    val issues = model.troubles
    var listing by rememberSaveable { mutableStateOf(false) }
    val empty = hub.services != null && hub.sources != null && model.modules.none { it.enabled }
    // 服务器完全连不上时只提示一次。
    val lost = hub.services == null && hub.servicesError != null && (!model.mail.on || (!home.loaded && home.error != null))
    PullList(model, list, top, if (home.codes.isEmpty()) 0.dp else 60.dp) {
        item(key = "hello") { Hello(model, issues.size, empty) }
        model.lostAt?.let { item(key = "offline") { OfflineBar(it, model::reload) } }
        when {
            lost -> item(key = "lost") { EmptyState("暂时读不到内容", home.error ?: hub.servicesError, "重试", model::reload) }
            empty -> item(key = "empty") { InCard { EmptyBoard(model) } }
            else -> model.cards.filter { it.shown }.forEach { card ->
                item(key = "card-${card.key}") { Box(Modifier.animateItem()) { BoardCardView(model, card, issues) { listing = true } } }
            }
        }
        item(key = "links") { BoardLinks(model, !empty && !lost) }
    }
    if (listing) Sheet("需要处理", { listing = false }) {
        val ignored = model.ignoredTroubles
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), Arrangement.spacedBy(14.dp)) {
            if (issues.isEmpty()) Label("没有新的问题", Type.facts, Modifier.padding(horizontal = 6.dp), palette.text3)
            else Card(radius = 16.dp) {
                issues.forEachIndexed { index, issue ->
                    if (index > 0) Divider(60.dp)
                    TroubleRow(model, issue) { listing = false }
                }
            }
            if (ignored.isNotEmpty()) Group("已忽略", "解决后再次出现时，会重新提示。") {
                ignored.forEachIndexed { index, issue ->
                    if (index > 0) Divider(14.dp)
                    CardRow(issue.title, "") { AppButton("恢复", compact = true, description = spaced("恢复", issue.title)) { model.unignore(issue) } }
                }
            }
        }
    }
}

@Composable
private fun Hello(model: AppModel, issues: Int, empty: Boolean) = Headline(greeting(LocalTime.now().hour)) {
    val home = model.mail.home
    val strong = Type.facts.copy(fontWeight = FontWeight.Medium).digits
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
        val waiting = if (model.mail.on) !home.loaded && home.error == null else model.hub.services == null && model.hub.servicesError == null
        if (empty || waiting) {
            Label(if (empty) "还没有添加模块" else "正在读取", Type.facts, color = palette.text3)
            return@Row
        }
        val pits = model.modules.filter { it.enabled && it.kind == "mailpit" }.mapNotNull { module -> (model.board.facts[module.service?.id] as? CardFacts.Pit)?.home?.let { module to model.panel.mailpit.trim(it) } }
        val codes = home.codes.size + pits.sumOf { it.second.codes.size }
        val unread = home.unreadTotal + pits.sumOf { it.second.unread }
        val parts = listOfNotNull(if (issues > 0) "$issues 项需要处理" else null, if (codes > 0) "$codes 个新验证码" else null)
        parts.forEachIndexed { index, text ->
            if (index > 0) Label("·", Type.facts, color = palette.text3)
            Label(text, if (index == 0) strong else Type.facts.digits, color = if (index == 0) palette.text else palette.text2)
        }
        if (unread > 0) {
            if (parts.isNotEmpty()) Label("·", Type.facts, color = palette.text3)
            Label("$unread 封未读", strong, Modifier.clip(CircleShape).clickable(onClickLabel = "查看未读邮件") { if (home.unreadTotal > 0) model.mail.openInbox(MailModel.UNREAD) else model.enter(pits.first { it.second.unread > 0 }.first) }, palette.control)
        }
        if (parts.isEmpty() && unread == 0) Label("没有需要处理的事", Type.facts, color = palette.text3)
    }
}

/** 看板最下面的一行小字。 */
@Composable
private fun BoardLinks(model: AppModel, editable: Boolean) = Row(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 8.dp), Arrangement.Center, Alignment.CenterVertically) {
    @Composable
    fun link(text: String, icon: ImageVector, onClick: () -> Unit) = Row(
        Modifier.heightIn(min = 44.dp).clip(CircleShape).tap(onClick = onClick).padding(horizontal = 9.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically,
    ) {
        Glyph(icon, 15.dp, tint = palette.text3)
        Label(text, Type.value, color = palette.text2)
    }
    if (editable) {
        link("添加模块", Glyph.Plus) { model.settings = SettingsPage.ADD }
        link("编辑看板", Glyph.Tune) { model.settings = SettingsPage.BOARD }
        link("大屏", Glyph.Screen) { model.wall = true }
    }
    link("设置", Glyph.Gear) { model.settings = SettingsPage.MAIN }
}

/** 一个模块都没有时。 */
@Composable
private fun EmptyBoard(model: AppModel) = Column(Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, top = 24.dp, bottom = 18.dp), Arrangement.spacedBy(6.dp), Alignment.CenterHorizontally) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) { listOf(HubService.MAIL, "komari", "npm", "substore").forEach { kind -> SERVICES.getValue(kind).let { IconTile(it.icon, it.hue, 40.dp) } } }
    Label("用哪个就加哪个", Type.title, Modifier.padding(top = 12.dp))
    Label("邮件、服务器、反向代理、订阅和脚本\n都可以单独添加，也可以随时移除。", Type.facts, color = palette.text3, lines = 3, align = TextAlign.Center)
    AppButton("添加模块", Modifier.fillMaxWidth().padding(top = 12.dp), ButtonKind.SOLID) { model.settings = SettingsPage.ADD }
}

// ---------- 卡片 ----------

@Composable
private fun BoardCardView(model: AppModel, card: BoardCard, issues: List<Trouble>, onIssues: () -> Unit) {
    when (card.key) {
        BoardCard.ALERTS -> AlertCard(model, card, issues, onIssues)
        Module.NOTICES -> NoticeCard(model, card)
        else -> {
            val module = card.module ?: return
            when (module.kind) {
                Module.MAIL -> MailCard(model, card, module)
                Module.KOMARI -> KomariCard(model, card, module)
                Module.SCRIPT -> ScriptCard(model, card, module)
                else -> ServiceCard(model, card, module)
            }
        }
    }
}

@Composable
private fun BoardCard.Head(value: String, color: Color = palette.text3, onClick: () -> Unit) = CardHead(name, value, color, { CardTile(this, 28.dp) }, onClick)

/** 还没读到或读取失败时，标题下面只有一行字。 */
@Composable
private fun CardNote(text: String?) = Label(text ?: "正在读取", Type.facts, Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp), if (text == null) palette.text3 else palette.danger, lines = 3)

/** 一封邮件，和列表里一样，时间在第一行末尾；新验证码的时间换成复制按钮。 */
@Composable
internal fun MailCardRow(model: AppModel, sender: String, subject: String, at: Instant?, unread: Boolean, fresh: String?, onClick: () -> Unit) {
    if (fresh != null) return CardRow(sender, subject, { Avatar(sender, 34.dp) }, onClick = onClick) {
        AppButton("复制 ${prettyCode(fresh)}", compact = true, feel = Feel.DONE, description = "复制验证码 $fresh") { model.copy(fresh, "已复制 $fresh", secret = true) }
    }
    FactRow(sender, subject, shortTime(at), unread = unread, lead = { Avatar(sender, 34.dp) }, modifier = Modifier.tap(role = null, onClick = onClick).padding(horizontal = 14.dp, vertical = 9.dp))
}

@Composable
private fun AlertCard(model: AppModel, card: BoardCard, issues: List<Trouble>, onIssues: () -> Unit) {
    val hub = model.hub
    if (hub.services == null && issues.isEmpty()) {
        // 正在读取时先不占位置，读不到再说明原因。
        hub.servicesError?.let { LostCard(it) }
        return
    }
    // 服务器连不上时，手上的是旧内容，不能说一切正常。
    if (issues.isEmpty()) hub.servicesError?.let { return LostCard(it) }
    InCard {
        val ignored = model.ignoredTroubles.size
        if (issues.isEmpty() && ignored > 0) CardHead("没有新的问题", "已忽略 $ignored 项", tile = { Glyph(Glyph.Check, 19.dp, tint = palette.good) }, onClick = onIssues)
        else if (issues.isEmpty()) CardHead("一切正常", "刚刚检查过", tile = { Glyph(Glyph.Check, 19.dp, tint = palette.good) })
        else {
            card.Head("共 ${issues.size} 项", onClick = onIssues)
            issues.take(card.count).forEach { issue ->
                Divider(14.dp)
                TroubleRow(model, issue)
            }
        }
    }
}

/** 连不上服务器，下面是手机里存着的内容。 */
@Composable
private fun OfflineBar(at: Instant, onRetry: () -> Unit) = Box(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) {
    Card(fill = palette.warningSoft) {
        Row(Modifier.padding(start = 14.dp, end = 6.dp, top = 2.dp, bottom = 2.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
            Glyph(Glyph.Alert, 18.dp, tint = palette.warning)
            Label("连不上，显示 ${shownAt(at)} 的内容", Type.facts.digits, Modifier.weight(1f), palette.text, lines = 2)
            TextAction("重试", onClick = onRetry)
        }
    }
}

/** 今天的只写时间。 */
private fun shownAt(at: Instant): String = at.atZone(java.time.ZoneId.systemDefault()).let { time ->
    time.format(java.time.format.DateTimeFormatter.ofPattern(if (time.toLocalDate() == java.time.LocalDate.now()) "HH:mm" else "M月d日 HH:mm"))
}

@Composable
private fun LostCard(reason: String) = InCard {
    CardHead("没有读到最新情况", tile = { Glyph(Glyph.Alert, 19.dp, tint = palette.danger) })
    CardNote(reason)
}

/** 左滑或长按可以忽略；[onOpen] 在打开之前执行，例如先关掉列表。 */
@Composable
private fun TroubleRow(model: AppModel, trouble: Trouble, onOpen: () -> Unit = {}) {
    val colors = palette
    val ignore = SwipeAction(Glyph.BellOff, "忽略", colors.control, Color.White, Feel.DONE, true) { model.ignore(trouble) }
    val open = {
        onOpen()
        when (trouble) {
            is Trouble.Offline -> model.hub.openNode = trouble.node
            is Trouble.Down -> model.editService(trouble.service.id)
            is Trouble.Attention -> model.enter(trouble.service, trouble.issue.target)
            is Trouble.Alarm -> if (trouble.node != null) model.hub.openNode = trouble.node else model.alerts.open(trouble.firing.service)
        }
    }
    ActionRow(trouble.key, null, ignore, listOf(ignore), onClick = open) {
        when (trouble) {
            is Trouble.Offline -> FactRow(trouble.title, lastSeen(trouble.node, trouble.service), shortTime(trouble.node.lastSeen), colors.danger, lead = { NodeTile(trouble.node, 34.dp) })
            is Trouble.Alarm -> trouble.firing.let { one ->
                CardRowContent("${one.name} ${one.kind.label}偏高".takeIf { one.value == null } ?: one.title, "已持续 ${spanText(Duration.ofSeconds(one.seconds))}", { trouble.node?.let { NodeTile(it, 34.dp) } ?: IconTile(Glyph.Server, Hue.BLUE, 34.dp, colors.danger) }, colors.danger)
            }
            is Trouble.Down -> trouble.service.let { service ->
                CardRowContent(
                    trouble.title, if (service.isMail && service.needsLogin) "管理密码已更换" else service.error.orEmpty(),
                    { model.face(service).let { (icon, hue) -> IconTile(icon, hue, 34.dp, if (service.needsLogin) colors.warning else colors.danger) } }, if (service.needsLogin) colors.text else colors.danger,
                ) {
                    if (service.needsLogin) AppButton(if (service.isMail) "去填写" else "登录", compact = true, description = spaced("登录", service.name), onClick = open)
                }
            }
            is Trouble.Attention -> trouble.service.let { service ->
                val page = trouble.issue.target.substringBefore('/')
                CardRowContent(
                    trouble.title, listOf(service.name, trouble.issue.note.lines().first()).filter { it.isNotEmpty() }.joinToString(" · "),
                    { model.face(service).let { (icon, hue) -> IconTile(if (page == "certificates") Glyph.Lock else icon, hue, 34.dp, if (trouble.issue.bad) colors.danger else colors.warning) } },
                ) {
                    val action = if (service.kind != "npm" || page.isEmpty()) null else if (page == "certificates") "续期" else "修改"
                    if (action != null) AppButton(action, compact = true, description = "$action：${trouble.title}", onClick = open)
                }
            }
        }
    }
}

@Composable
private fun MailCard(model: AppModel, card: BoardCard, module: Module) = InCard {
    if (module.service?.viewable == false) {
        card.Head("需要重新登录", palette.warning) { model.enter(module) }
        Label("重新登录之前收不到新邮件提醒。", Type.facts, Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp), palette.text3, lines = 2)
        return@InCard
    }
    val home = model.mail.home
    card.Head(if (home.unreadTotal > 0) "${home.unreadTotal} 封未读" else if (home.loaded) "没有未读" else "") { model.mail.openInbox() }
    val fresh = home.codes.mapTo(HashSet()) { it.id }
    // 新验证码不会被后来的邮件挤掉。
    val shown = (home.codes + home.recent).distinctBy { it.id }.take(maxOf(card.count, home.codes.size)).sortedByDescending { it.at }
    if (home.error != null || !home.loaded) CardNote(home.error)
    if (home.loaded && shown.isEmpty()) Label("还没有邮件", Type.facts, Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp), palette.text3)
    shown.forEach { mail ->
        Divider(14.dp)
        MailCardRow(model, mail.sender, mail.subject, mail.at, mail.unread, mail.code.takeIf { mail.id in fresh }) { model.mail.open(mail.id) }
    }
}

@Composable
private fun NoticeCard(model: AppModel, card: BoardCard) = InCard {
    val hub = model.hub
    card.Head(if (!hub.recentLoaded) "" else if (hub.unread > 0) "${hub.unread} 条新的" else "没有新的") {
        if (hub.filter.sourceId != null) hub.choose(HubModel.ALL)
        model.tab = Tab.NOTICES
    }
    if (!hub.recentLoaded) CardNote(hub.servicesError)
    else if (hub.recent.isEmpty()) Label("还没有通知。接入服务或脚本后，它们的通知会显示在这里。", Type.facts, Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp), palette.text3, lines = 2)
    hub.recent.take(card.count).forEach { notice ->
        key(notice.id) {
            Divider(14.dp)
            NoticeRow(model, notice)
        }
    }
}

@Composable
private fun KomariCard(model: AppModel, card: BoardCard, module: Module) = InCard {
    val hub = model.hub
    val nodes = hub.nodes
    val offline = nodes.count { !it.online }
    val state = model.stateOf(module)
    val down = hub.komari.orEmpty().any { it.error != null }
    card.Head(if (down) state.text else if (nodes.isEmpty()) "" else if (offline > 0) "$offline 台离线" else "全部在线", if (down || offline > 0) palette.danger else palette.text3) { model.enter(module) }
    if (nodes.isEmpty()) {
        CardNote(hub.komari.orEmpty().firstNotNullOfOrNull { it.error })
        return@InCard
    }
    Figures(Figure("${nodes.size - offline}", "在线", "/ ${nodes.size}"), *netFigures(nodes), top = 2.dp)
    // 离线的已经写在“需要处理”里，不重复。
    val known = model.cards.any { it.key == BoardCard.ALERTS && it.shown }
    watchList(nodes).filter { !known || it.node.online }.take(card.count).forEach {
        Divider(14.dp)
        WatchRow(model, it)
    }
}

/** 脚本：最近一条通知和打开菜单的按钮。 */
@Composable
private fun ScriptCard(model: AppModel, card: BoardCard, module: Module) = InCard {
    val source = module.source ?: return@InCard
    card.Head(if (!source.menu) "" else if (source.online) "已连接" else "没有连上", if (source.menu && !source.online) palette.danger else palette.text3) { model.hub.showSource(source) }
    Divider(14.dp)
    val latest = model.hub.recent.firstOrNull { it.sourceId == source.id }
    val lines = latest?.body.orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }
    // 标题和脚本同名时，卡片上面已经写了，直接显示内容。
    val named = latest != null && latest.title == source.name && lines.isNotEmpty()
    val title = if (named) lines.first() else latest?.title ?: if (source.lastAt != null) "最近一次通知" else "还没有收到通知"
    val note = listOf(lines.drop(if (named) 1 else 0).joinToString("，"), shortTime(if (latest != null) latest.at else source.lastAt)).filter { it.isNotEmpty() }.joinToString(" · ")
    CardRow(title, note, onClick = latest?.let { { model.hub.open(it) } }) {
        if (source.menu) AppButton("打开菜单", compact = true, description = "打开${source.name}的菜单") { model.menu.open(source) }
    }
}

/** 反向代理、Sub-Store、Renewlet 和 Mailpit：数字单独读取，读不到时只影响这一张。 */
@Composable
private fun ServiceCard(model: AppModel, card: BoardCard, module: Module) = InCard {
    val service = module.service ?: return@InCard
    val facts = model.board.facts[service.id]
    val open = { model.enter(module) }
    if (service.error != null || facts == null) {
        val failed = model.board.errors[service.id]
        card.Head(if (service.needsLogin) "需要重新登录" else if (service.error != null) "连不上" else if (failed != null) "读取失败" else "", if (service.needsLogin) palette.warning else palette.danger, open)
        CardNote(service.error ?: failed)
        return@InCard
    }
    when (facts) {
        is CardFacts.Proxy -> {
            val broken = facts.sites.count { it.enabled && it.failure != null }
            card.Head(if (broken > 0) "$broken 个出错" else "运行正常", if (broken > 0) palette.danger else palette.text3, open)
            Figures(Figure("${facts.sites.count { it.running }}", "运行中"), Figure("${facts.sites.count { !it.enabled }}", "已停用"), Figure("${facts.certs.size}", "证书", "张"), top = 2.dp)
        }
        is CardFacts.Subs -> {
            val flows = facts.flows
            card.Head(if (flows.isEmpty()) "没有流量信息" else "剩余 ${byteText(flows.sumOf { it.second.left }.toDouble())}", onClick = open)
            // 快用完的一定显示，其余按原来的顺序。
            val picked = (flows.filter { it.second.low } + flows.filter { !it.second.low }).take(card.count)
            flows.filter { it in picked }.forEach { (name, flow) ->
                Divider(14.dp)
                Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.padding(horizontal = 14.dp, vertical = 10.dp), Arrangement.spacedBy(7.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Label(name, Type.row, Modifier.weight(1f))
                        if (flow.low) Label("只剩 ${byteText(flow.left.toDouble())}", Type.facts.digits, color = usageColor(flow.share ?: 0.0)) else Label("已用 ${usageText(flow.used, flow.total)}", Type.facts.digits, color = palette.text3)
                    }
                    UsageBar(flow.share, 4.dp)
                }
            }
        }
        is CardFacts.Pit -> {
            val home = model.panel.mailpit.trim(facts.home)
            card.Head(if (home.unread > 0) "${home.unread} 封未读" else "没有未读", onClick = open)
            val fresh = home.codes.mapTo(HashSet()) { it.id }
            // 新验证码不会被后来的邮件挤掉。
            val shown = (home.codes + model.panel.mailpit.without(facts.recent)).distinctBy { it.id }.take(maxOf(card.count, home.codes.size)).sortedByDescending { it.at }
            if (shown.isEmpty()) Label("还没有邮件", Type.facts, Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp), palette.text3)
            shown.forEach { mail ->
                Divider(14.dp)
                MailCardRow(model, mail.sender, mail.subject, mail.at, mail.unread, mail.code.takeIf { mail.id in fresh }) { model.enter(service, "message/${mail.id}") }
            }
        }
        is CardFacts.Sites -> {
            val home = facts.home
            card.Head(if (home.items.isEmpty()) "还没有网址" else if (home.down > 0) "${home.down} 个打不开" else "都能打开", if (home.down > 0) palette.danger else palette.text3, open)
            if (home.items.isNotEmpty()) MonitorFigures(home, 2.dp)
            // 打不开的一定显示。
            home.active.sortedByDescending { it.down }.take(maxOf(card.count, minOf(home.down, 5))).forEach { site ->
                Divider(14.dp)
                MonitorLine(site) { model.enter(service, "sites/${site.id}") }
            }
        }
        is CardFacts.Drive -> {
            val folders = facts.root.items.filter { it.folder }
            card.Head("${folders.size} 个${if (facts.root.mounts) "存储" else "文件夹"}", onClick = open)
            // 快满的排在前面。
            folders.sortedByDescending { it.total?.let { total -> (it.used ?: 0).toDouble() / total } ?: -1.0 }.take(card.count).forEach { item ->
                Divider(14.dp)
                StorageLine(item) { model.enter(service, "list/${item.path}") }
            }
        }
        is CardFacts.Boxes -> {
            val home = facts.home
            val broken = home.broken
            card.Head(if (home.hosts.isEmpty()) "还没有机器" else if (broken.isNotEmpty()) "${broken.size} 个有问题" else if (home.updates.isNotEmpty()) "${home.updates.size} 个可更新" else "都正常", if (broken.isNotEmpty()) palette.danger else palette.text3, open)
            if (home.hosts.isNotEmpty()) DockerFigures(home, 2.dp)
            broken.take(card.count).forEach { box ->
                Divider(14.dp)
                BrokenRow(box, { model.enter(service, "hosts/${box.key}") }) { model.enter(service, "logs/${box.key}") }
            }
            home.updates.filter { it !in broken }.take((card.count - broken.size).coerceAtLeast(0)).forEach { box ->
                Divider(14.dp)
                CardRow(box.name, "有新镜像，${box.hostName}", { BoxTile(box) }, onClick = { model.enter(service, "hosts/${box.key}") }) { Label("可更新", Type.value, color = palette.control) }
            }
        }
        is CardFacts.Renewals -> {
            val home = facts.home
            card.Head(dueText(home)?.let { "30 天内$it" } ?: "30 天内没有要付的", onClick = open)
            comingRenewals(home).take(card.count).forEach { item ->
                Divider(14.dp)
                RenewalRow(home, item) { model.enter(service, "item/${item.id}") }
            }
        }
    }
}

/** 通知的一行：点开看全文，长按修改提醒方式。 */
@Composable
fun NoticeRow(model: AppModel, notice: Notice, modifier: Modifier = Modifier) {
    val colors = palette
    val read = if (notice.unread) SwipeAction(Glyph.Check, "已读", colors.control, Color.White, Feel.DONE) { model.hub.markRead(notice) } else null
    val delete = SwipeAction(Glyph.Trash, "删除", colors.danger, Color.White, Feel.HEAVY, true) { model.hub.remove(notice) }
    val source = model.hub.source(notice.sourceId)
    val menu = listOfNotNull(
        read?.let { SwipeAction(Glyph.Check, "标为已读", colors.control, Color.White, Feel.DONE, run = it.run) },
        source?.let { SwipeAction(Glyph.Bell, "修改提醒方式", colors.control, Color.White, Feel.TAP) { model.levelOf = it.id } },
        delete,
    )
    ActionRow("notice-${notice.id}", read, delete, menu, modifier, if (notice.unread) "未读" else null, onClick = { model.hub.open(notice) }) {
        FactRow(
            notice.title, listOf(notice.source.takeIf { it != notice.title }.orEmpty(), notice.body.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("，")).filter { it.isNotEmpty() }.joinToString(" · "),
            shortTime(notice.at), if (notice.alert && notice.unread) colors.danger else colors.text, notice.unread, lead = { NoticeTile(model, notice, 34.dp) },
        )
    }
}
