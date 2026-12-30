package com.norhaven.app.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import com.norhaven.app.Tab
import kotlin.math.abs
import kotlin.math.sign
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/**
 * 底栏上的页面。左右滑动时跟手移到相邻的一页；[tabs] 为空时不能滑动。
 *
 * 点底栏切换时新页面淡入，并从切换方向轻轻滑入；旧页面立即移除，不会在动画期间被误触。
 */
@Composable
fun TabPages(tab: Tab, tabs: List<Tab>, modifier: Modifier, onTab: (Tab) -> Unit, content: @Composable (Tab) -> Unit) {
    var shown by remember { mutableStateOf(tab) }
    var side by remember { mutableIntStateOf(1) }
    val enter = remember { Animatable(1f) }
    // 当前页移动了几分之几个屏幕宽，左移为负；滑动时相邻的一页 beside 跟在旁边。
    val moved = remember { Animatable(0f) }
    var beside by remember { mutableStateOf<Tab?>(null) }
    val work = rememberCoroutineScope()
    val vibrate by rememberUpdatedState(rememberFeel())
    val choose by rememberUpdatedState(onTab)
    val all by rememberUpdatedState(tabs)

    LaunchedEffect(tab) {
        if (shown == tab) return@LaunchedEffect
        side = if (tab > shown) 1 else -1
        shown = tab
        beside = null
        moved.snapTo(0f)
        enter.snapTo(0f)
        enter.animateTo(1f, tween(220, easing = FastOutSlowInEasing))
    }

    /** 手指往 [way] 移动时露出的那一页，右移为正。 */
    fun next(way: Float): Tab? = all.indexOf(shown).takeIf { it >= 0 && way != 0f }?.let { all.getOrNull(it - way.sign.toInt()) }
    val drag = Modifier.pointerInput(Unit) {
        fun put(target: Float) {
            beside = next(target)
            work.launch(start = CoroutineStart.UNDISPATCHED) { moved.snapTo(if (beside == null) 0f else target.coerceIn(-1f, 1f)) }
        }
        dragSideways({ moved.value != 0f || next(it) != null }, {}, { put(moved.value + it / size.width) }) { speed ->
            val way = moved.value.sign
            val target = next(way)
            val go = target != null && (speed * way > 600f || (abs(moved.value) > 0.4f && speed * way > -300f))
            work.launch {
                moved.animateTo(if (go) way else 0f, spring(Spring.DampingRatioNoBouncy, Spring.StiffnessMediumLow, 0.002f), speed / size.width)
                if (go && target != null) {
                    // 相邻的一页直接成为当前页，不重新生成，也不再播放淡入。
                    shown = target
                    enter.snapTo(1f)
                    moved.snapTo(0f)
                    vibrate(Feel.TICK)
                    choose(target)
                }
                beside = null
            }
        }
    }
    Box(modifier.then(if (tabs.size > 1) drag else Modifier)) {
        listOfNotNull(tab, beside.takeIf { it != tab }).forEach { page ->
            key(page) {
                Box(
                    Modifier.fillMaxSize().graphicsLayer {
                        if (page == shown) {
                            alpha = enter.value
                            translationX = ((1f - enter.value) * 0.045f * side + moved.value) * size.width
                        } else {
                            alpha = if (page == beside) 1f else 0f
                            translationX = (moved.value - moved.value.sign) * size.width
                        }
                    },
                ) { content(page) }
            }
        }
    }
}
