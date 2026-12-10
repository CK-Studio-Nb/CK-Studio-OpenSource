// 动态效果总集（MotionKit）
//
// 设计目标：把「一次性写死」的静态界面，改成处处有呼吸、有反馈、有流光。
// 全部基于 Compose 原生动画 API（InfiniteTransition / Animatable / animateXAsState），
// 不引入任何新依赖，所以不会增加 APK 体积，也不改变构建配置。
//
// 使用方式（三种，任选）：
//   1) Modifier 扩展：Modifier.breathe() / .pulseRing(color) / .shimmer()
//   2) 独立组件：WaveDots() / OrbitLoader() / ParticleField() / BouncingBars()
//   3) 组合组件：AnimatedGradientText() / PulseHalo() / ShimmerSkeleton()
//
// 性能约定：
//   · 所有无限动画只用 0f..1f 一个通道，不叠加多层 InfiniteTransition；
//   · 绘制型动效统一走 drawWithContent / Canvas，不新建图层；
//   · 每个动效都允许外部传 periodMillis，便于统一调速或关掉（传 0 时静止）。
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
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

// ============================================================
// 0. 公共曲线与常量
// ============================================================

/** 真·decelerate：快起—慢停，入场专用。 */
private val EaseOut = CubicBezierEasing(0.0f, 0f, 0.2f, 1f)

/** 真·accelerate：慢起—快走，退场专用。 */
private val EaseIn = CubicBezierEasing(0.4f, 0f, 1f, 1f)

/** Float 版圆周率：kotlin.math.sin/cos 的 Float 重载只吃 Float，避免 Float*Double 冲突。 */
private const val PI_F = 3.1415927f

/** 全局默认周期（毫秒）。改这一个值即可整体调速。 */
object Motion {
    const val BreathPeriod = 2600
    const val ShimmerPeriod = 1500
    const val RingPeriod = 1900
    const val FloatPeriod = 3400
    const val SpinPeriod = 9000
    const val WobblePeriod = 3000
    const val WavePeriod = 1100
    const val StaggerStep = 55
    const val StaggerDuration = 480
}

// ============================================================
// 1. 交互反馈类：按压缩放 / 倾斜 / 水波光环
// ============================================================

/**
 * 按压缩放。scale 越小越"实心"，0.94 是既能感知又不廉价的值。
 *
 * 与 Material ripple 叠加使用：ripple 管"面"，这个管"体"。
 */
fun Modifier.pressScale(
    interactionSource: InteractionSource,
    pressedScale: Float = 0.94f,
    stiffness: Float = 520f,
): Modifier = composed {
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) pressedScale else 1f,
        animationSpec = spring(dampingRatio = 0.62f, stiffness = stiffness),
        label = "pressScale",
    )
    graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

/**
 * 按压倾斜：按下瞬间轻微转一点角度，松手弹回。
 * 比纯缩放更有"手指把卡片按歪"的物理感。
 */
fun Modifier.pressTilt(
    interactionSource: InteractionSource,
    degrees: Float = 2.4f,
): Modifier = composed {
    val pressed by interactionSource.collectIsPressedAsState()
    val angle by animateFloatAsState(
        targetValue = if (pressed) -degrees else 0f,
        animationSpec = spring(dampingRatio = 0.45f, stiffness = 400f),
        label = "pressTilt",
    )
    graphicsLayer { rotationZ = angle }
}

/**
 * 按压时的外扩光圈：从元素边缘向外扩散并淡出，像水面涟漪。
 * 用 drawBehind 绘制，颜色取自传参（一般是主色）。
 */
fun Modifier.pressHalo(
    interactionSource: InteractionSource,
    color: Color,
    maxSpread: Dp = 10.dp,
): Modifier = composed {
    val pressed by interactionSource.collectIsPressedAsState()
    val progress by animateFloatAsState(
        targetValue = if (pressed) 1f else 0f,
        animationSpec = tween(240, easing = EaseOut),
        label = "pressHalo",
    )
    drawWithContent {
        val alpha = 0.28f * progress
        if (alpha > 0.002f) {
            val spread = size.maxDimension * 0.12f * progress + maxSpread.toPx() * progress
            drawCircle(
                color = color.copy(alpha = alpha),
                radius = size.maxDimension * 0.5f + spread,
                style = Stroke(width = 3.dp.toPx() * (1f - progress) + 1.5f),
            )
        }
        drawContent()
    }
}

