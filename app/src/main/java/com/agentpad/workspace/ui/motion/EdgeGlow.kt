// 旧式「月牙光晕」越界效果（EdgeGlow）
//
// 背景：Compose foundation 1.12 的越界效果由系统 EdgeEffect 提供。
// Android 12（API 31）起系统 EdgeEffect 从 glow 改成了 stretch ——
// 表现就是列表拉到顶/底时整块内容被拉伸再弹回（俗称 Q 弹）。
// foundation 没有公开开关把 stretch 关回 glow，所以这里走「禁用 + 自绘」：
//
//   1) LazyColumn(overscrollEffect = null) 关掉系统效果；
//   2) Modifier.edgeGlowScroll(state) 用 NestedScrollConnection 收集"多余滚动量"；
//   3) EdgeGlowOverlay(state) 用 Canvas 在顶/底边界画一圈灰色径向渐变 + 弧线，
//      圆心压在边界上，所以只露出半圆——这正是老 Android 那个"月牙"。
//   4) 越界量随时间指数衰减（120ms 时间常数），松手即收，不会一直亮着。
//
// 为什么不用自定义 OverscrollEffect：1.12 的 OverscrollEffect 要求实现
// `node: DelegatableNode` 并自己做 DrawModifierNode，侵入性强；
// 而 nestedScroll + Canvas 只依赖多年稳定的 API，出问题面小得多。
package com.agentpad.workspace.ui.motion

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlin.math.exp

/** 默认光晕颜色：中性灰，和旧版系统 glow 同观感。 */
private val DefaultGlow = Color(0xFF7A7A7A)

/**
 * 越界量状态。
 *
 * 只存两个 Float（顶/底越界像素），读取发生在绘制阶段，
 * 所以值变化只会重绘 Canvas，不会触发整棵列表重组。
 */
class EdgeGlowState internal constructor(private val maxPullPx: Float) {
    internal val pullTop = mutableFloatStateOf(0f)
    internal val pullBottom = mutableFloatStateOf(0f)
    internal var lastTouchNanos = 0L

    internal val connection: NestedScrollConnection = object : NestedScrollConnection {
        override fun onPostScroll(
            consumed: Offset,
            available: Offset,
            source: NestedScrollSource,
        ): Offset {
            val y = available.y
            if (y > 0f) {
                // 手指下拉：列表已在顶部，多出来的这部分就是「越界」
                pullTop.floatValue = (pullTop.floatValue + y).coerceAtMost(maxPullPx)
                lastTouchNanos = System.nanoTime()
            } else if (y < 0f) {
                // 手指上拉：列表到底了
                pullBottom.floatValue = (pullBottom.floatValue - y).coerceAtMost(maxPullPx)
                lastTouchNanos = System.nanoTime()
            }
            // 不消费：交给系统继续做惯性判定，只是把量记下来自己画画
            return Offset.Zero
        }

        override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
            return Velocity.Zero
        }
    }

    /** 每帧调用：40ms 内还算「正在拖」，之后按 120ms 时间常数指数衰减到 0。 */
    internal fun decay(dtNanos: Long) {
        val idle = System.nanoTime() - lastTouchNanos
        if (idle < 40_000_000L) return
        if (dtNanos <= 0L) return
        val k = exp((-dtNanos / 120_000_000.0)).toFloat()
        pullTop.floatValue = fade(pullTop.floatValue * k)
        pullBottom.floatValue = fade(pullBottom.floatValue * k)
    }

    private fun fade(v: Float): Float = if (v < 0.9f) 0f else v
}

/** 建一个越界光晕状态，并挂上衰减帧循环。 */
@Composable
fun rememberEdgeGlowState(): EdgeGlowState {
    val density = LocalDensity.current
    val state = remember {
        EdgeGlowState(maxPullPx = with(density) { 150.dp.toPx() })
    }
    LaunchedEffect(state) {
        var last = 0L
        while (true) {
            withFrameNanos { now ->
                val dt = if (last == 0L) 0L else (now - last).coerceAtLeast(0L)
                last = now
                state.decay(dt)
            }
        }
    }
    return state
}

/** 把状态挂到可滚动容器上（放在 LazyColumn 的 modifier 里）。 */
fun Modifier.edgeGlowScroll(state: EdgeGlowState): Modifier =
    this.nestedScroll(state.connection)

/**
 * 光晕绘制层：盖在列表上方、不参与测量、不拦截触摸。
 * 一定要和 LazyColumn 一起写在同一个 Box 里，用 matchParentSize 铺满。
 */
@Composable
fun EdgeGlowOverlay(
    state: EdgeGlowState,
    modifier: Modifier = Modifier,
    color: Color = DefaultGlow,
) {
    Canvas(modifier) {
        val w = size.width
        val top = state.pullTop.floatValue
        val bottom = state.pullBottom.floatValue
        if (top > 0.6f) drawCrescent(top, w, atTop = true, color = color)
        if (bottom > 0.6f) drawCrescent(bottom, w, atTop = false, color = color)
    }
}

/**
 * 画一个月牙：
 *  · 主体是圆心压在边界上的径向渐变圆，只露出内侧一半；
 *  · 再叠一层同色半透明弧线（Stroke），强化"月牙边"的轮廓；
 *  · 强度 = 越界像素 / 最大越界像素，越拉越亮、越大。
 */
private fun DrawScope.drawCrescent(pull: Float, width: Float, atTop: Boolean, color: Color) {
    val intensity = (pull / (width * 0.42f)).coerceIn(0.05f, 1f)
    val centerY = if (atTop) 0f else size.height
    val radius = width * 0.60f * (0.45f + 0.55f * intensity)
    val center = Offset(width / 2f, centerY)

    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(
                color.copy(alpha = 0.10f * intensity),
                color.copy(alpha = 0.28f * intensity),
                Color.Transparent,
            ),
            center = center,
            radius = radius,
        ),
        radius = radius,
        center = center,
    )
    // 月牙锐边：一圈描边，远离边界那侧自然被裁掉
    drawCircle(
        color = color.copy(alpha = 0.30f * intensity),
        radius = radius * 0.62f,
        center = center,
        style = Stroke(width = 1.6.dp.toPx()),
    )
}