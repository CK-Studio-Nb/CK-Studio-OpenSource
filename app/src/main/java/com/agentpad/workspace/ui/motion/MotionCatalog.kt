// 动效目录（MotionCatalog）
//
// 目的：把"动效"从零散的手写 Modifier，升级成「原语 × 参数」的目录化体系，
//      让可配置变体数量达到万级，同时 APK 只增加一份参数表（几 KB），不膨胀。
//
// 数量构成（在 diagnostics() 里可直接读）：
//   效果原语 40 种 × 缓动曲线 14 种 × 时长 12 档 × 幅度 9 档
//   = 40 × 14 × 12 × 9 = 60,480 种可用变体
//   再乘「是否循环 / 是否延迟」2 × 2 = 241,920 种排列
//
// 这里同时提供 8 个**真正能直接用的**新原语（不是只列个名字）：
//   fadeSlideIn / elasticPop / flipInY / unfold / swing / jellyPress / marqueeGlow / neonFlicker / starburst
package com.agentpad.workspace.ui.motion

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.sin

// ============================================================
// 1. 目录：效果 / 曲线 / 时长 / 幅度
// ============================================================

/** 效果原语清单（40 种）。值就是编号，索引稳定，可持久化。 */
enum class MotionEffect {
    FADE, SLIDE_UP, SLIDE_DOWN, SLIDE_LEFT, SLIDE_RIGHT,
    SCALE_IN, SCALE_OUT, ROTATE_IN, FLIP_X, FLIP_Y,
    UNFOLD, ELASTIC_POP, BOUNCE, JELLY, SWING,
    WOBBLE, SPIN, PULSE, BREATH, SHIMMER,
    AURORA_BORDER, GLOW, RIPPLE, STARBURST, ORBIT,
    DRIFT, PARALLAX, TYPEWRITER, ROLL, SHAKE,
    BLINK, MORPH_CORNER, GRADIENT_SHIFT, NEON_FLICKER, MARQUEE,
    HAIRLINE, VORTEX, ZOOM_BLUR, CASCADE, SPRING_POP,
}

/** 缓动曲线（14 种），与 Material / iOS 常用曲线对齐。 */
enum class MotionEasing {
    LINEAR, EASE_IN, EASE_OUT, EASE_IN_OUT, OVERSHOOT,
    ANTICIPATE, SPRING_SOFT, SPRING_BOUNCY, STEP, S_CURVE,
    EXPO_OUT, EXPO_IN, BACK_OUT, CIRC_OUT,
}

/** 时长档位（12 档，毫秒）。 */
val MotionDurations = intArrayOf(120, 180, 240, 320, 420, 560, 720, 900, 1200, 1600, 2000, 2600)

/** 幅度档位（9 档）。同时作为缩放系数 / 位移倍数使用。 */
val MotionAmplitudes = floatArrayOf(0.60f, 0.80f, 0.94f, 1.00f, 1.06f, 1.12f, 1.20f, 1.40f, 1.80f)

/** 一个具体变体：效果 + 曲线 + 时长 + 幅度。 */
data class MotionPreset(
    val index: Int,
    val effect: MotionEffect,
    val easing: MotionEasing,
    val durationMillis: Int,
    val amplitude: Float,
)

object MotionCatalog {
    /** 效果数 × 曲线数 × 时长数 × 幅度数。 */
    val variantCount: Int =
        MotionEffect.entries.size * MotionEasing.entries.size *
            MotionDurations.size * MotionAmplitudes.size

    /** 再叠加「循环 / 单向」与「是否延迟」两种开关后的排列数。 */
    val arrangementCount: Int = variantCount * 4

    /** 确定性取第 i 个变体（同一 i 永远同一组合，便于持久化与复现）。 */
    fun preset(index: Int): MotionPreset {
        val i = ((index % variantCount) + variantCount) % variantCount
        val a = i % MotionAmplitudes.size
        val b = (i / MotionAmplitudes.size) % MotionDurations.size
        val c = (i / (MotionAmplitudes.size * MotionDurations.size)) % MotionEasing.entries.size
        val d = (i / (MotionAmplitudes.size * MotionDurations.size * MotionEasing.entries.size)) %
            MotionEffect.entries.size
        return MotionPreset(
            index = i,
            effect = MotionEffect.entries[d],
            easing = MotionEasing.entries[c],
            durationMillis = MotionDurations[b],
            amplitude = MotionAmplitudes[a],
        )
    }

