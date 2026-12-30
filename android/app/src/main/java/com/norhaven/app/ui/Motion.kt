package com.norhaven.app.ui

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 推入页面的进度：0 为在屏幕右侧外，1 为完全展开。 */
typealias PushMotion = Animatable<Float, AnimationVector1D>

@Composable
fun rememberPush(open: Boolean): PushMotion = remember { Animatable(if (open) 1f else 0f) }

/** 上层页面推入时，下层随之左移一小段。 */
fun Modifier.beneath(vararg pushes: PushMotion) = graphicsLayer {
    translationX = -size.width * 0.16f * pushes.maxOf { it.value }
}

/** 从右侧推入的整页；手指从屏幕边缘返回时页面跟手移动。上面还盖着别的页面时 [backEnabled] 传 false。 */
@Composable
fun PushLayer(open: Boolean, push: PushMotion, onBack: () -> Unit, modifier: Modifier = Modifier, backEnabled: Boolean = true, content: @Composable () -> Unit) {
    val work = rememberCoroutineScope()
    var mounted by remember { mutableStateOf(open) }
    LaunchedEffect(open) {
        if (open) mounted = true
        push.animateTo(if (open) 1f else 0f, spring(1f, 420f, 0.001f))
        if (!open) mounted = false
    }
    PredictiveBackHandler(open && backEnabled) { events ->
        try {
            events.collect { push.snapTo(1f - it.progress * 0.4f) }
            onBack()
        } catch (cancelled: CancellationException) {
            work.launch { push.animateTo(1f) }
            throw cancelled
        }
    }
    if (!open && !mounted) return
    // 整层拦住点击，空白处不会点到下面的邮件；关闭动画期间本层也不再响应。
    Box(Modifier.fillMaxSize().drawBehind { drawRect(Color.Black, alpha = 0.16f * push.value) }.pointerInput(Unit) { detectTapGestures {} })
    Box(modifier.fillMaxSize().graphicsLayer { translationX = size.width * (1f - push.value) }.pointerInput(Unit) { detectTapGestures {} }) { content() }
    if (!open) Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures {} })
}

/** [whole] 为真时，滑过半行松手就直接执行，只用在能撤销的操作上。 */
class SwipeAction(val icon: ImageVector, val text: String, val back: Color, val front: Color, val feel: Feel, val whole: Boolean = false, val run: () -> Unit)

/** 当前露出操作按钮的那一行；整个 App 同时只展开一行。 */
val LocalOpenRow = compositionLocalOf<MutableState<Any?>> { error("缺少 LocalOpenRow") }

/** 列表滚动时收起已展开的行。 */
@Composable
fun CloseRowOnScroll(list: LazyListState) {
    val open = LocalOpenRow.current
    LaunchedEffect(list.isScrollInProgress) { if (list.isScrollInProgress) open.value = null }
}

/**
 * 左右滑动露出操作按钮，松手后停住，点按钮才执行；能撤销的操作滑过半行就直接执行。
 *
 * [right] 为右滑露出，[left] 为左滑露出；没有操作的方向不拦截，留给整页切换。
 */
