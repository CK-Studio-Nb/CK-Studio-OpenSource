// 全页横滑返回手势（SwipeBack）
//
// 需求：页面任意位置横向拖动即可返回上一页，不必点左上角返回箭头。
//
// 与其它手势的共存规则：
//   · 必须「水平位移明显大于垂直位移」（1.6 倍）才判定为横滑，
//     否则纵向列表滚动、长按选择都不会被误抢；
//   · 判定成立后才 consume 事件，之前一律放行，列表滚动零影响；
//   · 松手时位移超过屏宽阈值（默认 22%）才真正返回，避免轻扫误退。
//
// 说明：这是应用内实现，不依赖系统「手势导航 / 预测性返回」，
//      因此在任何 ROM、任何导航模式下表现一致。
package com.agentpad.workspace.ui.motion

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlin.math.abs

/**
 * 横滑返回。
 *
 * @param onBack            触发返回（一般是 Activity.finish / popBackStack）
 * @param thresholdFraction 松手触发阈值，占屏宽比例，默认 0.22
 * @param bothDirections    true = 左右都能触发；false = 只认右滑（系统习惯）
 */
fun Modifier.swipeBackToDismiss(
    onBack: () -> Unit,
    thresholdFraction: Float = 0.22f,
    bothDirections: Boolean = true,
): Modifier = composed {
    val density = LocalDensity.current
    val screenWidthPx = with(density) {
        LocalConfiguration.current.screenWidthDp.dp.toPx()
    }
    val threshold = screenWidthPx * thresholdFraction
    val back by rememberUpdatedState(onBack)

    pointerInput(threshold, bothDirections) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            var dx = 0f
            var dy = 0f
            var horizontal = false
            var blocked = false
            var pressed = true
            var lastId = down.id

            while (pressed) {
                val event = awaitPointerEvent()
                val ch = event.changes.firstOrNull { it.id == lastId }
                if (ch == null) {
                    pressed = false
                    break
                }
                val d = ch.positionChange()
                dx += d.x
                dy += d.y

                // 水平占优才接管：纵向滚动、长按都原样放行
                if (!horizontal && abs(dx) > 24f && abs(dx) > abs(dy) * 1.6f) {
                    horizontal = true
                }
                // 只认右滑时，一旦发现是左滑就整段放弃，不再消费
                if (horizontal && !bothDirections && dx < 0f) {
                    blocked = true
                }
                if (horizontal && !blocked) {
                    ch.consume()
                }
                pressed = ch.pressed
                lastId = ch.id
            }

            if (!blocked && horizontal && abs(dx) >= threshold) {
                back()
            }
        }
    }
}

/** 诊断用：把阈值换算成 dp 文案（设置页 / 日志可显示）。 */
@Composable
fun swipeBackThresholdLabel(thresholdFraction: Float = 0.22f): String {
    val widthDp = LocalConfiguration.current.screenWidthDp
    return "${(widthDp * thresholdFraction).toInt()}dp"
}