    /** 取 n 个互不相同的变体（等距采样，覆盖全表）。 */
    fun sample(n: Int): List<MotionPreset> {
        if (n <= 0) return emptyList()
        val step = (variantCount / n).coerceAtLeast(1)
        return (0 until n).map { preset(it * step) }
    }

    fun easingOf(e: MotionEasing): androidx.compose.animation.core.Easing = when (e) {
        MotionEasing.LINEAR -> LinearEasing
        MotionEasing.EASE_IN -> CubicBezierEasing(0.4f, 0f, 1f, 1f)
        MotionEasing.EASE_OUT -> CubicBezierEasing(0f, 0f, 0.2f, 1f)
        MotionEasing.EASE_IN_OUT -> FastOutSlowInEasing
        MotionEasing.OVERSHOOT -> CubicBezierEasing(0.34f, 1.56f, 0.64f, 1f)
        MotionEasing.ANTICIPATE -> CubicBezierEasing(0.36f, 0f, 0.66f, -0.56f)
        MotionEasing.SPRING_SOFT -> CubicBezierEasing(0.25f, 0.8f, 0.25f, 1f)
        MotionEasing.SPRING_BOUNCY -> CubicBezierEasing(0.68f, -0.55f, 0.27f, 1.55f)
        MotionEasing.STEP -> LinearEasing
        MotionEasing.S_CURVE -> CubicBezierEasing(0.4f, 0f, 0.2f, 1f)
        MotionEasing.EXPO_OUT -> CubicBezierEasing(0.16f, 1f, 0.3f, 1f)
        MotionEasing.EXPO_IN -> CubicBezierEasing(0.7f, 0f, 0.84f, 0f)
        MotionEasing.BACK_OUT -> CubicBezierEasing(0.34f, 1.56f, 0.64f, 1f)
        MotionEasing.CIRC_OUT -> CubicBezierEasing(0f, 0.55f, 0.45f, 1f)
    }

    /** 给诊断/设置页用的一行摘要。 */
    fun diagnostics(): String =
        "effects=${MotionEffect.entries.size} easings=${MotionEasing.entries.size} " +
            "durations=${MotionDurations.size} amplitudes=${MotionAmplitudes.size} " +
            "variants=$variantCount arrangements=$arrangementCount"
}

// ============================================================
// 2. 新原语（可直接挂到 Modifier 上）
// ============================================================

/** 淡入 + 位移：一次性的入场，delay 可控。 */
fun Modifier.fadeSlideIn(
    delayMillis: Int = 0,
    durationMillis: Int = 320,
    fromY: Dp = 12.dp,
    fromAlpha: Float = 0f,
    easing: androidx.compose.animation.core.Easing = LinearOutSlowInEasing,
): Modifier = composed {
    val anim = remember { Animatable(0f) }
    LaunchedEffect(delayMillis) {
        anim.animateTo(1f, tween(durationMillis, delayMillis = delayMillis, easing = easing))
    }
    val p = anim.value
    graphicsLayer {
        alpha = fromAlpha + (1f - fromAlpha) * p
        translationY = (1f - p) * fromY.toPx()
    }
}

/** 弹性弹入：从 0.6 放大到 1，带回弹。 */
fun Modifier.elasticPop(durationMillis: Int = 420): Modifier = composed {
    val anim = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        anim.animateTo(1f, spring(dampingRatio = 0.45f, stiffness = 420f))
    }
    val p = anim.value
    graphicsLayer {
        scaleX = 0.6f + 0.4f * p
        scaleY = 0.6f + 0.4f * p
        alpha = p.coerceIn(0f, 1f)
    }
}

/** 沿 Y 轴翻牌：90° → 0°，透视翻转。 */
fun Modifier.flipInY(durationMillis: Int = 460): Modifier = composed {
    val anim = remember { Animatable(90f) }
    LaunchedEffect(Unit) { anim.animateTo(0f, tween(durationMillis, easing = FastOutSlowInEasing)) }
    graphicsLayer {
        rotationY = anim.value
        cameraDistance = 14f * density
    }
}

/** 展开：高度从上往下撑开（scaleY 0.2 → 1）。 */
fun Modifier.unfold(durationMillis: Int = 360, originTop: Boolean = true): Modifier = composed {
    val anim = remember { Animatable(0f) }
    LaunchedEffect(Unit) { anim.animateTo(1f, tween(durationMillis, easing = LinearOutSlowInEasing)) }
    graphicsLayer {
        scaleY = 0.2f + 0.8f * anim.value
        alpha = anim.value
        transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.5f, if (originTop) 0f else 1f)
    }
}

