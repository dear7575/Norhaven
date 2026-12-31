package com.norhaven.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.norhaven.app.AppModel
import com.norhaven.app.data.spaced
import com.norhaven.app.tile.TileKind

private fun iconOf(kind: TileKind) = when (kind) {
    TileKind.CODE -> Glyph.Key
    TileKind.SERVERS -> Glyph.Server
    TileKind.WRITE -> Glyph.Edit
    TileKind.PAUSE -> Glyph.BellOff
}

private fun hueOf(kind: TileKind) = when (kind) {
    TileKind.CODE -> Hue.AMBER
    TileKind.SERVERS -> Hue.GREEN
    TileKind.WRITE -> Hue.BLUE
    TileKind.PAUSE -> Hue.GRAY
}

/** 手机下拉栏里的按钮；安卓 13 以上能直接添加，更早的写明怎样自己加。 */
@Composable
internal fun TilePage(model: AppModel, onBack: () -> Unit) {
    val context = LocalContext.current
    PageFrame("下拉栏按钮", onBack) {
        block(14.dp) {
            Group(note = (if (TileKind.canAdd) "也可以自己加：" else "") + "从屏幕顶部往下拉，点编辑，把 Norhaven 的按钮拖上去。锁屏时不显示内容，要先解锁。") {
                TileKind.entries.filter { it.usable(model.store.kinds) }.forEachIndexed { index, kind ->
                    if (index > 0) Divider(60.dp)
                    CardRow(kind.label, kind.note, { IconTile(iconOf(kind), hueOf(kind), 34.dp) }) {
                        if (TileKind.canAdd) AppButton("添加", compact = true, description = spaced("添加", kind.label)) { kind.add(context) { if (it) model.show(spaced("已添加", kind.label)) } }
                    }
                }
            }
        }
    }
}
