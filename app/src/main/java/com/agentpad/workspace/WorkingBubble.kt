package com.agentpad.workspace

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 「工作中」悬浮窗 + 前台服务。
 *
 * 自动继续开关打开后，每轮对话开始显示一个小胶囊「工作中」；点击它回到对应的
 * AI 对话界面。之所以做成前台服务而不是普通 View：Activity 切到后台后，普通
 * Activity 持有的 WindowManager 悬浮窗会随 Activity 一起停止绘制/被回收，只有
 * Service（TYPE_APPLICATION_OVERLAY）才能跨 App 常驻显示。
 *
 * 没有悬浮窗权限（Settings.canDrawOverlays）时不显示胶囊，但服务照常运行，
 * 只作为「这一轮在跑」的状态标记，不影响对话逻辑。
 *
 * ★ 两种状态（主人要求）：
 *   · 工作中   —— 淡蓝色胶囊，文字「工作中」；
 *   · 已结束   —— 淡紫色胶囊 + 旁边弹一个「当前工作已结束」提示（带 × 可关）。
 *                 × 只关提示，**胶囊不消失**，一直留着淡紫，直到下一轮开始
 *                 （start() 会切回淡蓝）或主人长按胶囊手动关掉。
 *   断流（上游不再吐数据）也走这条「已结束」通道，由 ChatActivity 的
 *   流式看门狗调用 finish()；数据恢复后会调 resume() 切回淡蓝。
 */
class WorkingBubble : Service() {