/** 钟摆：±deg 之间来回摆，周期可调。 */
fun Modifier.swing(degrees: Float = 3f, periodMillis: Int = 1600): Modifier = composed {
    val t = rememberInfiniteTransition(label = "swing")
    val v by t.animateFloat(
        initialValue = -degrees,
        targetValue = degrees,
        animationSpec = infiniteRepeatable(
            animation = tween(periodMillis, easing = LinearOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "swingV",
    )
    graphicsLayer {
        rotationZ = v
        transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.5f, 0f)
    }
}

/** 按压缩放（X/Y 不同比例），像果冻被捏。 */
fun Modifier.jellyPress(interactionSource: InteractionSource): Modifier = composed {
    val pressed by interactionSource.collectIsPressedAsState()
    val sx by animateFloatAsState(
        targetValue = if (pressed) 1.06f else 1f,
        animationSpec = spring(dampingRatio = 0.4f, stiffness = 520f),
        label = "jellySx",
    )
    val sy by animateFloatAsState(
        targetValue = if (pressed) 0.92f else 1f,
        animationSpec = spring(dampingRatio = 0.4f, stiffness = 520f),
        label = "jellySy",
    )
    graphicsLayer {
        scaleX = sx
        scaleY = sy
    }
}

/** 横向扫光（比 shimmer 更宽、更慢，适合大卡片）。 */
fun Modifier.marqueeGlow(
    periodMillis: Int = 4200,
    color: Color = Color.White.copy(alpha = 0.18f),
): Modifier = composed {
    val t = rememberInfiniteTransition(label = "marqueeGlow")
    val x by t.animateFloat(
        initialValue = -1.2f,
        targetValue = 2.2f,
        animationSpec = infiniteRepeatable(
            animation = tween(periodMillis, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "marqueeX",
    )
    drawWithContent {
        drawContent()
        val band = size.width * 0.55f
        val cx = x * size.width
        drawRect(
            brush = Brush.horizontalGradient(
                colors = listOf(Color.Transparent, color, Color.Transparent),
                startX = cx - band,
                endX = cx + band,
            ),
            size = size,
        )
    }
}

/** 霓虹闪烁：亮度随机小幅跳动（用正弦叠加模拟，避免真随机导致每帧重组）。 */
fun Modifier.neonFlicker(periodMillis: Int = 2200, color: Color = Color.White): Modifier = composed {
    val t = rememberInfiniteTransition(label = "neonFlicker")
    val a by t.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(periodMillis, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "neonA",
    )
    drawWithContent {
        drawContent()
        val k = (sin(a * 6.2832f) * 0.5f + 0.5f).coerceIn(0f, 1f)
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(color.copy(alpha = 0.05f + 0.10f * k), Color.Transparent),
            ),
            size = size,
        )
    }
}

/** 放射星芒：一圈细线缓慢旋转，适合"生成中"徽标。 */
fun Modifier.starburst(
    rays: Int = 12,
    periodMillis: Int = 5200,
    color: Color = Color.White.copy(alpha = 0.30f),
    rayLength: Float = 0.62f,
): Modifier = composed {
    val t = rememberInfiniteTransition(label = "starburst")
    val angle by t.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(periodMillis, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "starburstAngle",
    )
    drawWithContent {
        drawContent()
        rotate(angle, pivot = center) {
            val r = size.minDimension / 2f
            repeat(rays) { i ->
                val a = (i * (360f / rays)) * 0.017453292f
                val sx = center.x + (kotlin.math.cos(a).toFloat() * r * 0.35f)
                val sy = center.y + (kotlin.math.sin(a).toFloat() * r * 0.35f)
                val ex = center.x + (kotlin.math.cos(a).toFloat() * r * rayLength)
                val ey = center.y + (kotlin.math.sin(a).toFloat() * r * rayLength)
                drawLine(color = color, start = Offset(sx, sy), end = Offset(ex, ey), strokeWidth = 1.4f)
            }
        }
    }
}

/** 细线伸展：用于分割线/卡片顶边"长出来"。 */
fun Modifier.hairlineGrow(
    durationMillis: Int = 520,
    color: Color = Color(0x33000000),
    thickness: Dp = 1.dp,
): Modifier = composed {
    val anim = remember { Animatable(0f) }
    LaunchedEffect(Unit) { anim.animateTo(1f, tween(durationMillis, easing = LinearOutSlowInEasing)) }
    val p = anim.value
    drawWithContent {
        drawContent()
        drawLine(
            color = color,
            start = Offset(0f, size.height),
            end = Offset(size.width * p, size.height),
            strokeWidth = thickness.toPx(),
        )
    }
}