package com.agentpad.workspace.ui

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build

/**
 * 低端机型降级策略。
 *
 * ## 为什么需要
 *
 * 聊天页有几个「永远在跑」的渲染源，叠在一切之上：
 *
 *  1. **视频背景**（`VideoBackground` → `VideoView`）：独立 Surface，持续解码 + 合成。
 *     弹窗是一个新的 Dialog 窗口，它**不会**让背景停下来 —— 于是点开任何弹窗时，
 *     背景仍在全速解码，和弹窗的首次布局抢同一帧预算，表现就是「点一下卡一下」。
 *  2. **动画背景**（`AnimatedBackgroundView`）：持续重绘。
 *  3. **输入框渐变遮罩**（`drawWithCache`）：滚动时每帧重绘。
 *  4. **侧栏 scrim + panel 缩放**（`graphicsLayer`）：每帧重绘整个面板。
 *
 * 这些在旗舰机上无感，但在低端机（低内存 / 老系统 / 少核心）上就是卡顿的来源。
 * 本类只做判定，具体降级在各渲染点按 [isLowEnd] 分支处理 —— 不引入新依赖、不改交互。
 *
 * ## 判定口径
 *
 * 任一成立即视为低端：
 *
 *  - `ActivityManager.isLowRamDevice` —— 系统自己标记的内存受限设备；
 *  - `SDK_INT < 29` —— Android 10 以下，Compose 在这类机型上本身就更吃帧；
 *  - `availableProcessors() <= 4` —— 4 核及以下，解码线程和 UI 线程容易抢核。
 */
object PerfPolicy {

    /** 判定结果缓存：这些属性在进程生命周期内不会变。 */
    private var cached: Boolean? = null

    fun isLowEnd(context: Context): Boolean {
        cached?.let { return it }
        val app = context.applicationContext

        val lowRam = runCatching {
            (app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)
                ?.isLowRamDevice == true
        }.getOrDefault(false)

        val oldSdk = Build.VERSION.SDK_INT < 29
        // ⚠ 2026-12-05 十二改：原来 <=4 核就算低端，把大量 4 核中端机一并降级，
        //   结果「动态背景选了不显示」—— 低端分支只画纸面色，看起来就是没生效。
        //   收到 <=2 核，只留真正的低端设备。
        val fewCores = Runtime.getRuntime().availableProcessors() <= 2

        return (lowRam || oldSdk || fewCores).also { cached = it }
    }

    /**
     * 取视频首帧作为静态背景（低端机用）。
     *
     * 用 `MediaMetadataRetriever` 抽一帧就释放，不持有解码器、不建 Surface ——
     * 弹窗、滚动、键盘弹出都不会再有解码线程参与合成。
     *
     * @return 失败返回 null，调用方回退到纯纸面色
     */
    fun firstFrame(path: String): Bitmap? {
        if (path.isBlank()) return null
        val file = runCatching { java.io.File(path) }.getOrNull() ?: return null
        if (!file.isFile) return null
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            // 取 0.1s 处而不是 0s：很多视频第一帧是纯黑或花屏
            retriever.getFrameAtTime(100_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } catch (t: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }
}