    companion object {
        const val EXTRA_SESSION_ID = "session_id"
        private const val ACTION_START = "com.agentpad.workspace.WORKING_BUBBLE_START"
        private const val ACTION_STOP = "com.agentpad.workspace.WORKING_BUBBLE_STOP"
        private const val ACTION_FINISH = "com.agentpad.workspace.WORKING_BUBBLE_FINISH"
        private const val ACTION_RESUME = "com.agentpad.workspace.WORKING_BUBBLE_RESUME"
        private const val CHANNEL_ID = "agent_working"

        /** 工作中：淡蓝色胶囊底色。 */
        private const val COLOR_WORKING = "#E65267E8"

        /** 已结束：淡紫色胶囊底色。 */
        private const val COLOR_FINISHED = "#E6A78BFA"

        /** 当前正在显示胶囊的会话 id；null = 没有显示 / 已结束。 */
        @Volatile
        var activeSessionId: String? = null
            private set

        /**
         * 已经「结束」但仍常驻显示的会话 id；null = 没有结束态胶囊。
         *
         * 单独一个字段的原因：activeSessionId 被 ChatFolders / SessionDrawer
         * 当作「这一轮还在跑」的守卫（结束前不许移动/删除会话）。胶囊变紫
         * 之后其实已经跑完了，必须让 activeSessionId 归 null，否则会话会被
         * 永久锁住、连删除都删不掉。
         */
        @Volatile
        var finishedSessionId: String? = null
            private set

        fun isShowing(sessionId: String): Boolean = activeSessionId == sessionId

        /** 是否处于「已结束」态（胶囊淡紫常驻）。 */
        fun isFinished(sessionId: String): Boolean = finishedSessionId == sessionId

        /** 开始「工作中」：切到别的 App 也一直在，直到 finish() / stop()。 */
        fun start(context: Context, sessionId: String) {
            if (activeSessionId == sessionId) return
            activeSessionId = sessionId
            finishedSessionId = null
            val i = Intent(context, WorkingBubble::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_SESSION_ID, sessionId)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(i)
                } else {
                    context.startService(i)
                }
            }
        }

        /** 彻底关掉胶囊并停掉服务（长按胶囊 / 需要清场时用）。 */
        fun stop(context: Context) {
            activeSessionId = null
            finishedSessionId = null
            val i = Intent(context, WorkingBubble::class.java).setAction(ACTION_STOP)
            runCatching { context.startService(i) }
        }

        /**
         * 结束「工作中」：**不移除**胶囊。
         *
         * 胶囊原地变淡紫、旁边弹「当前工作已结束」提示（× 只关提示）。
         * 这样主人切出去再回来，一眼就能看出「刚才那轮已经跑完了」，
         * 而不是胶囊突然消失、以为还在后台干活。
         */
        fun finish(context: Context, sessionId: String) {
            if (activeSessionId != sessionId) return
            activeSessionId = null
            finishedSessionId = sessionId
            val i = Intent(context, WorkingBubble::class.java)
                .setAction(ACTION_FINISH)
                .putExtra(EXTRA_SESSION_ID, sessionId)
            runCatching { context.startService(i) }
        }

        /**
         * 从「已结束」切回「工作中」（断流后数据又回来了的场景）。
         * 只对当前处于结束态的同一会话生效，不会凭空造一个胶囊。
         */
        fun resume(context: Context, sessionId: String) {
            if (finishedSessionId != sessionId) return
            activeSessionId = sessionId
            finishedSessionId = null
            val i = Intent(context, WorkingBubble::class.java)
                .setAction(ACTION_RESUME)
                .putExtra(EXTRA_SESSION_ID, sessionId)
            runCatching { context.startService(i) }
        }

        /**
         * 只结束指定会话的悬浮窗（其他会话的「工作中」不受影响）。
         * 用于「会话 A 收尾，但会话 B 还在后台跑」的场景。
         *
         * ⚠ 语义已从「移除胶囊」改成「胶囊变淡紫 + 结束提示」，见 [finish]。
         */
        fun stopIfShowing(context: Context, sessionId: String) {
            if (activeSessionId != sessionId) return
            finish(context, sessionId)
        }
    }

    private var windowManager: WindowManager? = null
    private var bubble: TextView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    /** 「当前工作已结束」提示条（胶囊旁边的小卡片，× 可关）。 */
    private var finishTip: View? = null
    private var finishTipParams: WindowManager.LayoutParams? = null
    /** 当前胶囊是不是「已结束」态（淡紫）。 */
    private var finished = false
    private var sessionId: String = ""
    private val overlayScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)
    override fun onCreate() {
        super.onCreate()
        overlayScope.launch {
            com.agentpad.workspace.screencontrol.ScreenControlManager.acting.collect { acting ->
                val hide = acting || com.agentpad.workspace.floating.AgentFloatingService.active
                bubble?.visibility = if (hide) View.INVISIBLE else View.VISIBLE
                finishTip?.visibility = if (hide) View.INVISIBLE else View.VISIBLE
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                hideFinishTip()
                hideBubble()
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_FINISH -> {
                // 只处理当前胶囊那个会话的结束信号，避免别的会话串味。
                val sid = intent.getStringExtra(EXTRA_SESSION_ID).orEmpty()
                if (sid.isNotBlank() && sessionId.isNotBlank() && sid != sessionId) return START_NOT_STICKY
                ensureForeground()
                markFinished(showTip = true)
            }
            ACTION_RESUME -> {
                ensureForeground()
                markWorking()
            }
            else -> {
                val sid = intent?.getStringExtra(EXTRA_SESSION_ID).orEmpty()
                if (sid.isNotBlank()) sessionId = sid
                if (sid.isNotBlank() && activeSessionId != sid) {
                    activeSessionId = sid
                }
                // 新一轮开始：一定是「工作中」态，提示条顺手收掉。
                finished = false
                hideFinishTip()
                ensureForeground()
                showBubble()
                applyVisualState()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        overlayScope.cancel()
        hideFinishTip()
        hideBubble()
        super.onDestroy()
    }

    // ---- 状态切换 ----
    /** 切到「工作中」：淡蓝 + 收掉结束提示。 */
    private fun markWorking() {
        finished = false
        applyVisualState()
        hideFinishTip()
        updateNotification("AI 工作中…")
    }

    /** 切到「已结束」：淡紫 + 弹提示条（胶囊保留）。 */
    private fun markFinished(showTip: Boolean) {
        finished = true
        applyVisualState()
        updateNotification("当前工作已结束")
        if (showTip) showFinishTip()
    }

    /** 按 [finished] 重新上色 / 改字。胶囊不存在时什么都不做（无悬浮窗权限）。 */
    private fun applyVisualState() {
        val tv = bubble ?: return
        tv.text = if (finished) "已结束" else "工作中"
        tv.background = GradientDrawable().apply {
            cornerRadius = dp(20).toFloat()
            setColor(Color.parseColor(if (finished) COLOR_FINISHED else COLOR_WORKING))
        }
    }

    // ---- 前台服务（否则 8.0+ 后台 Service 会被很快杀掉） ----
    private fun buildNotification(text: String): Notification =
        Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Workspace")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentIntent(
                android.app.PendingIntent.getActivity(
                    this, 0,
                    chatIntent(),
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) android.app.PendingIntent.FLAG_IMMUTABLE else 0,
                ),
            )
            .build()

    private fun ensureForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "运行状态", NotificationManager.IMPORTANCE_MIN).apply {
                        setShowBadge(false)
                        enableLights(false)
                        enableVibration(false)
                    },
                )
            }
            startForeground(0x5A17, buildNotification(if (finished) "当前工作已结束" else "AI 工作中…"))
        }
    }

    /** 前台通知文案跟着状态走（同一个 id，直接覆盖）。 */
    private fun updateNotification(text: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(0x5A17, buildNotification(text))
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION") stopForeground(true)
        }
    }

    private fun chatIntent(): Intent =
        Intent(this, ChatActivity::class.java)
            .putExtra("session_id", sessionId)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)

    // ---- 悬浮胶囊 ----
    private fun canOverlay(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) Settings.canDrawOverlays(this) else true

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        }

    private fun showBubble() {
        if (bubble != null) return
        if (com.agentpad.workspace.floating.AgentFloatingService.active) return
        if (!canOverlay()) return   // 无权限：静默跳过，只保留前台服务状态
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm
        val tv = TextView(this).apply {
            text = "工作中"
            textSize = 11f
            setTextColor(Color.WHITE)
            setPadding(dp(13), dp(6), dp(13), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(Color.parseColor(COLOR_WORKING))
            }
            elevation = dp(6).toFloat()
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(8)
            y = dp(120)
        }

        // 拖拽 + 点击：位移小于阈值才算点击（回到该 AI 对话界面）；长按关掉胶囊。
        var downX = 0f; var downY = 0f
        var startX = 0; var startY = 0
        var moved = false
        tv.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY
                    startX = lp.x; startY = lp.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - downX).roundToInt()
                    val dy = (e.rawY - downY).roundToInt()
                    if (abs(dx) > dp(6) || abs(dy) > dp(6)) moved = true
                    lp.x = startX - dx      // END gravity：x 向右为正、往左拖增大
                    lp.y = startY + dy
                    runCatching { wm.updateViewLayout(tv, lp) }
                    // 结束提示条跟着胶囊走，否则拖完就「飘」在别处。
                    finishTipParams?.let { tipLp ->
                        tipLp.x = lp.x
                        tipLp.y = lp.y + dp(34)
                        finishTip?.let { t -> runCatching { wm.updateViewLayout(t, tipLp) } }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!moved) {
                        // 长按（>600ms）＝主人要收掉这个常驻胶囊；短按仍是回对话。
                        if (e.eventTime - e.downTime > 600L) stop(this) else openChat()
                    }
                    true
                }
                else -> false
            }
        }

        runCatching {
            wm.addView(tv, lp)
            bubble = tv
            bubbleParams = lp
        }
    }

    private fun hideBubble() {
        hideFinishTip()
        val v = bubble ?: return
        bubble = null
        bubbleParams = null
        runCatching { windowManager?.removeView(v) }
    }

    // ---- 「当前工作已结束」提示条 ----
    private fun showFinishTip() {
        if (finishTip != null) return
        // 胶囊都没显示（无悬浮窗权限 / 正被别家悬浮窗接管）时，不单独弹提示条。
        if (bubble == null) return
        if (!canOverlay()) return
        val wm = windowManager ?: (getSystemService(Context.WINDOW_SERVICE) as WindowManager).also { windowManager = it }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(6), dp(4), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(Color.parseColor("#F2FFFFFF"))
                setStroke(dp(1), Color.parseColor("#33A78BFA"))
            }
            elevation = dp(6).toFloat()
        }
        val label = TextView(this).apply {
            text = "当前工作已结束"
            textSize = 11f
            setTextColor(Color.parseColor("#FF4B4B6A"))
        }
        val close = TextView(this).apply {
            text = "×"
            textSize = 16f
            setTextColor(Color.parseColor("#FF8A8AA3"))
            setPadding(dp(10), 0, dp(8), 0)
            // 只关提示条：胶囊保持淡紫常驻，这是主人明确要求的。
            setOnClickListener { hideFinishTip() }
        }
        row.addView(label)
        row.addView(close)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = bubbleParams?.x ?: dp(8)
            y = (bubbleParams?.y ?: dp(120)) + dp(34)
        }
        runCatching {
            wm.addView(row, lp)
            finishTip = row
            finishTipParams = lp
        }
    }

    private fun hideFinishTip() {
        val v = finishTip ?: return
        finishTip = null
        finishTipParams = null
        runCatching { windowManager?.removeView(v) }
    }

    private fun openChat() {
        // 只把对应的 AI 对话界面拉到前台，绝不取消悬浮窗——
        // 这一轮还在后台跑，胶囊要一直留着，直到本轮真正结束
        // （completeTurn/failTurn/中止 → 变淡紫 + 结束提示）才换状态。
        runCatching {
            startActivity(chatIntent())
        }
    }
}
