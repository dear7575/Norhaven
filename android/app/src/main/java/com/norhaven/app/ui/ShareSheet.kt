package com.norhaven.app.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.norhaven.app.AppModel
import com.norhaven.app.DriveModel
import com.norhaven.app.ShareTo
import com.norhaven.app.Shared
import com.norhaven.app.Transfers
import com.norhaven.app.data.byteText
import com.norhaven.app.data.parentOf

private class ShareLook(val title: String, val note: String, val icon: androidx.compose.ui.graphics.vector.ImageVector, val hue: Hue)

private fun look(to: ShareTo, shared: Shared) = when (to) {
    ShareTo.SITE -> ShareLook("加进网址监测", "打不开时提醒我", Glyph.Globe, Hue.PURPLE)
    ShareTo.RENEW -> ShareLook("新建续费项目", "自动填好名称和网址", Glyph.Calendar, Hue.AMBER)
    ShareTo.SUB -> ShareLook("加进 Sub-Store", if (shared.nodes) "节点已填好" else "当作订阅链接", Glyph.Layers, Hue.GREEN)
    ShareTo.MAIL -> if (shared.link != null) ShareLook("用邮件发出去", "写邮件，链接已填好", Glyph.Mail, Hue.BLUE) else ShareLook("写成邮件", "文字已填好", Glyph.Mail, Hue.BLUE)
    ShareTo.BOOKMARK -> ShareLook("存成书签文件", "放进网盘", Glyph.Folder, Hue.TEAL)
    ShareTo.AI -> ShareLook("问 AI", if (shared.files.isEmpty()) "带着这段内容开始聊天" else if (shared.files.size == 1) "带着这个文件开始聊天" else "带着这些文件开始聊天", Glyph.Spark, Hue.PURPLE)
    ShareTo.DRIVE -> ShareLook("传到网盘", "接着选放在哪里", Glyph.Folder, Hue.BLUE)
}

/** 分享到 Norhaven：上面是分享的内容，下面是能做的事。 */
@Composable
fun ShareSheet(shared: Shared, signedIn: Boolean, kinds: Set<String>, onDismiss: () -> Unit, onPick: (ShareTo) -> Unit) = Sheet("分享到 Norhaven", onDismiss) {
    Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(10.dp)) {
        SharedCard(shared)
        val choices = shared.choices(kinds)
        if (!signedIn) EmptyState("还没有登录", "先打开 Norhaven 登录。")
        else if (choices.isEmpty()) EmptyState("没有能用上的模块", if (shared.files.isNotEmpty()) "添加网盘后，可以把文件传进去。" else "添加网址监测、续费、邮件或网盘后就能用。")
        else Group("想拿它做什么") {
            choices.forEachIndexed { index, to ->
                if (index > 0) Divider(60.dp)
                val look = look(to, shared)
                CardRow(look.title, look.note, { IconTile(look.icon, look.hue, 34.dp) }, onClick = { onPick(to) }) { Glyph(Glyph.Forward, 16.dp, tint = palette.faint) }
            }
        }
    }
}

@Composable
private fun SharedCard(shared: Shared) = Card(radius = 16.dp) {
    val context = LocalContext.current
    if (shared.files.isNotEmpty()) {
        val first = remember(shared) { Transfers.describe(context, shared.files.first()) }
        val more = shared.files.size - 1
        CardRow(first.first, listOf(first.second?.let { byteText(it.toDouble()) }, if (more > 0) "还有 $more 个文件" else null).filterNotNull().joinToString("，"), { FileTile(kindOf(first.first)) })
    } else if (shared.link != null) CardRow(shared.name, if (shared.name == shared.host) "网页链接" else shared.host, { IconTile(Glyph.Globe, Hue.PURPLE, 34.dp) })
    else Label(shared.text, Type.body, Modifier.fillMaxWidth().padding(14.dp), lines = 5)
}

/** 把分享过来的文件或书签存进网盘：先选放在哪里，点了才上传。 */
@Composable
fun StoreShared(model: AppModel, shared: Shared, onDismiss: () -> Unit) = FormSheet("存到网盘", onDismiss) { busy ->
    val context = LocalContext.current
    val drives = DriveModel.of(model)
    SharedCard(shared)
    if (drives.isEmpty()) {
        EmptyState("网盘用不了", "先到模块里检查网盘的登录。")
        return@FormSheet
    }
    var drive by rememberSaveable { mutableStateOf(drives.first().id) }
    var folder by rememberSaveable { mutableStateOf(DriveModel.places(model, drives.first().id).firstOrNull()) }
    PlaceGroup(model, drives, drive, folder, {
        drive = it
        folder = DriveModel.places(model, it).firstOrNull()
    }) { folder = it }
    val target = folder
    val uris = shared.files
    SubmitButton(if (uris.isEmpty()) "存书签" else "传 ${uris.size} 个文件", enabled = target != null && target != parentOf(target), busy = busy, onDone = onDismiss) {
        val place = target.orEmpty()
        model.store.usePlace(drive, place)
        Transfers.upload(context, drive, place, uris.ifEmpty { listOf(shared.bookmark(context)) })
        model.show("开始上传到${placeName(place)}")
        null
    }
}

private fun placeName(path: String) = com.norhaven.app.data.nameOf(path).let { if (it.first().code < 128) " $it" else it }

/** 等模块读到、App 解了锁，再接着做分享时选的事。 */
@Composable
fun SharedOverlay(model: AppModel) {
    LaunchedEffect(model.shared, model.locked, model.hub.services == null) { if (!model.locked && model.hub.services != null) model.takeShared() }
    model.storing?.let { StoreShared(model, it) { model.storing = null } }
}
