package com.norhaven.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.norhaven.app.AppModel
import com.norhaven.app.widget.WidgetKind
import com.norhaven.app.widget.Widgets

/** 桌面组件：添加到桌面，以及是否隐藏内容。 */
@Composable
internal fun WidgetPage(model: AppModel, onBack: () -> Unit) = PageFrame("桌面组件", onBack) {
    block(14.dp) {
        val context = LocalContext.current
        val direct = remember { Widgets.canAdd(context) }
        val manual = "长按桌面空白处，打开组件列表，找到 Norhaven。"
        Group("添加到桌面", "只列出你添加了的模块。" + if (direct) "点“添加”没有反应时，$manual" else manual) {
            model.widgets.forEachIndexed { index, kind ->
                if (index > 0) Divider(54.dp)
                CardRow(kind.label, "${kind.note} · ${kind.size}", {
                    if (kind == WidgetKind.BOARD) BrandMark(28.dp)
                    else Box(Modifier.size(28.dp), Alignment.Center) { Icon(painterResource(kind.icon), null, Modifier.size(20.dp), Color.Unspecified) }
                }) {
                    if (direct) AppButton("添加", compact = true, description = "添加${kind.label}组件") {
                        if (!Widgets.add(context, kind)) model.show("桌面没有同意，请从组件列表里添加")
                    }
                }
            }
        }
    }
    block { Group(note = "打开后邮件和续费只显示数量，点开 App 再看。") { SwitchRow("隐藏内容", model.widgetPrivate, Glyph.Eye) { model.hideWidgets(it) } } }
}