@Composable
fun SwipeRow(key: Any, right: SwipeAction?, left: SwipeAction?, modifier: Modifier = Modifier, content: @Composable (opened: Boolean, close: () -> Unit) -> Unit) {
    val vibrate by rememberUpdatedState(rememberFeel())
    val work = rememberCoroutineScope()
    val open = LocalOpenRow.current
    val place = remember(key) { Animatable(0f) }
    val button = with(LocalDensity.current) { 74.dp.toPx() }
    val rightAction by rememberUpdatedState(right)
    val leftAction by rememberUpdatedState(left)
    // 已经滑过半行、正在移出屏幕。
    var leaving by remember(key) { mutableStateOf(false) }
    val settle = spring<Float>(Spring.DampingRatioNoBouncy, Spring.StiffnessMedium)
    val mine = open.value == key

    fun close() {
        if (open.value == key) open.value = null
        work.launch { place.animateTo(0f, settle) }
    }
    LaunchedEffect(mine) { if (!mine && !leaving && place.value != 0f) place.animateTo(0f, settle) }

    fun actionAt(x: Float) = if (x > 0) rightAction else if (x < 0) leftAction else null
    val drag = Modifier.pointerInput(key) {
        var reached = false
        var armed = false
        fun move(amount: Float) {
            val action = actionAt(place.value).takeIf { place.value != 0f } ?: actionAt(amount)
            val whole = action?.whole == true
            // 不能直接执行的，超出按钮宽度后越拉越沉。
            val heavy = !whole && abs(place.value) >= button && amount.sign == place.value.sign
            fun limit(one: SwipeAction?) = if (one == null) 0f else if (one.whole) size.width.toFloat() else button * 1.27f
            val target = (place.value + if (heavy) amount * 0.25f else amount).coerceIn(-limit(leftAction), limit(rightAction))
            val far = abs(target) >= button * 0.4f
            val past = whole && abs(target) >= size.width * 0.5f
            if (far && !reached || past != armed) vibrate(Feel.REACH)
            if (far || abs(target) < button * 0.25f) reached = far
            armed = past
            // 立即执行，避免同一帧里的多次位移互相覆盖。
            work.launch(start = CoroutineStart.UNDISPATCHED) { place.snapTo(target) }
        }

        fun stop(speed: Float) {
            val side = place.value.sign
            val outward = speed * side
            val action = actionAt(side)
            if (armed && action != null && outward >= -350f) {
                leaving = true
                if (open.value == key) open.value = null
                vibrate(action.feel)
                work.launch {
                    place.animateTo(side * size.width, spring(Spring.DampingRatioNoBouncy, Spring.StiffnessMediumLow, 1f), speed)
                    action.run()
                    // 没能执行时这一行还在，过一会儿放回原位。
                    delay(400)
                    leaving = false
                    place.animateTo(0f, settle)
                }
                return
            }
            val stay = side != 0f && (outward > 550f || (outward >= -350f && abs(place.value) >= button * 0.4f))
            if (stay) open.value = key else if (open.value == key) open.value = null
            work.launch { place.animateTo(if (stay) side * button else 0f, settle) }
        }
        dragSideways({ !leaving && (place.value != 0f || actionAt(it) != null) }, {
            reached = abs(place.value) >= button * 0.4f
            armed = false
            if (open.value != key) open.value = null
        }, ::move, ::stop)
    }

    val moved by remember(key) { derivedStateOf { place.value.sign } }
    Box(modifier.fillMaxWidth().clipToBounds().then(if (right == null && left == null) Modifier else drag)) {
        val action = if (moved > 0) right else if (moved < 0) left else null
        if (action != null) {
            Box(Modifier.matchParentSize().background(action.back))
            Column(
                Modifier.matchParentSize().wrapContentWidth(if (moved > 0) Alignment.Start else Alignment.End).width(74.dp).fillMaxHeight()
                    .tap(feel = action.feel) {
                        close()
                        action.run()
                    },
                verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Glyph(action.icon, 18.dp, tint = action.front)
                Label(action.text, Type.tag, color = action.front)
            }
        }
        Box(Modifier.offset { IntOffset(place.value.roundToInt(), 0) }.background(if (moved != 0f) palette.card else Color.Transparent)) { content(mine || moved != 0f, ::close) }
    }
}

/** 左右拖动；[accept] 收到方向（右为正），返回假时不拦截，外层还能接着处理。松手时 [onStop] 收到速度。 */
suspend fun PointerInputScope.dragSideways(accept: (Float) -> Boolean, onStart: () -> Unit, onMove: (Float) -> Unit, onStop: (Float) -> Unit) = awaitEachGesture {
    val down = awaitFirstDown(requireUnconsumed = false)
    var over = 0f
    val first = awaitHorizontalTouchSlopOrCancellation(down.id) { change, amount ->
        // 刚好滑到判定距离时 amount 是 0，方向要看手指总共移动了多少。
        if (accept(change.position.x - down.position.x)) {
            change.consume()
            over = amount
        }
    } ?: return@awaitEachGesture
    val speed = VelocityTracker()
    speed.addPosition(down.uptimeMillis, down.position)
    speed.addPosition(first.uptimeMillis, first.position)
    onStart()
    onMove(over)
    val done = horizontalDrag(first.id) {
        speed.addPosition(it.uptimeMillis, it.position)
        onMove(it.positionChange().x)
        it.consume()
    }
    onStop(if (done) speed.calculateVelocity().x else 0f)
}

/** 手指在底部栏上左右滑动时逐格切换。 */
fun Modifier.scrub(count: Int, current: () -> Int, onMove: (Int) -> Unit) = pointerInput(count) {
    var x = 0f
    detectHorizontalDragGestures(onDragStart = { x = it.x }) { change, amount ->
        change.consume()
        x += amount
        val index = (x / (size.width / count) - 0.5f).roundToInt().coerceIn(0, count - 1)
        if (index != current()) onMove(index)
    }
}
