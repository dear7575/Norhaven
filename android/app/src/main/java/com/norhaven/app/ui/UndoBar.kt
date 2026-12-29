package com.norhaven.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.norhaven.app.UNDO_MS
import com.norhaven.app.Undo
import kotlin.math.ceil

/** 删除后底部的提示：倒数结束就真正删除，点“撤销”放回来。 */
@Composable
fun BoxScope.UndoBar(undo: Undo?, bottom: Dp, onUndo: () -> Unit) {
    // 消失动画期间仍显示刚才的文字。
    var last by remember { mutableStateOf(undo) }
    if (undo != null) last = undo
    val shape = RoundedCornerShape(18.dp)
    AnimatedVisibility(
        undo != null,
        Modifier.align(Alignment.BottomCenter).aboveEdge().padding(start = 16.dp, end = 16.dp, bottom = bottom),
        enter = fadeIn(tween(140)) + slideInVertically(spring(0.8f, 500f)) { it / 2 },
        exit = fadeOut(tween(140)) + slideOutVertically(tween(160)) { it / 2 },
    ) {
        val shown = last ?: return@AnimatedVisibility
        val left = remember(shown) { Animatable(1f) }
        LaunchedEffect(shown) { left.animateTo(0f, tween(UNDO_MS.toInt(), easing = LinearEasing)) }
        val front = palette.toastText
        Row(
            Modifier.fillMaxWidth().softShadow(8.dp, shape).clip(shape).background(palette.toast).border(0.5.dp, front.copy(alpha = 0.14f), shape).heightIn(min = 50.dp).padding(start = 14.dp, end = 6.dp),
            Arrangement.spacedBy(11.dp), Alignment.CenterVertically,
        ) {
            Box(Modifier.size(24.dp).clearAndSetSemantics {}, Alignment.Center) {
                Canvas(Modifier.size(24.dp)) { drawArc(front, -90f, 360f * left.value, false, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round)) }
                Label("${ceil(left.value * UNDO_MS / 1000).toInt().coerceAtLeast(1)}", Type.tag.digits, color = front)
            }
            Label(shown.text, Type.buttonSmall, Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }, front)
            Box(Modifier.heightIn(min = 44.dp).clip(CircleShape).tap(onClick = onUndo).padding(horizontal = 12.dp), Alignment.Center) { Label("撤销", Type.button, color = front) }
        }
    }
}