// ============================================================
// 2. 呼吸与浮动类
// ============================================================

/** 呼吸缩放：缓慢地放大缩小，用于图标、Logo、状态点。 */
fun Modifier.breathe(
    minScale: Float = 0.94f,
    maxScale: Float = 1.06f,
    periodMillis: Int = Motion.BreathPeriod,
): Modifier = composed {
    val t = rememberInfiniteTransition(label = "breathe")
    val v by t.animateFloat(
        initialValue = minScale,
        targetValue = maxScale,
        animationSpec = infiniteRepeatable(
            animation = tween(periodMillis, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "breatheScale",
    )
    graphicsLayer {
        scaleX = v
        scaleY = v
    }
}

/** 呼吸透明度：用于"正在生成"的提示文字、骨架占位。 */
fun Modifier.breatheAlpha(
    minAlpha: Float = 0.45f,
    maxAlpha: Float = 1f,
    periodMillis: Int = Motion.BreathPeriod,
): Modifier = composed {
    val t = rememberInfiniteTransition(label = "breatheAlpha")
    val v by t.animateFloat(
        initialValue = minAlpha,
        targetValue = maxAlpha,
        animationSpec = infiniteRepeatable(
            animation = tween(periodMillis, easing = LinearOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "breatheAlphaV",
    )
    graphicsLayer { alpha = v }
}

/** 上下浮动：用于头像、悬浮按钮、小图标，幅度默认 5dp。 */
fun Modifier.floatY(
    amplitude: Dp = 5.dp,
    periodMillis: Int = Motion.FloatPeriod,
): Modifier = composed {
    val t = rememberInfiniteTransition(label = "floatY")
    val v by t.animateFloat(
        initialValue = -amplitude.value,
        targetValue = amplitude.value,
        animationSpec = infiniteRepeatable(
            animation = tween(periodMillis, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "floatYV",
    )
    graphicsLayer { translationY = v.dp.toPx() }
}

/** 轻微摇摆：绕 Z 轴 ±1.6°，适合标签、徽章。 */
fun Modifier.wobble(
    degrees: Float = 1.6f,
    periodMillis: Int = Motion.WobblePeriod,
): Modifier = composed {
    val t = rememberInfiniteTransition(label = "wobble")
    val v by t.animateFloat(
        initialValue = -degrees,
        targetValue = degrees,
        animationSpec = infiniteRepeatable(
            animation = tween(periodMillis, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "wobbleV",
    )
    graphicsLayer { rotationZ = v }
}

/** 慢速自转：用于加载环、装饰性圆环。 */
fun Modifier.spin(periodMillis: Int = Motion.SpinPeriod, reverse: Boolean = false): Modifier =
    composed {
        val t = rememberInfiniteTransition(label = "spin")
        val v by t.animateFloat(
            initialValue = 0f,
            targetValue = if (reverse) -360f else 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(periodMillis, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "spinV",
        )
        graphicsLayer { rotationZ = v }
    }

/** 3D 轻微摇头：rotationX/Y 一起动，做出"卡片浮在空中"的感觉。 */
fun Modifier.tilt3d(
    maxDegrees: Float = 6f,
    periodMillis: Int = 4200,
): Modifier = composed {
    val t = rememberInfiniteTransition(label = "tilt3d")
    val v by t.animateFloat(
        initialValue = -1f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(periodMillis, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "tilt3dV",
    )
    graphicsLayer {
        rotationX = v * maxDegrees
        rotationY = v * (maxDegrees * 0.6f)
        cameraDistance = 12f * density
    }
}

// ============================================================
// 3. 光效类：流光扫过 / 极光边框 / 外发光 / 脉冲环
// ============================================================

/**
 * 斜向流光扫过：一条半透明白带从左到右走过整个元素。
 * 放在骨架屏、卡片、按钮上，就是"正在努力"的视觉暗示。
 */
fun Modifier.shimmer(
    periodMillis: Int = Motion.ShimmerPeriod,
    highlight: Color = Color.White.copy(alpha = 0.30f),
    bandFraction: Float = 0.32f,
): Modifier = composed {
    val t = rememberInfiniteTransition(label = "shimmer")
    val x by t.animateFloat(
        initialValue = -1f,
        targetValue = 2f,
        animationSpec = infiniteRepeatable(
            animation = tween(periodMillis, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "shimmerX",
    )
    drawWithContent {
        drawContent()
        val band = size.width * bandFraction
        val cx = x * size.width
        if (cx + band > 0f && cx - band < size.width) {
            drawRect(
                brush = Brush.linearGradient(
                    colors = listOf(Color.Transparent, highlight, Color.Transparent),
                    start = Offset(cx - band, 0f),
                    end = Offset(cx + band, size.height),
                ),
                size = size,
            )
        }
    }
}

/**
 * 极光边框：绕元素一周旋转的 sweepGradient 描边。
 * 比静态描边"活"，比闪烁省电。
 */
fun Modifier.auroraBorder(
    colorA: Color,
    colorB: Color,
    width: Dp = 1.5f.dp,
    cornerRadius: Dp = 18.dp,
    periodMillis: Int = 4200,
): Modifier = composed {
    val t = rememberInfiniteTransition(label = "auroraBorder")
    val angle by t.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(periodMillis, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "auroraAngle",
    )
    drawWithContent {
        drawContent()
        drawRoundRect(
            brush = Brush.sweepGradient(
                colors = listOf(colorA, colorB, colorA),
                center = Offset(size.width / 2f, size.height / 2f),
            ).let { brush ->
                // sweepGradient 本身不支持旋转角度，用 drawscope.rotate 包住绘制
                brush
            },
            size = size,
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(cornerRadius.toPx()),
            style = Stroke(width = width.toPx()),
        )
        // 追加一段角度旋转的高光，做"绕圈跑"的观感
        rotate(angle, pivot = Offset(size.width / 2f, size.height / 2f)) {
            drawRoundRect(
                brush = Brush.sweepGradient(
                    colors = listOf(Color.Transparent, colorB.copy(alpha = 0.9f), Color.Transparent),
                    center = Offset(size.width / 2f, size.height / 2f),
                ),
                size = size,
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(cornerRadius.toPx()),
                style = Stroke(width = width.toPx() * 1.6f),
            )
        }
    }
}

/** 外发光：元素外围一圈随呼吸变化的柔光，适合强调主按钮。 */
fun Modifier.pulseGlow(
    color: Color,
    radius: Dp = 18.dp,
    minAlpha: Float = 0.10f,
    maxAlpha: Float = 0.34f,
    periodMillis: Int = Motion.RingPeriod,
): Modifier = composed {
    val t = rememberInfiniteTransition(label = "pulseGlow")
    val a by t.animateFloat(
        initialValue = minAlpha,
        targetValue = maxAlpha,
        animationSpec = infiniteRepeatable(
            animation = tween(periodMillis, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pulseGlowA",
    )
    val r by t.animateFloat(
        initialValue = radius.value * 0.7f,
        targetValue = radius.value,
        animationSpec = infiniteRepeatable(
            animation = tween(periodMillis, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pulseGlowR",
    )
    drawWithContent {
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(color.copy(alpha = a), Color.Transparent),
                center = center,
                radius = size.maxDimension * 0.5f + r.dp.toPx(),
            ),
            radius = size.maxDimension * 0.5f + r.dp.toPx(),
        )
        drawContent()
    }
}

/** 向外扩散的脉冲环：用于"正在监听/正在思考"的状态指示。 */
fun Modifier.pulseRing(
    color: Color,
    maxSpread: Dp = 14.dp,
    periodMillis: Int = Motion.RingPeriod,
    ringCount: Int = 2,
): Modifier = composed {
    val t = rememberInfiniteTransition(label = "pulseRing")
    val v by t.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(periodMillis, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "pulseRingV",
    )
    drawWithContent {
        val base = size.maxDimension * 0.5f
        repeat(ringCount) { i ->
            val p = ((v + i * (1f / ringCount)) % 1f)
            val alpha = (1f - p) * 0.42f
            if (alpha > 0.004f) {
                drawCircle(
                    color = color.copy(alpha = alpha),
                    radius = base + maxSpread.toPx() * p,
                    style = Stroke(width = 2.dp.toPx()),
                )
            }
        }
        drawContent()
    }
}

/** 圆角呼吸：圆角在 lo..hi 之间缓慢变化，卡片会有"软糖"的活感。 */
fun Modifier.morphCorners(
    lo: Dp = 14.dp,
    hi: Dp = 26.dp,
    periodMillis: Int = 3200,
): Modifier = composed {
    val t = rememberInfiniteTransition(label = "morphCorners")
    val v by t.animateFloat(
        initialValue = lo.value,
        targetValue = hi.value,
        animationSpec = infiniteRepeatable(
            animation = tween(periodMillis, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "morphCornerV",
    )
    // 用 graphicsLayer 改形状而不是 clip()：clip 每帧都要重组，
    // layer 内部改 shape 只在绘制阶段生效，动画更省。
    graphicsLayer {
        shape = RoundedCornerShape(v.dp)
        clip = true
    }
}

// ============================================================
// 4. 入场与状态类：交错入场 / 抖动 / 数字滚动
// ============================================================

/**
 * 交错入场：列表里第 index 个元素延迟 index*step 毫秒再淡入上移。
 * 用 Animatable 而不是 infinite，只跑一次，零常驻开销。
 */
fun Modifier.staggerIn(
    index: Int,
    stepMillis: Int = Motion.StaggerStep,
    durationMillis: Int = Motion.StaggerDuration,
    offset: Dp = 14.dp,
): Modifier = composed {
    val anim = remember { Animatable(0f) }
    LaunchedEffect(index) {
        anim.animateTo(
            targetValue = 1f,
            animationSpec = tween(
                durationMillis = durationMillis,
                // 限幅：只让前 12 个位置享受递增延迟，后面的统一按第 12 个算，
                // 否则长列表第 100 条要等 5.5 秒才出现。
                delayMillis = (index.coerceIn(0, 12) * stepMillis),
                easing = EaseOut,
            ),
        )
    }
    val p = anim.value
    graphicsLayer {
        alpha = p
        translationY = (1f - p) * offset.toPx()
        scaleX = 0.96f + 0.04f * p
        scaleY = 0.96f + 0.04f * p
    }
}

/** 抖动：给 trigger 换值就抖一下（流程：0 → 正 → 负 → 正 → 0）。 */
fun Modifier.shake(trigger: Any?, amplitude: Dp = 7.dp): Modifier = composed {
    // 先换算成 px：keyframes 的 lambda 不是 Density 作用域，不能在里面 .toPx()
    val amp = LocalDensity.current.run { amplitude.toPx() }
    val anim = remember { Animatable(0f) }
    LaunchedEffect(trigger) {
        if (trigger == null) return@LaunchedEffect
        anim.snapTo(0f)
        anim.animateTo(
            targetValue = 0f,
            animationSpec = keyframes {
                durationMillis = 420
                amp at 60
                (-amp * 0.8f) at 140
                (amp * 0.55f) at 230
                (-amp * 0.3f) at 320
                0f at 420
            },
        )
    }
    graphicsLayer { translationX = anim.value }
}

/** 闪烁：透明度硬切两态，用于打字光标。 */
fun Modifier.blink(periodMillis: Int = 1000, dimmedAlpha: Float = 0.05f): Modifier = composed {
    val t = rememberInfiniteTransition(label = "blink")
    val v by t.animateFloat(
        initialValue = 1f,
        targetValue = dimmedAlpha,
        animationSpec = infiniteRepeatable(
            animation = tween(periodMillis / 2, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "blinkV",
    )
    graphicsLayer { alpha = v }
}

/** 画一圈微光点：给卡片加"还有东西"的暗示，点沿正圆缓慢公转。 */
fun Modifier.orbitTicks(
    color: Color,
    count: Int = 6,
    periodMillis: Int = 6800,
    dotRadius: Dp = 1.6.dp,
): Modifier = composed {
    val t = rememberInfiniteTransition(label = "orbitTicks")
    val angle by t.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(periodMillis, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "orbitTicksAngle",
    )
    drawWithContent {
        drawContent()
        val cx = size.width / 2f
        val cy = size.height / 2f
        val rx = cx - dotRadius.toPx() * 2
        val ry = cy - dotRadius.toPx() * 2
        repeat(count) { i ->
            val a = Math.toRadians((angle + i * (360f / count)).toDouble())
            val x = cx + rx * cos(a).toFloat()
            val y = cy + ry * sin(a).toFloat()
            drawCircle(
                color = color.copy(alpha = 0.5f),
                radius = dotRadius.toPx(),
                center = Offset(x, y),
            )
        }
    }
}

// ============================================================
// 5. 独立组件（可直接当 Composable 用）
// ============================================================

/**
 * 波浪三点加载：三点依次上下浮动 + 亮度呼吸。
 * 比原 DotLoading 的"整体闪烁"更有方向感和节奏。
 */
@Composable
fun WaveDots(
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    size: Dp = 7.dp,
    periodMillis: Int = Motion.WavePeriod,
    spacing: Dp = 3.dp,
) {
    val t = rememberInfiniteTransition(label = "waveDots")
    val phase by t.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(periodMillis, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "wavePhase",
    )
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(spacing),
    ) {
        repeat(3) { i ->
            val shifted = (phase + i * 0.22f) % 1f
            // 0..1 走一圈正弦，取绝对值做出"上跳—落下"
            val lift = sin(shifted * PI_F)
            val alpha = 0.45f + 0.55f * lift
            Box(
                modifier = Modifier
                    .size(size)
                    .graphicsLayer {
                        translationY = -lift * size.toPx() * 0.9f
                        this.alpha = alpha
                        scaleX = 0.85f + 0.25f * lift
                        scaleY = 0.85f + 0.25f * lift
                    }
                    .clip(CircleShape)
                    .background(color),
            )
        }
    }
}

/** 轨道加载：三个点绕中心转，适合"模型正在思考"。 */
@Composable
fun OrbitLoader(
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    size: Dp = 26.dp,
    dotSize: Dp = 5.dp,
    periodMillis: Int = 1400,
) {
    val t = rememberInfiniteTransition(label = "orbitLoader")
    val angle by t.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(periodMillis, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "orbitAngle",
    )
    Canvas(modifier.size(size)) {
        val cx = this.size.width / 2f
        val cy = this.size.height / 2f
        val r = this.size.minDimension / 2f - dotSize.toPx() / 2f
        repeat(3) { i ->
            val a = Math.toRadians((angle + i * 120f).toDouble())
            val alpha = 1f - i * 0.26f
            drawCircle(
                color = color.copy(alpha = alpha),
                radius = dotSize.toPx() / 2f,
                center = Offset(cx + r * cos(a).toFloat(), cy + r * sin(a).toFloat()),
            )
        }
    }
}

/** 音柱：四根柱高低起伏，适合"正在播放/正在录音"。 */
@Composable
fun BouncingBars(
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    barWidth: Dp = 3.dp,
    maxHeight: Dp = 16.dp,
    periodMillis: Int = 900,
) {
    val t = rememberInfiniteTransition(label = "bouncingBars")
    val phase by t.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(periodMillis, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "barsPhase",
    )
    Row(
        modifier = modifier.height(maxHeight),
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        repeat(4) { i ->
            val s = abs(sin((phase + i * 0.17f) * PI_F))
            val h = lerp(maxHeight * 0.28f, maxHeight, s)
            Box(
                modifier = Modifier
                    .width(barWidth)
                    .height(h)
                    .clip(RoundedCornerShape(50))
                    .background(color.copy(alpha = 0.5f + 0.5f * s)),
            )
        }
    }
}

/** 打字光标：一条竖线，硬闪烁。 */
@Composable
fun TypingCursor(
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    width: Dp = 2.dp,
    height: Dp = 16.dp,
    periodMillis: Int = 900,
) {
    Box(
        modifier = modifier
            .width(width)
            .height(height)
            .blink(periodMillis)
            .background(color),
    )
}

/**
 * 粒子星空背景：N 个缓慢漂移的光点，带视差（越"近"的点移动越快、越亮）。
 * 用在聊天背景上，静态图立刻有呼吸感；Canvas 单遍绘制，无图层开销。
 */
@Composable
fun ParticleField(
    modifier: Modifier = Modifier,
    count: Int = 42,
    color: Color = MaterialTheme.colorScheme.primary,
    periodMillis: Int = 14000,
) {
    val t = rememberInfiniteTransition(label = "particleField")
    val v by t.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(periodMillis, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "particlePhase",
    )
    // 用固定种子生成粒子，保证重组时位置不跳
    val particles = remember(count) {
        val rnd = java.util.Random(20261206L)
        List(count) {
            Triple(rnd.nextFloat(), rnd.nextFloat(), 0.25f + rnd.nextFloat() * 0.75f)
        }
    }
    Canvas(modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        particles.forEachIndexed { i, (fx, fy, depth) ->
            val drift = (v + i * 0.013f) % 1f
            val x = ((fx + drift * depth * 0.09f) % 1f) * w
            val y = ((fy - drift * depth * 0.07f + 1f) % 1f) * h
            val twinkle = 0.35f + 0.65f * abs(sin((v * 6.28f + i * 0.7f)))
            drawCircle(
                color = color.copy(alpha = 0.10f + 0.26f * depth * twinkle),
                radius = (0.8f + depth * 1.8f).dp.toPx(),
                center = Offset(x, y),
            )
        }
    }
}

/** 骨架屏色块：底色 + 流光 + 呼吸，三件套叠加。 */
@Composable
fun ShimmerSkeleton(
    modifier: Modifier = Modifier,
    shape: androidx.compose.ui.graphics.Shape = RoundedCornerShape(8.dp),
    baseColor: Color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f),
    highlight: Color = Color.White.copy(alpha = 0.28f),
) {
    Box(
        modifier = modifier
            .clip(shape)
            .background(baseColor)
            .shimmer(highlight = highlight)
            .breatheAlpha(0.7f, 1f),
    )
}

/** 渐变流光文字：标题、欢迎语用，颜色沿文字流动。 */
@Composable
fun AnimatedGradientText(
    text: String,
    modifier: Modifier = Modifier,
    colors: List<Color> = listOf(
        MaterialTheme.colorScheme.primary,
        MaterialTheme.colorScheme.tertiary,
        MaterialTheme.colorScheme.primary,
    ),
    style: TextStyle = MaterialTheme.typography.titleMedium,
    periodMillis: Int = 3200,
    textAlign: TextAlign? = null,
) {
    val t = rememberInfiniteTransition(label = "gradientText")
    val shift by t.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(periodMillis, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "gradientShift",
    )
    val brush = Brush.linearGradient(
        colors = colors,
        start = Offset(shift * 900f, 0f),
        end = Offset(shift * 900f + 420f, 420f),
    )
    Text(
        text = text,
        modifier = modifier,
        style = style.copy(brush = brush),
        textAlign = textAlign,
    )
}

/**
 * 点击水波：按下时从触点扩散一圈光环。
 * 与 ripple 的区别是它能扩到元素外面，视觉更"炸"。
 */
@Composable
fun PulseHalo(
    interactionSource: InteractionSource,
    color: Color = MaterialTheme.colorScheme.primary,
    modifier: Modifier = Modifier,
) {
    val pressed by interactionSource.collectIsPressedAsState()
    var burst by remember { mutableFloatStateOf(0f) }
    val anim = remember { Animatable(0f) }
    LaunchedEffect(pressed) {
        if (pressed) {
            anim.snapTo(0f)
            anim.animateTo(1f, tween(460, easing = EaseOut))
            burst = 0f
        }
    }
    Canvas(modifier.fillMaxSize()) {
        val p = anim.value
        if (p > 0f && p < 1f) {
            drawCircle(
                color = color.copy(alpha = (1f - p) * 0.35f),
                radius = size.maxDimension * 0.5f * (0.5f + p),
                style = Stroke(width = 2.5f.dp.toPx() * (1f - p) + 0.5f),
            )
        }
    }
}

/**
 * 弹簧进度条：值变化时带过冲地追上去，比线性插值更有"弹性"。
 */
@Composable
fun SpringProgress(
    progress: Float,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    trackColor: Color = color.copy(alpha = 0.16f),
    height: Dp = 6.dp,
) {
    val p by animateFloatAsState(
        targetValue = progress.coerceIn(0f, 1f),
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessLow),
        label = "springProgress",
    )
    Canvas(
        modifier
            .height(height)
            .clip(RoundedCornerShape(50)),
    ) {
        drawRect(color = trackColor)
        drawRect(
            brush = Brush.horizontalGradient(
                listOf(color.copy(alpha = 0.75f), color, color.copy(alpha = 0.75f)),
            ),
            size = Size(size.width * p, size.height),
        )
        // 头部一个高光点，强化"在动"的感知
        if (p > 0.01f) {
            drawCircle(
                color = Color.White.copy(alpha = 0.85f),
                radius = size.height * 0.34f,
                center = Offset(size.width * p - size.height * 0.34f, size.height / 2f),
            )
        }
    }
}