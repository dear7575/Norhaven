package com.norhaven.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.norhaven.app.Tab
import com.norhaven.app.data.HubService
import com.norhaven.app.data.Look
import com.norhaven.app.AppModel
import com.norhaven.app.data.Mail
import com.norhaven.app.data.Notice
import com.norhaven.app.data.Store
import com.norhaven.app.notify.Link
import java.security.Key
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/** 色块的颜色，顺序与头像的配色一致；头像只用前 7 种，新的加在后面，免得原来的头像变色。 */
enum class Hue { GREEN, BLUE, PURPLE, AMBER, RED, TEAL, GRAY, PINK, INDIGO, SKY, LIME, BROWN, PLUM }

/** 圆角色块，里面放图标或文字；[dot] 为右上角的状态圆点。 */
@Composable
fun Tile(hue: Hue, size: Dp = 38.dp, dot: Color? = null, content: @Composable (tint: Color) -> Unit) = TintTile(tintOf(hue.ordinal), size, dot, content)

@Composable
internal fun TintTile(tint: Pair<Color, Color>, size: Dp, dot: Color?, content: @Composable (tint: Color) -> Unit) = Box {
    val (back, front) = tint
    Box(Modifier.size(size).clip(RoundedCornerShape(size * 0.28f)).background(back), Alignment.Center) { content(front) }
    if (dot != null) StatusDot(dot)
}

@Composable
fun IconTile(icon: ImageVector, hue: Hue, size: Dp = 38.dp, dot: Color? = null) = Tile(hue, size, dot) { Glyph(icon, size * 0.47f, tint = it) }

/** 压在色块右上角的圆点，外面留一圈底色。 */
@Composable
fun androidx.compose.foundation.layout.BoxScope.StatusDot(color: Color) =
    Box(Modifier.align(Alignment.TopEnd).offset(3.dp, (-3).dp).size(12.dp).clip(CircleShape).background(palette.card), Alignment.Center) { Dot(color, 8.dp) }

/** 占用比例的细条；接近用满时变色。 */
@Composable
fun UsageBar(share: Double?, height: Dp = 4.dp) = ShareBar(share, height, usageColor(share ?: 0.0))

/** 进行到哪里的细条，例如下载；快完成是好事，颜色一直不变。 */
@Composable
fun ProgressBar(share: Double, height: Dp = 4.dp) = ShareBar(share, height, palette.switchOn)

@Composable
private fun ShareBar(share: Double?, height: Dp, color: Color) = Box(Modifier.fillMaxWidth().height(height).clip(CircleShape).background(if (palette.dark) palette.track else palette.field)) {
    if (share != null && share > 0) Box(Modifier.fillMaxWidth(share.coerceIn(0.02, 1.0).toFloat()).fillMaxHeight().clip(CircleShape).background(color))
}

@Composable
fun usageColor(share: Double): Color = when {
    share >= 0.95 -> palette.danger
    share >= 0.85 -> palette.warning
    else -> palette.switchOn
}

fun percent(share: Double?) = if (share == null || share.isNaN()) "—" else "${(share * 100).roundToInt()}%"

/** 页面在屏幕上时，立即执行一次 [action]，之后每隔 [everyMs] 再执行。 */
@Composable
fun Repeat(vararg keys: Any?, everyMs: Long, action: suspend () -> Unit) {
    val owner = LocalLifecycleOwner.current
    val latest by rememberUpdatedState(action)
    LaunchedEffect(*keys) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                latest()
                delay(everyMs)
            }
        }
    }
}

// ---------- 图标和颜色的对应 ----------

val Tab.icon
    get() = when (this) {
        Tab.HOME -> Glyph.Home
        Tab.NOTICES -> Glyph.Bell
        Tab.INBOX, Tab.PIT_INBOX -> Glyph.Inbox
        Tab.DUCK -> Glyph.Shield
        Tab.BOXES, Tab.PIT_ADDRESSES -> Glyph.At
        Tab.KOMARI -> Glyph.Server
        Tab.SITES, Tab.MAP -> Glyph.Globe
        Tab.CERTS -> Glyph.Lock
        Tab.ACCESS -> Glyph.Shield
        Tab.SUBS -> Glyph.Feed
        Tab.FILES -> Glyph.File
        Tab.SHARES -> Glyph.Link
        Tab.RENEWALS -> Glyph.Pay
        Tab.SYNC -> Glyph.Sync
        Tab.CALENDAR -> Glyph.Calendar
        Tab.STATS, Tab.PINGS -> Glyph.Chart
        Tab.WATCHED -> Glyph.Pulse
        Tab.CONTAINERS -> Glyph.Box
        Tab.MACHINES -> Glyph.Server
        Tab.DRIVE -> Glyph.Folder
        Tab.TRANSFERS -> Glyph.Transfer
        Tab.MAIL_SET, Tab.PIT_SET, Tab.KOMARI_SET, Tab.NPM_SET, Tab.STORE_SET, Tab.RENEW_SET, Tab.WATCHED_SET, Tab.DOCKER_SET, Tab.DRIVE_SET -> Glyph.Gear
    }

/** 可以接入的服务；[short] 用在位置窄的地方。 */
class ServiceKind(val label: String, val short: String, val note: String, val icon: ImageVector, val hue: Hue) {
    val face get() = Face(icon, hue)
}

val SERVICES = linkedMapOf(
    HubService.MAIL to ServiceKind("邮件", "ClawEmail", "连接 ClawEmail，收发邮件和验证码", Glyph.Mail, Hue.BLUE),
    "mailpit" to ServiceKind("Mailpit", "Mailpit", "直接查看自建 Mailpit 收到的邮件", Glyph.Mailbox, Hue.AMBER),
    "komari" to ServiceKind("Komari", "Komari", "查看服务器状态，管理节点", Glyph.Server, Hue.GREEN),
    "npm" to ServiceKind("Nginx Proxy Manager", "NPM", "管理反向代理、证书和访问控制", Glyph.Globe, Hue.PURPLE),
    "substore" to ServiceKind("Sub-Store", "Sub-Store", "管理订阅、文件和分享链接", Glyph.Feed, Hue.TEAL),
    "renewlet" to ServiceKind("Renewlet", "Renewlet", "管理续费项目，查看日历和花费", Glyph.Pay, Hue.AMBER),
    "openlist" to ServiceKind("网盘", "OpenList", "连接 OpenList，看网盘里的文件，上传、下载和存附件", Glyph.Folder, Hue.BLUE),
    "docker" to ServiceKind("容器", "容器", "看各台机器上的 Docker 容器，重启和更新", Glyph.Box, Hue.TEAL),
    "sites" to ServiceKind("网址监测", "网址监测", "定时打开你的网站，打不开时提醒", Glyph.Pulse, Hue.GREEN),
)

/** 由 Norhaven 自己做的，不用填地址和密码。 */
val HubService.plain get() = kind == "sites" || kind == "docker"

/** 服务的图标和颜色，选过的按选的来。 */
fun AppModel.face(service: HubService) = hub.source(service.sourceId)?.look.or(service.look.face)

/** 认不出的服务按普通应用显示，例如服务器比 App 新。 */
val HubService.look get() = SERVICES[kind] ?: ServiceKind(name, name, "", Glyph.Apps, Hue.GRAY)

/** 按内容给通知选图标，认不出来时用铃铛。 */
fun noticeIcon(kind: String, text: String): Face {
    fun has(vararg words: String) = words.any { text.contains(it, ignoreCase = true) }
    return when {
        kind in SERVICES -> SERVICES.getValue(kind).face
        has("ssh", "登录", "login") -> Face(Glyph.Key, Hue.BLUE)
        has("备份", "backup") -> Face(Glyph.Database, Hue.GREEN)
        has("流量", "日报", "周报", "统计", "traffic") -> Face(Glyph.Chart, Hue.GRAY)
        has("证书", "域名", "ssl") -> Face(Glyph.Globe, Hue.PURPLE)
        else -> Face(Glyph.Bell, Hue.TEAL)
    }
}

/** 来源选过图标和颜色的按选的来，告警的底色总是红的；图片占满了整块，改成右上角的红点。 */
@Composable
fun NoticeTile(model: AppModel, notice: Notice, size: Dp = 38.dp) {
    val face = model.hub.source(notice.sourceId)?.look.or(noticeIcon(notice.kind, "${notice.title} ${notice.source}"))
    val pictured = Look.pictureOf(face.art) != null
    FaceTile(if (notice.alert) face.copy(hue = Hue.RED, own = "") else face, size, if (notice.alert && pictured) palette.danger else null)
}

/** 服务的状态颜色；还没读到时为空。 */
@Composable
fun HubService.dot(): Color? = when {
    needsLogin -> palette.warning
    error != null || issues.any { it.bad } -> palette.danger
    issues.isNotEmpty() -> palette.warning
    nodes == null -> null
    nodes.any { !it.online } -> palette.danger
    else -> palette.good
}

/** 列表里的一行：左边是色块，右边最多两行文字和时间。 */
@Composable
fun FactRow(title: String, note: String, time: String = "", titleColor: Color = palette.text, unread: Boolean = false, lead: @Composable () -> Unit, modifier: Modifier = Modifier) =
    Row(modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        lead()
        Column(Modifier.weight(1f), Arrangement.spacedBy(3.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Label(title, if (unread) Type.row.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold) else Type.row, Modifier.weight(1f), titleColor)
                Stamp(time, unread)
            }
            if (note.isNotEmpty()) Label(note, Type.facts, color = if (unread) palette.text2 else palette.text3)
        }
    }

/** 列表右侧的时间，未读时后面有圆点。 */
@Composable
fun Stamp(time: String, unread: Boolean) = Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
    if (time.isNotEmpty()) Label(time, Type.facts.digits, color = palette.text3)
    if (unread) Box(Modifier.clearAndSetSemantics {}) { Dot(palette.control) }
}
