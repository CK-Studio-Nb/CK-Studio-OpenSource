package com.agentpad.workspace

import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import androidx.compose.ui.graphics.toArgb
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import com.agentpad.workspace.ui.motion.fadeSlideIn
import com.agentpad.workspace.ui.motion.swipeBackToDismiss
import androidx.compose.ui.unit.sp
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import com.agentpad.workspace.ui.AgentChatMessages
import com.agentpad.workspace.ui.AgentComposer
import com.agentpad.workspace.ai.ReasoningLevel
import com.agentpad.workspace.ai.ToolCall
import com.agentpad.workspace.ai.ToolResult
import com.agentpad.workspace.ai.AskUserHub
import com.agentpad.workspace.ai.ToolProtocol
import androidx.activity.OnBackPressedCallback
import com.agentpad.workspace.ai.PlanStore
import com.agentpad.workspace.ai.ToolRegistry
import com.agentpad.workspace.ai.BrowserSession
import com.agentpad.workspace.data.ChatStore
import com.agentpad.workspace.databinding.ActivityChatBinding
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject
class ChatActivity : ComponentActivity(), com.agentpad.workspace.ai.BrowserSlotProvider, com.agentpad.workspace.floating.FloatingSessionHub.Host {
    override fun floatingBusy(): Boolean = busy
    override fun floatingSend(text: String): Boolean {
        if (busy || isFinishing || isDestroyed || text.isBlank() || !::attachments.isInitialized) return false
        if (attachments.current().isNotEmpty()) return false
        ChatStore.append(this, session.id, "user", text.trim())
        syncSessionFromStore()
        userPagedBack = false
        windowStartIndex = -1
        return startTurn() != null
    }
    override fun floatingStop() { abortActiveRequests() }
    private fun openFloatingChat() {
        closeSidebar()
        if (com.agentpad.workspace.floating.AgentFloatingService.open(this, session.id)) moveTaskToBack(true)
    }


    override fun onDestroy() {
        if (::session.isInitialized && openChats[session.id]?.get() === this) openChats.remove(session.id)
        if (::session.isInitialized) com.agentpad.workspace.floating.FloatingSessionHub.detach(this, session.id, this)
        if (contextCompressionRunning) cancelContextCompression()
        // 清掉流式节流的挂起回调，避免 Activity 销毁后 Handler 还持有引用
        runCatching { streamRefreshHandler.removeCallbacks(streamRefreshRunnable) }
        streamRefreshPending = false
        // 断流看门狗同样要摘掉，否则 Handler 会一直持有本 Activity
        endStreamWatch()
        // 清掉浏览器层的状态回调（它持有本 Activity 的引用）
        runCatching { BrowserSession.onUiStateChanged = null }
        // ⚠ 不在这里 destroy 浏览器会话：用户可能只是旋转屏幕/返回后台，
        // 重建后 WebView 还要搬回新的 slot 继续用。真正的销毁在 finish() 时。
        if (isFinishing) runCatching { BrowserSession.destroy() }
        super.onDestroy()
    }

    // ================= AI 浏览器接管层 =================
    //
    // 设计：WebView 由 BrowserSession 创建后永远挂在 ai_browser_layer 里，
    // 从不 removeView、从不换父容器 —— 这是「网页状态不变」的唯一保证。
    // 用户看不看得见，完全靠 z 序：把 chat_content 或 ai_browser_layer
    // 哪个 bringToFront 而已。

    /** 顶栏 + 进度条的实时刷新。必须在主线程。 */
    fun refreshBrowserChrome() {
        if (!::binding.isInitialized) return
        val st = BrowserSession.state()
        binding.aiBrowserTitle.text = st.title.ifBlank {
            if (st.url.isNotBlank()) st.url else "网页"
        }
        binding.aiBrowserSubtitle.text = when {
            st.loading -> "加载中…"
            st.handed -> BrowserSession.handoffReasonText().ifBlank { "请手动完成页面上的操作" }
            else -> st.url.ifBlank { "—" }
        }
        val p = BrowserSession.progressPercent()
        binding.aiBrowserProgress.visibility = if (st.loading && p in 1..99) {
            android.view.View.VISIBLE
        } else {
            android.view.View.GONE
        }
        if (p in 0..100) binding.aiBrowserProgress.progress = p
    }

    /**
     * 把浏览器层提到最前，交给用户。
     *
     * 只改 z 序，不动 WebView 本身 —— 页面状态（验证码进度、滚动位置、
     * 已填表单）完全保持原样。
     */
    fun openBrowserForUser(reason: String) {
        if (!::binding.isInitialized) return
        // 首次接管时把 WebView 挂进 slot（只挂一次，之后永远不动）
        if (!BrowserSession.isAlive) {
            BrowserSession.attach(binding.aiBrowserSlot)
        }
        BrowserSession.markHandedToUser(reason)
        BrowserSession.onUiStateChanged = { runOnUiThread { refreshBrowserChrome() } }
        binding.aiBrowserLayer.visibility = android.view.View.VISIBLE
        binding.aiBrowserLayer.bringToFront()
        refreshBrowserChrome()
    }

    /** 用户点「交给 AI」：退回聊天界面，控制权还给 AI。 */
    fun handBrowserBackToAgent() {
        if (!::binding.isInitialized) return
        BrowserSession.markReturnedToAgent()
        binding.aiBrowserLayer.visibility = android.view.View.GONE
        binding.chatContent.bringToFront()
        // 让 AI 侧立刻感知到（工具轮询里会消费这个标志）
        toastShort("已交给 AI 继续处理")
    }

    /** 用户点「✕」：退出接管界面，控制权也还给 AI（但不算「已处理完」）。 */
    fun closeBrowserForUser() {
        if (!::binding.isInitialized) return
        BrowserSession.markReturnedToAgent()
        binding.aiBrowserLayer.visibility = android.view.View.GONE
        binding.chatContent.bringToFront()
    }

    /** 绑定接管层顶栏的三个按钮。onCreate 里调一次。 */
    private fun bindBrowserLayer() {
        binding.aiBrowserClose.setOnClickListener { closeBrowserForUser() }
        binding.aiBrowserHandback.setOnClickListener { handBrowserBackToAgent() }
        // 接管界面优先消费返回键：先退回聊天，而不是直接退出 Activity。
        // 用 addCallback 而不是 onBackPressed（ComponentActivity 已废弃后者）。
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (::binding.isInitialized &&
                    binding.aiBrowserLayer.visibility == android.view.View.VISIBLE
                ) {
                    closeBrowserForUser()
                } else if (sessionDrawerVisible.value) {
                    sessionDrawerVisible.value = false
                } else if (sidebarVisible.value) {
                    if (sidebarPlanView.value) sidebarPlanView.value = false else closeSidebar()
                } else if (!com.agentpad.workspace.ui.ThemeStore.legacyUi.value) {
                    moveTaskToBack(true)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun toastShort(msg: String) {
        runCatching { android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show() }
    }

    // ---- BrowserSlotProvider 实现 ----

    /** 把 WebView 挂到 slot（幂等）。由 BrowserTools 在 browser_open 时调用。 */
    override fun ensureBrowserAttached(): Boolean {
        if (!::binding.isInitialized) return false
        return runCatching {
            if (!BrowserSession.isAlive) BrowserSession.attach(binding.aiBrowserSlot)
            BrowserSession.onUiStateChanged = { runOnUiThread { refreshBrowserChrome() } }
            true
        }.getOrDefault(false)
    }

    /**
     * 弹窗问用户是否接手页面。
     *
     * 刻意做成「先问再切」：直接抢走界面太粗暴，用户可能正在看别的消息。
     */
    override fun askUserToTakeOver(reason: String, onResult: (Boolean) -> Unit) {
        if (!::binding.isInitialized || isFinishing) { onResult(false); return }
        runCatching {
            // 项目没有 appcompat 依赖，用系统原生 AlertDialog
            android.app.AlertDialog.Builder(this)
                .setTitle("需要你手动处理一下")
                .setMessage(reason)
                .setPositiveButton("接手页面") { _, _ ->
                    openBrowserForUser(reason)
                    onResult(true)
                }
                .setNegativeButton("让 AI 自己想办法") { _, _ -> onResult(false) }
                .setCancelable(false)
                .show()
        }.onFailure { onResult(false) }
    }


    private fun openDeliveredFile(rawPath: String) {
        val raw = rawPath.trim().trim('`', '"', '\'', ' ')
        val workspace = sessionWorkspace
        val candidates = ArrayList<java.io.File>()
        fun add(f: java.io.File?) { if (f != null) candidates.add(f) }

        when {
            // 旧别名兼容：2026-11 之前沙箱把工作区挂在 /workspace，老会话/老脚本可能还带这个前缀
            raw.startsWith("/workspace/") -> add(java.io.File(workspace, raw.removePrefix("/workspace/")))
            // 沙箱内 /tmp/xxx 通常是相对工作区的临时产物 → 先按工作区解析
            raw.startsWith("/tmp/") -> {
                add(java.io.File(workspace, raw.removePrefix("/tmp/")))
                add(java.io.File(workspace, raw.substringAfterLast('/')))
            }
            raw.startsWith("/sdcard/") -> add(java.io.File(raw.replaceFirst("/sdcard", "/storage/emulated/0")))
            raw.startsWith("/storage/") -> add(java.io.File(raw))
            raw.startsWith("/") -> {
                add(java.io.File(raw))
                add(java.io.File(workspace, raw.trimStart('/')))
            }
            else -> add(java.io.File(workspace, raw))
        }
        // 兜底：不管路径怎么写，先在工作区里按文件名找一遍
        val baseName = raw.substringAfterLast('/').ifBlank { raw }
        add(runCatching { workspace.walkTopDown().firstOrNull { it.isFile && it.name == baseName } }.getOrNull())

        val root = runCatching { workspace.canonicalFile }.getOrNull() ?: return
        val file = candidates.asSequence()
            .mapNotNull { runCatching { it.canonicalFile }.getOrNull() }
            .firstOrNull { it.isFile && it.path.startsWith(root.path + java.io.File.separator) }
            ?: candidates.asSequence()
                .mapNotNull { runCatching { it.canonicalFile }.getOrNull() }
                .firstOrNull { it.isFile }   // 工作区外的绝对路径也允许（如 /sdcard）

        if (file == null) {
            Toast.makeText(this, "交付文件不存在：$baseName", Toast.LENGTH_LONG).show()
            return
        }
        // 图片走 App 内全屏预览：不依赖系统相册，双指缩放/保存都在里面
        val ext = file.extension.lowercase()
        if (ext in setOf("png", "jpg", "jpeg", "webp", "gif", "bmp")) {
            runCatching {
                startActivity(android.content.Intent(this, ImagePreviewActivity::class.java)
                    .putExtra("path", file.absolutePath))
            }.onFailure { Toast.makeText(this, "无法打开预览", Toast.LENGTH_LONG).show() }
            return
        }
        runCatching {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "*/*"
            startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }, "打开 ${file.name}"))
        }.onFailure { Toast.makeText(this, "没有可打开此文件的应用", Toast.LENGTH_LONG).show() }
    }
    private lateinit var binding: ActivityChatBinding
    private lateinit var session: ChatStore.Session
    private lateinit var toolRegistry: ToolRegistry
    private var busy = false
    private var reasoningLevel = ReasoningLevel.AUTO
    private lateinit var sessionWorkspace: java.io.File
    private lateinit var attachments: ChatAttachment
    private var transientAttachmentContent: JSONArray? = null

    /** One agent round = user send → all tool rounds → final text. */
    private data class RoundStats(
        var promptTokens: Long = 0,
        var completionTokens: Long = 0,
        var cachedTokens: Long = 0,
        var startedAt: Long = System.currentTimeMillis(),
        var elapsedMs: Long = 0,
        /** 工具调用步数（一个 turn 里跑了几轮）。对齐 RikkaHub 的 stepCount。 */
        var steps: Int = 1,
        /** 最后一次请求的 prompt/completion，用于 nerd line 的「上下文占用」。 */
        var lastPromptTokens: Long = 0,
        var lastCompletionTokens: Long = 0,
        var lastCachedTokens: Long = 0,
    ) {
        val totalTokens: Long get() = promptTokens + completionTokens
        val cacheRate: Double get() = if (promptTokens > 0) cachedTokens * 100.0 / promptTokens else 0.0
        /** 最后一次请求的上下文占用 = 末轮输入 + 末轮输出。 */
        val lastContextTokens: Long get() = lastPromptTokens + lastCompletionTokens
        /** 生成速度 tok/s：末轮输出 token ÷ 总耗时。 */
        val tps: Double get() = if (elapsedMs > 0) completionTokens * 1000.0 / elapsedMs else 0.0
    }

    private var roundStats: RoundStats? = null
    @Volatile private var abortRequested = false
    @Volatile private var requestGeneration = 0
    /**
     * 单次 API 调用最多自动重试几次。
     *
     * 对齐参考源码 RikkaHub 的 `RetryPolicy.NETWORK`（ai/agent/Retry.kt:1-8，
     * maxRetries = 3、只重试 IOException、退避 1s→2s→4s），
     * 但按主人要求把次数提到 5：一次任务里网络抖一下就整段中断太蠢了。
     */
    private val MAX_API_RETRIES = 5
    /** 每次重试前的等待（毫秒），指数退避，末档封顶 8s。 */
    private val RETRY_DELAYS_MS = longArrayOf(1_000L, 2_000L, 4_000L, 8_000L, 8_000L)
    /** 流式刷新最小间隔（毫秒）。100ms 约等于 10fps，肉眼已足够顺滑。 */
    private val STREAM_REFRESH_MS = 100L

    // ================= 断流检测（联动小窗药丸） =================
    //
    // 上游掉线时 HttpURLConnection 不会立刻抛异常：readTimeout 要等满 120s 才报
    // SocketTimeout，这期间小窗胶囊一直显示「工作中」，主人根本看不出 AI 其实
    // 已经卡死了（这就是「断流」）。
    //
    // 这里给流式读取加一层静默看门狗：
    //   · postOnce() 进入 SSE 读取段 → beginStreamWatch()，心跳归零、看门狗上岗；
    //   · 每收到一行数据 → touchStreamWatch()，刷新心跳；
    //   · 超过 STREAM_STALL_MS 一行都没来 → 判定断流，把胶囊切成「已结束」并弹
    //     「当前工作已结束」提示；数据又回来了 → 自动切回「工作中」（resume）。
    //
    // ⚠ 只在 SSE 读取段内生效：工具执行等「本来就没有流」的阶段心跳归 0，
    //   看门狗自动静默，绝不会把「正在跑沙箱命令」误报成断流。
    /** 最近一次收到 SSE 数据的时刻（elapsedRealtime）；0 = 当前没有在流。 */
    @Volatile private var lastStreamActivityAt = 0L
    /** 本次读流是否已经因为静默超时把胶囊标成「已结束」（避免重复弹提示）。 */
    @Volatile private var streamStalledNotified = false
    /** 是否已经收到过至少一个 SSE chunk。首 token 之前的长时间思考不算断流。 */
    @Volatile private var streamSawFirstChunk = false
    /** 当前正在读流的连接；断流触发时主动断开它，让 readLine 抛异常进入重试。 */
    @Volatile private var streamWatchConnection: HttpURLConnection? = null
    /** 断流提示阈值：上游连续这么久一行数据都没来，就把胶囊切成「已结束」提醒主人。 */
    private val STREAM_STALL_MS = 75_000L
    /**
     * 硬断开阈值：只有「远超提示阈值」的连接才值得主动砍。
     *
     * ⚠ 旧实现 75s 一到就 disconnect()，但上游只是慢（长思考 / 网关排队 /
     *   几万 token 的 prompt 预填充）并没有死，于是好好的流被自己砍掉 →
     *   post() 判定可重试 → 已流出的字被清空重放。主人感受到的「断流」
     *   有一大半是这么制造出来的。
     *   现在把主动断开推到 240s，真死连接还有 socket readTimeout(300s) 兜底，
     *   既保留自愈能力，又不会误杀还在吐字（或正在长思考）的流。
     */
    private val STREAM_HARD_KILL_MS = 240_000L
    /**
     * 流式读取的 socket 超时（仅 stream = true 生效）。
     *
     * 旧值 120s 对「超长上下文 + 排队严重的网关」根本不够：首 token 之前
     * 服务端要先把几万 token 的 prompt 跑完，经常两分钟以上一个字都不吐，
     * HttpURLConnection 直接抛 SocketTimeoutException → 整段请求被重放，
     * 用户看到的就是「刚发出去就断流」。
     * 真正的死连接由上面的静默看门狗负责（它只在收到过首块之后才计时），
     * 这里只做最后兜底，所以放宽到 5 分钟。
     */
    private val STREAM_READ_TIMEOUT_MS = 300_000
    private val streamWatchdogHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val streamWatchdogRunnable = object : Runnable {
        override fun run() {
            if (lastStreamActivityAt <= 0L) return      // 没有在流：看门狗休息
            if (!streamSawFirstChunk) {                 // 首 token 之前：不给思考设限，继续等
                streamWatchdogHandler.postDelayed(this, 5_000L)
                return
            }
            val idle = android.os.SystemClock.elapsedRealtime() - lastStreamActivityAt
            if (idle >= STREAM_STALL_MS && !streamStalledNotified) {
                streamStalledNotified = true
                if (::session.isInitialized) {
                    runCatching { WorkingBubble.finish(this@ChatActivity, session.id) }
                }
            }
            // 断流自愈：只有「远超提示阈值」才真的砍连接，让 readLine 立刻抛
            // SocketException，交给 post() 的 isRetryableError 重试。
            // 不要一到 STREAM_STALL_MS 就砍 —— 上游只是慢的话，砍掉等于亲手
            // 制造断流（已流出的字会被整段丢弃重放）。
            if (idle >= STREAM_HARD_KILL_MS) {
                runCatching { streamWatchConnection?.disconnect() }
            }
            streamWatchdogHandler.postDelayed(this, 5_000L)
        }
    }

    /** 进入 SSE 读取段：心跳归零（现在有数据了），看门狗上岗。 */
    private fun beginStreamWatch() {
        lastStreamActivityAt = android.os.SystemClock.elapsedRealtime()
        streamStalledNotified = false
        streamSawFirstChunk = false
        streamWatchdogHandler.removeCallbacks(streamWatchdogRunnable)
        streamWatchdogHandler.postDelayed(streamWatchdogRunnable, 5_000L)
    }

    /** 收到一行 SSE 数据：刷新心跳；若之前已判过断流，把胶囊切回「工作中」。 */
    private fun touchStreamWatch() {
        lastStreamActivityAt = android.os.SystemClock.elapsedRealtime()
        streamSawFirstChunk = true
        if (streamStalledNotified) {
            streamStalledNotified = false
            if (::session.isInitialized) {
                runCatching { WorkingBubble.resume(this@ChatActivity, session.id) }
            }
        }
    }

    /** 离开 SSE 读取段（正常结束 / 异常 / 中止）：心跳归零，看门狗静默。 */
    private fun endStreamWatch() {
        lastStreamActivityAt = 0L
        streamStalledNotified = false
        streamSawFirstChunk = false
        streamWatchConnection = null
        runCatching { streamWatchdogHandler.removeCallbacks(streamWatchdogRunnable) }
    }
    /** 本轮（一个 assistant turn）是否调用过工具。收尾时据此判断"AI 还在干活中"。 */
    // 工具调用由当前 agentic loop 直接驱动，不用于结束后自动补发。

    private val activeConnections = java.util.Collections.synchronizedList(mutableListOf<HttpURLConnection>())
    private val composeMessages = mutableStateOf<List<ChatStore.Message>>(emptyList())
    private lateinit var composeView: ComposeView
    /** Compose composer state (single source of truth for the visible input bar). */
    private val composeInput = mutableStateOf("")
    private val composerClearFocus = mutableStateOf(0)
    /**
     * 输入框实测高度（px）。
     *
     * 悬浮布局下输入框盖在列表之上，列表必须知道自己该留多少底部空间，
     * 否则最后一条会被完全遮住。这里用真实测量值而不是估一个常量 ——
     * 输入框会随附件行、多行文本、键盘弹出而变高。
     */
    private val composerHeightPx = mutableStateOf(0f)

    /**
     * 卡片底边与「底部固定栏」顶边之间的间隙（dp）。**当前是 0**。
     *
     * ⚠ 2026-12-05 七改：原来是 8dp，结果卡片与底栏之间留出一条透明缝，
     *   列表正文从这条 8dp 缝里透出来 —— 主人一句「说了不要漏字还是漏」正是它。
     *   现在归零，底栏从卡片底边无缝接上；呼吸感改由底栏内部的 paddingBottom 提供。
     *
     * 2026-12-05 六改：这一版把底部彻底交还给布局层。
     *   主人指认「下面不是输入框」—— 提示行属于页面底部，不属于 composer。
     *   于是提示文字与那层不透明底栏整体搬进 activity_chat.xml 的
     *   `chat_bottom_bar`（独立 View），composer 只负责卡片本体 + 这 8dp 空气。
     *
     * 与列表留白的关系：
     *   contentBottomPadding = composerHeight + chatListBottomBreathing
     *   （底栏那 32dp 已经由 compose_messages 的 layout_marginBottom 让出，不再叠加）
     *   少任一项，最后一条都会沉进底栏或在上方留出一条死白。
     *
     * 历史：32dp（悬空）→ 20dp（下移）→ 10dp（内嵌封闭带）→ 8dp（独立底栏）→ 0dp（列表让位）。
     */
    private val composerScrimGap = 0.dp

    /**
     * 底部固定栏高度（dp）。必须与 activity_chat.xml 里 `chat_bottom_bar`
     * 的 android:layout_height 保持一致 —— 一处是 36dp，另一处也是 36dp；
     * 同时 compose_composer 的 android:layout_marginBottom 也是 36dp。
     * 三处同步，改一处就要改另外两处。
     */
    private val bottomBarHeight = 40.dp

    /**
     * 滚到最底时，最后一条消息底边与输入框顶边之间留的呼吸位（dp）。
     *
     * =====================================================================
     * ⚠ 2026-12-05 修「滑到最底还有字被输入框挡住，且滚不动了」
     * =====================================================================
     *
     * 旧实现有两处独立错误，叠起来正好是主人截图里的现象：
     *
     *   1. AgentChatMessages 的 `contentPadding.bottom` 写死 20.dp，
     *      根本没使用 contentBottomPadding → 滚到底时最后一条消息只距
     *      屏幕底 20dp，而输入框浮在屏幕底上方约 100dp，于是最后约 80dp
     *      永远沉在输入框后面。**内容已经到列表末端，再往上拖也拖不动**，
     *      那 80dp 就是永久看不见 —— 这正是"不能再往下滑动"的机制。
     *
     *   2. ChatActivity 传的是 `composerHeight - 22.dp`（我第一版又改成 -32dp），
     *      方向是错的：减得越多，最后一条沉得越深。
     *
     * 正确关系（视口底 = 屏幕底，坐标从下往上量）：
     *
     *     0            .. composerScrimGap          渐变带（屏幕底透明 → 向上变实）
     *     composerScrimGap .. composerHeight         输入框本体（不透明，文字在它后面看不见）
     *     composerHeight   .. +∞                     输入框上方，唯一能读的区域
     *
     *   要让最后一条**整条**可读，它的底边必须落在 composerHeight 之上：
     *
     *     contentBottomPadding = composerHeight + chatListBottomBreathing
     *
     *   多出来的几 dp 是让最后一行不贴着输入框顶边，读起来有呼吸。
     *   任何"减一个 gap 让文字透到输入框下面"的写法都会重新制造遮挡，
     *   因为输入框本体不透明 —— 沉下去就等于不可见。
     */
    private val chatListBottomBreathing = 6.dp

    private fun releaseInputFocus() {
        composerClearFocus.value++
        binding.input.clearFocus()
        binding.root.requestFocus()
        androidx.core.view.WindowInsetsControllerCompat(window, binding.root)
            .hide(androidx.core.view.WindowInsetsCompat.Type.ime())
    }
    private val composeBusy = mutableStateOf(false)
    private val composeStreaming = mutableStateOf(false)
    /** 编辑消息弹窗的目标消息。null = 不显示。改成 Compose 弹窗后由它驱动。 */
    private val composeEditTarget = mutableStateOf<ChatStore.Message?>(null)
    /** 「调整模型思考深度」底部弹窗是否显示。原来那套是手搓 android.app.Dialog，不跟主题。 */
    private val composeReasoningPicker = mutableStateOf(false)
    /** 「切换模型配置」弹窗是否显示。 */
    private val composeProfilePicker = mutableStateOf(false)
    /** 「选择模型」弹窗内容（配置 + 候选模型列表）。null = 不显示。 */
    private val composeModelPicker = mutableStateOf<Pair<JSONObject, List<String>>?>(null)
    private val composeModel = mutableStateOf("")
    private val composeAttachments = mutableStateOf<List<Pair<ChatAttachment.Item, String>>>(emptyList())
    /** Bumped by the composer's search button to open the Compose message locator. */
    private val composeOpenLocator = mutableStateOf(0)
    /** 用户点「渲染视频」时的进行中标记（避免重复点）。 */
    @Volatile private var videoRendering = false

    // ---- 显示窗口分页（Operit 同款）----
    private val composeHasOlder = mutableStateOf(false)
    private val composeLoadingOlder = mutableStateOf(false)
    /** 补完历史页后要求列表滚到指定下标（防止视图跳到顶部）。 */
    private val composeScrollToIndex = mutableStateOf(-1)
    /** 每次自增触发一次滚动动作。 */
    private val composeScrollToIndexSignal = mutableStateOf(0)
    /** 用户点「回到底部」：窗口重新锚到最新几页（等价 Operit showLatestMessagesForCurrentChat）。 */
    private val composeReturnToLatest = mutableStateOf(0)

    // NOTE: there used to be a 180ms `composeSync` poll here that re-read and
    // re-parsed the WHOLE session JSON on the UI thread forever. With the store
    // lock held by the streaming writer, that could block the main thread long
    // enough to ANR ("frozen screen, then back to a fresh app screen" with no
    // crash log — the OS kills the process). Every update path now repaints
    // explicitly via refreshComposeMessages(), so polling is unnecessary.
    private fun setBusyUi(busyNow: Boolean) {
        composeBusy.value = busyNow
        if (::session.isInitialized) com.agentpad.workspace.floating.FloatingSessionHub.refresh(this, session.id, true)
    }

    private fun abortActiveRequests() {
        requestGeneration++
        abortRequested = true
        com.agentpad.workspace.screencontrol.ScreenControlSettings.setEnabled(this, false)
        synchronized(activeConnections) { activeConnections.toList().forEach { runCatching { it.disconnect() } } }
        // Also kill any running container command so its reader threads exit.
        // 真共享之后「命令」跑在交互 shell 里，必须按会话 id 往那条 pty 打 ETX，
        // 光 destroy Process 打不到（那只是一次性通道的兜底）。
        com.agentpad.workspace.ai.SandboxRunner.abortSession(
            com.agentpad.workspace.ai.TerminalService.aiSessionId(session.id)
        )
        // 立即复位 UI（不等后台线程收尾）——否则按钮一直是 ✕、看起来"点了没反应"。
        runOnUiThread {
            busy = false
            setBusyUi(false)
            roundStats = null
            runCatching { WorkingBubble.stopIfShowing(this, session.id) }
            refreshComposeMessages()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (::attachments.isInitialized && (requestCode == ChatAttachment.IMAGE_REQUEST || requestCode == ChatAttachment.FILE_REQUEST)) attachments.onActivityResult(requestCode, resultCode, data)
    }

    /** 相册权限回调转发给 ChatAttachment（内部相册选择器要用）。 */
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (!::attachments.isInitialized) return
        if (requestCode != ChatAttachment.PERMISSION_REQUEST) return
        val granted = grantResults.isNotEmpty() && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED
        attachments.onPermissionResult(requestCode, granted)
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        // 普通模式：显示系统状态栏（水滴屏不遮挡内容），内容由系统自动避让。
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, true)
        binding = ActivityChatBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.requestFocus()
        val id = intent.getStringExtra("session_id") ?: ChatStore.createSession(this).id
        session = ChatStore.loadSession(this, id) ?: ChatStore.createSession(this)
        getSharedPreferences("navigation_prefs", MODE_PRIVATE).edit().putString("last_session_id", session.id).apply()
        com.agentpad.workspace.floating.FloatingSessionHub.attach(this, session.id, this)
        openChats[session.id] = java.lang.ref.WeakReference(this)
        sessionWorkspace = ChatStore.setCurrentWorkspace(this, session.id)
        toolRegistry = ToolRegistry(this, sessionWorkspace, session.id) { runOnUiThread { refreshPlanPanel(); refreshComposeMessages() } }
        // 每次进入会话都重新加载远端 MCP 工具，保证「设置 → MCP 服务」的改动即时生效。
        // ⚠ 必须在后台线程：loadRemoteTools() 会连远端 MCP 服务器发网络请求，
        // 放在主线程会把 onCreate 卡死（悬浮窗点击回到会话时 UI 冻住就是这个原因）。
        Thread { runCatching { toolRegistry.loadRemoteTools() } }.start()
        com.agentpad.workspace.ai.BrowserTools.bindActivity(this)
        bindBrowserLayer()
        composeView = binding.composeMessages.apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                com.agentpad.workspace.ui.AgentTheme {
                    AgentChatMessages(
                        messages = composeMessages.value,
                        // 全页横滑返回：任意位置横向拖动超过 22% 屏宽即退出本页。
                        // 手势只在「水平位移 > 垂直位移×1.6」时接管，纵向滚动零影响。
                        modifier = Modifier
                            .fillMaxSize()
                            .swipeBackToDismiss(
                                onBack = { finish() },
                                thresholdFraction = 0.22f,
                                bothDirections = true,
                            ),
                        streaming = composeStreaming.value,
                        openLocatorSignal = composeOpenLocator.value,
                        // 底部留白 = 输入框全高 + 呼吸位（**不是减法**）。
                        //
                        // 列表视口铺满到屏幕底，输入框浮在上面，因此「距视口底 P」
                        // 这个位置要落在输入框顶边之上，最后一条才整条可读：
                        //     P = composerHeight + chatListBottomBreathing
                        //
                        // 历史 bug：这里曾传 composerHeight - 22dp，而列表的
                        // contentPadding.bottom 又写死 20dp —— 两者都没按 composer
                        // 全高算，滚到底时最后约 80dp 沉进输入框且无法再滚动，
                        // 就是"滑到最底还有字看不见"的直接原因。
                        // 详见 chatListBottomBreathing 的注释。
                        // ⚠ 2026-12-05 八改：底部栏改为「列表让位」而不是「压在列表上」。
                        //   compose_messages 自带 marginBottom = 32dp，列表的绘制边界
                        //   就到不了底栏区域 —— 内容在物理上进不去，也就不存在「漏字」。
                        //   ⚠ 2026-12-05 二十改（纠错）：上一版用 contentPadding 让位是**错的**。
                        //   contentPadding 只是内容可滚范围的内边距，**不裁剪**内容：
                        //   滚动中正文照样会画进那 40dp，于是「回答由 AI 生成」和正文叠在一起
                        //   （主人截图里那行字被正文穿透，就是这个）。
                        //   正确做法是把**列表 View 的底边**收在提示行之上：
                        //   compose_messages 的 layout_marginBottom = 40dp（32 提示 + 8 空气）。
                        //   View 边界会裁剪绘制，内容物理上进不来，那块只剩背景 + 那行字。
                        //   因此留白不再叠加 bottomBarHeight（40dp 已由 margin 让出）。
                        contentBottomPadding = with(androidx.compose.ui.platform.LocalDensity.current) {
                            (composerHeightPx.value.toDp() + chatListBottomBreathing)
                                .coerceAtLeast(0.dp)
                        },
                        hasOlderHistory = composeHasOlder.value,
                        isLoadingOlder = composeLoadingOlder.value,
                        onLoadOlder = { loadOlderPage() },
                        scrollToIndex = composeScrollToIndex.value,
                        scrollToIndexSignal = composeScrollToIndexSignal.value,
                        returnToLatestSignal = composeReturnToLatest.value,
                        onReturnToLatest = {
                            // 回到底部 = 窗口重锚到最新几页 + 贴底。
                            userPagedBack = false
                            windowStartIndex = -1
                            refreshComposeMessages()
                        },
                        onRegenerate = { message ->
                            // ⚠ 2026-11-04 逐条照抄 RikkaHub ChatService.kt:466-521
                            // + :577-607 的 regenerateAtMessage / runTurn(regenerateNodeId)。
                            //
                            // 原版语义（助手消息分支）：
                            //   history = currentMessages.take(index)   ← 只发该节点之前的消息
                            //   replyNodeId = regenerateNodeId          ← 新回复挂回同一节点的分支
                            //   全程不动用户消息、不 rewind、不重发
                            //
                            // 所以这里**绝不能**再 append(user)/append(assistant)，
                            // 也不能 rewind —— 之前的实现就是因此产生了"多个你好"。
                            if (!busy) {
                                val prior = ChatStore.loadSession(this@ChatActivity, session.id)?.messages.orEmpty()
                                val idx = prior.indexOfFirst { it.id == message.id }
                                if (idx >= 0) {
                                    // 旧分支集合 = 已有分支 + 旧本体（本体先摘掉 alternatives 防嵌套）
                                    val oldBranches = message.alternatives +
                                        message.copy(alternatives = emptyList(), selectIndex = 0)
                                    startTurn(regenerateNodeId = message.id, regenerateBranches = oldBranches)
                                }
                            }
                        },
                        onSelectBranch = { message, target ->
                            // 照抄 RikkaHub `selectBranch`：只改显示哪一条，不动消息数组。
                            //
                            // 刷新机制：LazyColumn 的 item key 是 "${id}#${selectIndex}"
                            // （见 AgentChatMessages），切换后 key 变化 → Compose 必然重组，
                            // 所以这里只需落盘 + 常规 refresh，不必清空列表（那样会闪）。
                            val updated = ChatStore.selectBranch(message, target)
                            if (updated !== message) {
                                ChatStore.replaceMessage(this@ChatActivity, session.id, updated)
                                refreshComposeMessages()
                            }
                        },
                        onEdit = { message -> editMessage(message) },
                        onDelete = { message -> deleteMessage(message) },
                        onShare = { message -> shareMessage(displayTextOf(message)) },
                        onOpenDeliveredFile = { path -> openDeliveredFile(path) },
                        onFork = { message ->
                            val prior = ChatStore.loadSession(this@ChatActivity, session.id)?.messages.orEmpty()
                            val index = prior.indexOfFirst { it.id == message.id }
                            val user = prior.take(index).lastOrNull { it.role == "user" } ?: message
                            forkFrom(user.content)
                        },
                        listBackground = chatListBackground(),
                        // ⚠ 2026-11-04 顶栏叠加：
                        // 列表现在铺满整个区域（顶栏浮在它上面），必须自己让出顶栏高度，
                        // 否则第一条消息会被顶栏压住。同时这个值也是 topFadingEdge 的
                        // 渐隐高度 —— 照抄 RikkaHub ChatList.kt:340
                        // `topFadingEdge(innerPadding.calculateTopPadding() + 24.dp)`。
                        contentTopPadding = topBarHeightDp(),
                    )
                    EditMessageDialog()
                    ReasoningPickerSheet()
                    ProfilePickerDialog()
                    ModelPickerDialog()
                    CompressProgressDialog()
                    CompressConflictDialog()
                    CompressSetupDialog()
                }
            }
        }
        // Composer is Compose-owned now; the legacy EditText stays as the text
        // buffer that send()/attachments already rely on.
        binding.composeComposer.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        // 先给一个估算初值：列表在第一次布局完成前就用 contentBottomPadding，
        // 初值为 0 会让最后一条消息先"贴到屏幕最底"再被顶上来 —— 一帧可见的跳动。
        // 104dp 是单行输入框（圆角 28 + 工具条 + 上下 padding）的典型高度。
        if (composerHeightPx.value <= 0f) {
            composerHeightPx.value = 104f * resources.displayMetrics.density
        }
        // 实测输入框高度：悬浮后列表要靠它算底部留白。
        binding.composeComposer.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            val h = (bottom - top).toFloat()
            if (h > 0f && h != composerHeightPx.value) composerHeightPx.value = h
        }
        binding.composeComposer.setContent {
            com.agentpad.workspace.ui.AgentTheme {
                AgentComposer(
                    clearFocusSignal = composerClearFocus.value,
                    value = composeInput.value,
                    onValueChange = {
                        composeInput.value = it
                        if (binding.input.text?.toString() != it) binding.input.setText(it)
                    },
                    modelName = composeModel.value,
                    reasoningLabel = reasoningLevel.label,
                    busy = composeBusy.value,
                    attachments = composeAttachments.value,
                    onRemoveAttachment = { index ->
                        composeAttachments.value.getOrNull(index)?.let { attachments.remove(it.first) }
                    },
                    onSend = { send() },
                    onStop = { abortActiveRequests() },
                    onAttach = {
                        if (com.agentpad.workspace.ui.ThemeStore.legacyUi.value) attachments.showSheet()
                        else toggleSidebar()
                    },
                    onPickModel = { showModelPicker() },
                    onPickReasoning = { showReasoningPicker() },
                    onOpenLocator = { composeOpenLocator.value++ },
                    // 卡片底边与底部固定栏（chat_bottom_bar）之间的 8dp 空气。
                    // 提示行与不透明底栏都已搬进 XML，composer 不再承担
                    // 「盖住列表底部」的任何职责。
                    bottomGap = composerScrimGap,
                )
            }
        }
        // (the 180ms composeSync poll was removed — see the note above)
        attachments = ChatAttachment(this)
        attachments.setCallbacks(onImages = { /* send integration follows */ }, onFiles = { /* send integration follows */ })
        attachments.onChanged = { runOnUiThread { refreshComposeMessages() } }
        // attachments must exist before the first refresh: it mirrors the
        // selected files into the Compose composer.
        refreshComposeMessages()
        reasoningLevel = ReasoningLevel.fromName(ChatStore.reasoningLevel(this))
        refreshChatTitle()
        // 顶部栏（Compose 版，照抄 RikkaHub 3.1.1 ChatPage.kt:560-643）
        setupTopBar()
        setupChatBackground()
        applyThemeToNativeUi()
        buildSidebarPanel()
        refreshPlanPanel()
    }
    // ---- Chat sidebar (Compose owned) ----
    /** 侧边栏是否展开（驱动 Compose 侧的滑入/滑出动画）。 */
    private val sidebarVisible = mutableStateOf(false)
    private val sessionDrawerVisible = mutableStateOf(false)
    private var previousLegacyUi = com.agentpad.workspace.ui.ThemeStore.legacyUi.value

    companion object {
        private val openChats = java.util.concurrent.ConcurrentHashMap<String, java.lang.ref.WeakReference<ChatActivity>>()
        fun open(context: android.content.Context, id: String) {
            // Standard launch carries the target ID through onCreate. Component-level
            // REORDER cannot distinguish two ChatActivity instances by session_id.
            context.startActivity(Intent(context, ChatActivity::class.java).putExtra("session_id", id))
        }
    }

    private fun openSessionDrawer() {
        closeSidebar()
        releaseInputFocus()
        sessionDrawerVisible.value = true
    }

    private val showNewSession = mutableStateOf(false)

    private fun launchNewSession(mode: String) {
        val s = ChatStore.createSession(this, "新对话", mode, null)
        when (mode) {
            "apk" -> runCatching { com.agentpad.workspace.data.KotlinProject.ensureTemplate(this, s.id) }
            "web" -> runCatching { com.agentpad.workspace.data.WebProject.ensureTemplate(this, s.id) }
            "video" -> runCatching { com.agentpad.workspace.data.VideoProject.ensureTemplate(this, s.id) }
            "kt" -> runCatching { com.agentpad.workspace.data.KotlinProject.ensureTemplate(this, s.id) }
            "reverse" -> {
                startActivity(Intent(this, ReverseImportActivity::class.java).putExtra("session_id", s.id))
                return
            }
        }
        if (s.id == session.id) return
        open(this, s.id)
        if (!busy && !contextCompressionRunning && !videoRendering) finish()
    }

    private fun openSessionFromDrawer(target: ChatStore.Session) {
        sessionDrawerVisible.value = false
        releaseInputFocus()
        if (target.id == session.id) return
        open(this, target.id)
        // Keep a running engine alive; idle pages have no reason to accumulate in the stack.
        if (!busy && !contextCompressionRunning && !videoRendering) finish()
    }
    /** 侧边栏是否处于「任务规划」子页。 */
    private val sidebarPlanView = mutableStateOf(false)
    /** 侧边栏数据（任务 / 上下文 / 计划进度）。 */
    private val sidebarState = mutableStateOf(com.agentpad.workspace.ui.SidebarState())
    /** 任务规划条目：(text, status, id)。 */
    private val sidebarPlanItems = mutableStateOf<List<Triple<String, String, String>>>(emptyList())
    private var sidebarCompose: ComposeView? = null

    // Request-time context compression. Original chat history stays untouched.
    @Volatile private var contextCompressionRunning = false
    @Volatile private var contextCompressionCancelled = false
    @Volatile private var contextCompressionConnection: HttpURLConnection? = null
    /** 上下文压缩进度（Compose 弹窗）。null = 不显示；非空 = 当前文案。 */
    private val composeCompressProgress = mutableStateOf<String?>(null)
    /** 「压缩上下文」设置弹窗：null = 不显示；值为已有压缩轮次。 */
    private val composeCompressSetup = mutableStateOf<Int?>(null)
    /** 「压缩任务进行中」冲突弹窗。 */
    private val composeCompressConflict = mutableStateOf(false)
    private val contextEstimateText = mutableStateOf("上下文计算中…")

    /**
     * 系统提示词 + 工具清单的固定 token 开销估算。
     *
     * 真实长度随工具数量波动，这里取一个偏保守的定值：估算只用于
     * 「是否超过自动压缩阈值」和侧边栏展示，不需要精确到个位。
     *
     * ⚠ 这个数必须跟着系统提示词一起涨。低估的后果不是显示不准，而是
     *   **自动压缩触发得太晚** —— 等它启动时历史已经很大，压缩要处理的
     *   材料更多、prefill 更久，用户体感就是「压缩特别慢」。
     *
     * 当前构成：工具清单 + 工作区指引 + 模式提示词 ≈ 6K；
     * 63 个内置技能的 name/description 清单 ≈ 6K（约 23KB 文本）。合计取 12K。
     */
    private val SYSTEM_PROMPT_TOKEN_ALLOWANCE = 12_000L

    /**
     * 一次压缩请求最多带多少字符的原始材料。
     *
     * ⚠ 旧实现只限制「单条消息」的上限（正文 4000 / 工具结果 1800 / 思考 1200），
     *   没有总量约束。几百条消息的会话会拼出几十万字符的 prompt：
     *     · prefill 阶段就要跑完几十万 token，慢到用户以为卡死；
     *     · 部分网关按请求体积直接 413 / 400，表现为「压缩每次都失败」。
     *   48K 字符 ≈ 12K token，足够覆盖「用户目标 + 已做决定 + 未完成事项」，
     *   再多也是把细节重复喂一遍，对摘要质量没有增益。
     */
    private val COMPRESSION_MATERIAL_BUDGET = 48_000

    /** 自动压缩的互斥锁：避免同一时刻并发起两轮静默压缩。 */
    private val autoCompressLock = Any()

    /**
     * 压缩任务代次。
     *
     * ⚠ 旧实现只用 `contextCompressionRunning` 一个布尔量。用户取消一轮压缩后
     * 立刻再点一次，**旧线程**的收尾代码（`runOnUiThread`）依旧会执行：
     * 它把 running 置回 false，还会 `composeCompressProgress.value = null`
     * 把**新一轮**的进度框关掉。表现就是「点压缩没反应 / 弹窗一闪就没」。
     * 现在每次启动都 ++，收尾时比对代次，过期任务不许碰任何共享状态。
     */
    @Volatile private var compressionGeneration = 0

    /** 侧边栏等原生 View 用：取当前主题色（Argb）。 */
    private fun themeArgb(sel: (com.agentpad.workspace.ui.APalette) -> androidx.compose.ui.graphics.Color): Int =
        sel(com.agentpad.workspace.ui.ThemeStore.palette.value).toArgb()

    /** 侧边栏卡片背景：跟随主题（Surface 底 + Line 描边 + 圆角 20）。 */
    private fun themedInputBg(): android.graphics.drawable.GradientDrawable {
        val p = com.agentpad.workspace.ui.ThemeStore.palette.value
        return android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = dp(20).toFloat()
            setColor(p.surfaceAlt.toArgb())
            setStroke(dp(1), p.line.toArgb())
        }
    }

    /** 把主题色应用到聊天页的原生 UI（根容器）。
     *  顶部栏已改为 Compose（RikkaChatTopBar），颜色由 Compose 侧 MaterialTheme 管，
     *  这里不再需要给 chatTopbar/title/back/menu 上色。 */
    private fun applyThemeToNativeUi() {
        val p = com.agentpad.workspace.ui.ThemeStore.palette.value
        // 普通模式：显示系统状态栏（水滴屏不遮挡内容），内容由系统自动避让。
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, true)
        binding.chatRoot.setBackgroundColor(p.paper.toArgb())
        // 底部固定栏：底色与页面纸面同 token（所以看不出是一条带），但完全不透明，
        // 滚动到这里的消息正文会被整块挡住；提示文字用最淡的 faint 色，不抢注意力。
        // ⚠ 2026-12-05 十三改：底栏必须与输入卡片同色（surface），
        //   否则卡片圆角切掉的那一小块会露出 paper 灰白，形成「分层小角」。
        // ⚠ 2026-12-05 十八改（最终定稿）：提示行**不再有自己的底色**。
        //   主人要的是：「回答由 AI 生成，仅供参考」这行字直接压在对话背景上，
        //   与输入框之间还隔着一段空气，那一整块区域只看得见背景、看不见任何回复正文。
        //   所以底栏背景必须是透明的 —— 一旦给它铺 surface 或 paper，
        //   就会重新出现一条与背景色不同的带子（以及带子端部的「小角」）。
        binding.chatBottomBar.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        // ⚠ 2026-12-05 十七改：composer 的 ComposeView **不铺底色**（保持透明）。
        //   主人要的是「输入框四周露出对话页面背景、但不露出文字」：
        //     · 卡片本身不透明  → 卡片区域内的文字被盖住；
        //     · 底栏与卡片同宽且不透明 → 卡片下方那条的文字被盖住；
        //     · composer 整条若铺白底，四周就露出不背景了，与要求相反，所以这里清空。
        binding.composeComposer.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        binding.chatBottomHint.setTextColor(p.faint.toArgb())
        // 状态栏 / 导航栏 / window 背景 / 图标明暗 四件套跟随主题（含 Android 15 边到边兜底）
        com.agentpad.workspace.ui.applySystemBars(this)
        // ⚠ 2026-12-05 十一改：上面刚把 chat_root 刷成纸面色，会把「纯色背景」覆盖掉。
        //   主题刷新后必须让背景层重新落一次，否则换主题/回前台后纯色背景就丢。
        applyChatBackgroundNative()
    }

    // ---- 顶部栏（Compose，照抄 RikkaHub 3.1.1 ChatPage.kt:560-643） ----
    /** 顶部栏标题（会话名，带模式前缀）。 */
    private val topBarTitle = mutableStateOf("新对话")
    /** 顶部栏副标题：「助手名 / 模型名」，对应原版 assistant.name + chatModel.displayName。 */
    private val topBarSubtitle = mutableStateOf("")

    /**
     * 建顶部栏。原版用 Scaffold(topBar = { TopBar(...) })，
     * 我们的页面是 XML + ComposeView 混合，所以单独挂一个 ComposeView。
     */
    private fun setupTopBar() {
        binding.composeTopbar.setViewCompositionStrategy(
            androidx.compose.ui.platform.ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed
        )
        binding.composeTopbar.setContent {
            com.agentpad.workspace.ui.AgentTheme {
                com.agentpad.workspace.ui.RikkaChatTopBar(
                    title = topBarTitle.value,
                    subtitle = topBarSubtitle.value,
                    mode = session.mode,
                    // 左侧：返回（原版这里是菜单，按主人要求换回返回）
                    legacyUi = com.agentpad.workspace.ui.ThemeStore.legacyUi.value,
                    onNewChat = {
                        showNewSession.value = true
                    },
                    // 右上角「Agent 浏览器」入口：与 AI 共用同一个 WebView 会话，
                    // 所以 AI 打开的页面在这里能直接看到，用户手动操作的结果 AI 也能读到。
                    onOpenBrowser = {
                        runCatching {
                            startActivity(
                                android.content.Intent(
                                    this@ChatActivity,
                                    AgentBrowserActivity::class.java,
                                )
                            )
                        }
                    },
                    onBack = {
                        if (!com.agentpad.workspace.ui.ThemeStore.legacyUi.value) openSessionDrawer()
                        else if (contextCompressionRunning) cancelContextCompression() else finish()
                    },
                    // 点击标题改名
                    onClickTitle = { showRenameDialog() },
                    // 右侧：菜单，开侧边栏
                    onOpenMenu = { toggleSidebar() },
                )
            }
        }
        refreshTopBarSubtitle()
    }

    /** 副标题：模型名。原版格式是「助手名 / 模型名 (供应商)」，我们没有助手概念，只放模型名。 */
    private fun refreshTopBarSubtitle() {
        topBarSubtitle.value = composeModel.value.orEmpty()
    }

    /** 点击标题改名（原版 titleState.open(conversation.title)）。 */
    private fun showRenameDialog() {
        val input = android.widget.EditText(this).apply {
            setText(ChatStore.loadSession(this@ChatActivity, session.id)?.title.orEmpty())
            setSingleLine(true)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("修改会话标题")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val newTitle = input.text?.toString()?.trim().orEmpty()
                if (newTitle.isNotBlank()) {
                    ChatStore.renameSession(this, session.id, newTitle)
                    refreshChatTitle()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }


    // ---- 对话背景（Compose 层） ----
    private val bgConfig = mutableStateOf(com.agentpad.workspace.data.ChatBackgroundStore.Config())

    private fun setupChatBackground() {
        bgConfig.value = com.agentpad.workspace.data.ChatBackgroundStore.load(this)
        binding.chatBackground.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        binding.chatBackground.setContent {
            // ⚠ 2026-12-05 十一改：图片 / 纯色改由原生层渲染（见 applyChatBackgroundNative），
            //   Compose 层只负责动态与视频，避免两层重复绘制、也避免 Compose 层解码失败时
            //   用纸面色把原生层盖住 —— 那正是「选了背景还是纯色」的成因之一。
            val cfg = bgConfig.value
            val composeCfg = if (
                cfg.type == com.agentpad.workspace.data.ChatBackgroundStore.TYPE_ANIMATED ||
                cfg.type == com.agentpad.workspace.data.ChatBackgroundStore.TYPE_VIDEO
            ) cfg else com.agentpad.workspace.data.ChatBackgroundStore.Config()
            com.agentpad.workspace.ui.AgentTheme {
                com.agentpad.workspace.ui.ChatBackgroundLayer(config = composeCfg)
            }
        }
        applyChatBackgroundNative()
    }

    /**
     * 原生层渲染背景（2026-12-05 十一改）。
     *
     * 图片与纯色走 View 系统：ImageView + BitmapDrawable / setBackgroundColor。
     * 这条路不依赖 Compose 重组，也不受 ComposeView 生命周期策略影响，是「设置了却看不到」
     * 最可靠的一刀。动态与视频仍交给 Compose 层（它们需要持续绘制）。
     */
    private fun applyChatBackgroundNative() {
        if (!::binding.isInitialized) return
        val cfg = bgConfig.value
        val p = com.agentpad.workspace.ui.ThemeStore.palette.value
        binding.chatBgImage.visibility = android.view.View.GONE
        binding.chatBgImage.setImageDrawable(null)
        binding.chatBgDim.visibility = android.view.View.GONE
        when (cfg.type) {
            com.agentpad.workspace.data.ChatBackgroundStore.TYPE_COLOR -> {
                binding.chatContent.background = null
                binding.chatRoot.setBackgroundColor(cfg.color)
            }
            com.agentpad.workspace.data.ChatBackgroundStore.TYPE_IMAGE -> {
                binding.chatRoot.setBackgroundColor(p.paper.toArgb())
                // ⚠ 2026-12-05 十九改：图片背景直接挂到 chat_content 的**背景**上，
                //   不再依赖独立的 ImageView 层。
                //   原因：独立 ImageView 在 z 序上位于 content 之下，只要有一层兄弟/子 View
                //   不透明就会把它整体盖掉 —— 这正是「设置了背景却看不到」最顽固的一条。
                //   content 自己当背景：它内部的列表/顶栏/卡片全是透明或自带底色的，
                //   图片一定会从消息区透出来。
                val path = cfg.imagePath
                val dim = cfg.dim
                Thread {
                    val dm = resources.displayMetrics
                    val bmp = runCatching {
                        loadChatBgBitmap(path)?.let { cropToFill(it, dm.widthPixels, dm.heightPixels) }
                    }.getOrNull()
                    runOnUiThread {
                        if (isDestroyed || isFinishing) return@runOnUiThread
                        val now = bgConfig.value
                        if (now.type != com.agentpad.workspace.data.ChatBackgroundStore.TYPE_IMAGE ||
                            now.imagePath != path
                        ) return@runOnUiThread
                        if (bmp != null) {
                            binding.chatContent.background = android.graphics.drawable.BitmapDrawable(resources, bmp).apply {
                                gravity = android.view.Gravity.FILL
                            }
                            if (dim > 0) {
                                binding.chatBgDim.alpha = (dim / 100f).coerceIn(0f, 0.85f)
                                binding.chatBgDim.visibility = android.view.View.VISIBLE
                            }
                        }
                    }
                }.start()
            }
            else -> {
                binding.chatContent.background = null
                binding.chatRoot.setBackgroundColor(p.paper.toArgb())
            }
        }
        // 层级兜底：图片 → 压暗 → 内容，任何一次 bringToFront 都不能把内容压到图片下面。
        runCatching { binding.chatBgDim.bringToFront() }
        runCatching { binding.chatContent.bringToFront() }
    }

    /**
     * 稳健解码（2026-12-05 十一改）。
     * 先读尺寸算采样率（避免 4K 图 OOM 后静默返回 null → 背景变纸面色），
     * ARGB_8888 失败再退 RGB_565；两次都失败才返回 null。
     */
    private fun loadChatBgBitmap(path: String): android.graphics.Bitmap? {
        if (path.isBlank()) return null
        val f = java.io.File(path)
        if (!f.isFile) return null
        return runCatching {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(path, bounds)
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0) return null
            val dm = resources.displayMetrics
            var sample = 1
            while (w / (sample * 2) >= dm.widthPixels && h / (sample * 2) >= dm.heightPixels) sample *= 2
            android.graphics.BitmapFactory.decodeFile(path, android.graphics.BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
            }) ?: android.graphics.BitmapFactory.decodeFile(path, android.graphics.BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = android.graphics.Bitmap.Config.RGB_565
            })
        }.getOrNull()
    }

    /** centerCrop：按比例缩放到铺满屏幕，再从中心裁掉多余部分（不变形、不留边）。 */
    private fun cropToFill(src: android.graphics.Bitmap, w: Int, h: Int): android.graphics.Bitmap {
        if (w <= 0 || h <= 0) return src
        val scale = maxOf(w.toFloat() / src.width, h.toFloat() / src.height)
        val nw = (src.width * scale).toInt().coerceAtLeast(w)
        val nh = (src.height * scale).toInt().coerceAtLeast(h)
        val scaled = android.graphics.Bitmap.createScaledBitmap(src, nw, nh, true)
        val x = ((nw - w) / 2).coerceAtLeast(0)
        val y = ((nh - h) / 2).coerceAtLeast(0)
        return runCatching { android.graphics.Bitmap.createBitmap(scaled, x, y, w, h) }.getOrDefault(scaled)
    }

    /** 从背景设置页返回时刷新。 */
    private fun reloadChatBackground() {
        if (!::binding.isInitialized) return
        val next = com.agentpad.workspace.data.ChatBackgroundStore.load(this)
        bgConfig.value = next
        // ⚠ 不再用 `if (next != 旧值)` 才刷新：Config 相等时也要重绘一次，
        //   否则 Activity 重建、ComposeView 丢内容、或解码曾失败的情况下背景永远补不回来。
        applyChatBackgroundNative()
    }

    /** 消息列表底色：默认背景用纸面色，其他类型透明让背景层透上来。 */
    private fun chatListBackground(): androidx.compose.ui.graphics.Color =
        androidx.compose.ui.graphics.Color.Transparent

    /**
     * 顶栏高度（含状态栏 inset），供消息列表让出顶部空间。
     *
     * 照抄 RikkaHub ChatPage.kt:405-408 —— Scaffold 把 innerPadding 交给 ChatList，
     * ChatList 用其中 top 部分做 contentPadding 与 topFadingEdge 的高度。
     * 我们是 XML + ComposeView 混合，拿不到 Scaffold 的 innerPadding，
     * 所以自己按 TopAppBar 的标准高度（64dp）+ 状态栏 inset 算。
     */
    private fun topBarHeightDp(): androidx.compose.ui.unit.Dp {
        // ⚠ 不要再加状态栏高度。
        //   本 Activity 已经 setDecorFitsSystemWindows(window, true)（512/798 行），
        //   窗口自己让位、内容区从状态栏下方开始；
        //   这里再加 statusBar 会让消息列表顶部凭空多出一条空白，
        //   第一条消息会被顶到很低的位置。
        //   TopBar 自身高度 = padding(top 10 + bottom 14) + 40dp 图标 = 64dp。
        return androidx.compose.ui.unit.Dp(64f)
    }

    /**
     * 侧边栏容器：一个覆盖全屏的 ComposeView（黑幕 + 右侧滑入面板）。
     *
     * 旧实现是手搓 LinearLayout + 一堆 TextView 按钮，视觉与设计系统脱节，
     * 且每次刷新 removeAllViews() 全量重建。现在交给 Compose 管理，
     * 状态变化只重组差值，并由 AnimatedVisibility 做滑入滑出。
     */
    private fun buildSidebarPanel() {
        val root = findViewById<android.widget.FrameLayout>(android.R.id.content) ?: return
        val cv = ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            layoutParams = android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            )
            setContent {
                com.agentpad.workspace.ui.AgentTheme {
                    com.agentpad.workspace.ui.SidebarHost(
                        visible = sidebarVisible.value,
                        planView = sidebarPlanView.value,
                        state = sidebarState.value,
                        planItems = sidebarPlanItems.value,
                        actions = com.agentpad.workspace.ui.SidebarActions(
                            onClose = { closeSidebar() },
                            onCompress = { showCompressionDialog() },
                            onUndoCompress = { undoContextCompression() },
                            onOpenPlan = { sidebarPlanView.value = true },
                            onOpenTerminal = {
                                closeSidebar()
                                startActivity(
                                    android.content.Intent(this@ChatActivity, TerminalActivity::class.java)
                                        .putExtra("session_id", session.id),
                                )
                            },
                            onOpenFileHistory = {
                                closeSidebar()
                                startActivity(
                                    android.content.Intent(this@ChatActivity, FileHistoryActivity::class.java)
                                        .putExtra("session_id", session.id),
                                )
                            },
                            onOpenPrompt = {
                                closeSidebar()
                                startActivity(
                                    android.content.Intent(this@ChatActivity, PromptActivity::class.java)
                                        .putExtra("session_id", session.id),
                                )
                            },
                            onRegenerateTitle = {
                                closeSidebar()
                                maybeAutoTitle(force = true)
                            },
                            onOpenWebPreview = {
                                closeSidebar()
                                startActivity(
                                    android.content.Intent(this@ChatActivity, WebPreviewActivity::class.java)
                                        .putExtra("session_id", session.id),
                                )
                            },
                            onRenderVideo = {
                                closeSidebar()
                                renderVideoNow()
                            },
                            onOpenVideoPreview = {
                                closeSidebar()
                                startActivity(
                                    android.content.Intent(this@ChatActivity, VideoPreviewActivity::class.java)
                                        .putExtra("session_id", session.id),
                                )
                            },
                            onInstallApk = { showWorkspaceApkPicker() },
                            onOpenKitchen = {
                                startActivity(
                                    android.content.Intent(
                                        this@ChatActivity,
                                        com.agentpad.workspace.PojiaActivity::class.java,
                                    ),
                                )
                            },
                            onOpenFloating = { openFloatingChat() },
                        ),
                        onBackFromPlan = { sidebarPlanView.value = false },
                        asToolsSheet = !com.agentpad.workspace.ui.ThemeStore.legacyUi.value,
                        onImages = { closeSidebar(); attachments.pickImagesInternal() },
                        onFiles = { closeSidebar(); attachments.pick(false) },
                    )
                    if (!com.agentpad.workspace.ui.ThemeStore.legacyUi.value) {
                        com.agentpad.workspace.ui.SessionDrawerHost(
                            visible = sessionDrawerVisible.value, currentId = session.id,
                            onClose = { sessionDrawerVisible.value = false },
                            onOpen = { openSessionFromDrawer(it) })
                    }
                    com.agentpad.workspace.ui.SessionNewDialog(
                        visible = showNewSession.value,
                        onDismiss = { showNewSession.value = false },
                        onLaunch = { mode -> launchNewSession(mode) })
                }
            }
        }
        // 外层始终 VISIBLE：显示/隐藏由 SidebarHost 内部的 Animatable 控制，
// 这样组合树一直存活，打开时才能播放弹簧入场动画。
        cv.visibility = View.VISIBLE
        root.addView(cv)
        sidebarCompose = cv
    }

    /**
     * 侧边栏外层 ComposeView 始终保持 VISIBLE。
     *
     * 之前这里会在关闭时把整个 ComposeView 设成 GONE —— 那会直接把
     * Compose 的组合树销毁。等下次打开时是新的一次「首次组合」，
     * AnimatedVisibility 类的入场动画根本不会播放，所以"打开没动画"。
     *
     * 现在外层一直 VISIBLE，显示/隐藏完全交给 SidebarHost 内部的
     * Animatable：收起且动画结束时它自己渲染成 0 尺寸，不会挡住聊天页触摸。
     */
    private fun setSidebarComposeVisible(show: Boolean) {
        sidebarCompose?.visibility = View.VISIBLE
    }

    private fun closeSidebar() {
        sidebarVisible.value = false
        sidebarPlanView.value = false
        setSidebarComposeVisible(false)
    }

    /** Kotlin 项目侧栏：扫描当前 AI 工作区的所有 APK，点选后交给系统安装器。 */
    private fun showWorkspaceApkPicker() {
        closeSidebar()
        val entries = com.agentpad.workspace.data.WorkspaceApkInstaller.scan(this, session.id)
        if (entries.isEmpty()) {
            android.widget.Toast.makeText(this, "当前工作区没有 APK 文件", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val labels = entries.map { it.relativePath }.toTypedArray()
        android.app.AlertDialog.Builder(this)
            .setTitle("选择要安装的 APK（${entries.size} 个）")
            .setItems(labels) { _, which ->
                val file = entries.getOrNull(which)?.file ?: return@setItems
                com.agentpad.workspace.data.WorkspaceApkInstaller.install(this, file)
                    .onFailure {
                        android.widget.Toast.makeText(
                            this,
                            "无法打开安装器：${it.message ?: "未知错误"}",
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                    }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun toggleSidebar() {
        releaseInputFocus()
        if (sidebarVisible.value) {
            closeSidebar()
        } else {
            sidebarPlanView.value = false
            // 顺序很重要：refreshContextEstimate() 里有
            // `if (!sidebarVisible.value) return` 守卫。
            // 旧顺序（先 refresh 后置 true）会让上下文永远停在「计算中…」。
            setSidebarComposeVisible(true)
            sidebarVisible.value = true
            refreshPlanPanel()
        }
    }

    private fun showPlanView() {
        sidebarPlanView.value = true
        refreshPlanPanel()
    }

    /**
     * 轻量 token 估算（纯读，无副作用）。
     *
     * ⚠ 绝对不能再用 `conversationJson()` 来估算：
     *  1) 它会构建完整系统提示词 + 工具清单，几百条消息时是几十 MB 的字符串拼装；
     *  2) 更致命的是它内部会调用 `SkillStore.activationPrompt()` —— 那个方法
     *     **有副作用**（内部 `resolve()` 会消费/清除技能激活态）。
     *     侧边栏刷新、自动压缩判定都不是「真的发请求」，却会顺手把用户的
     *     技能口令状态吃掉，导致刚激活的技能下一轮就失效。
     *
     * 估算口径对齐旧实现（UTF-8 字节 / 4）：ASCII 1 字节、非 ASCII 按 3 字节，
     * 中文约 0.75 token/字，英文约 0.25 token/字符 —— 与真实分词器足够接近，
     * 又不需要真的把 JSON 拼出来。
     *
     * @param compression 传入时按「摘要 + [covered, 末尾) 的原始消息」估算，
     *                    也就是**实际会发给模型**的体积；不传则估算整段历史。
     */
    private fun estimateContextTokens(
        messages: List<ChatStore.Message>,
        compression: ChatStore.ContextCompression? = null,
    ): Long {
        var bytes = 0L
        fun add(s: String) {
            // UTF-8 字节数：ASCII 1，其余 3（代理对近似为 3，误差可忽略）
            for (c in s) bytes += if (c.code < 0x80) 1 else 3
        }
        val start = if (compression == null || messages.isEmpty()) 0 else
            // ⚠ 口径必须和 conversationJson() 完全一致：
            //   实际请求的起点是 max(size - keep, covered)，再夹到 size-1。
            //   这里若只用 covered，会算出比真实请求更大的体积
            //   （侧边栏显示 20K、实际只发 8K，用户以为压缩没生效）。
            //   keep 不夹到 size-1，和 conversationJson() 保持同一套表达式，
            //   否则短历史（size < keep）时两边起点会差一条消息。
            run {
                val size = messages.size
                val keep = compression.keepRecentMessages.coerceIn(1, 512)
                val covered = compression.coveredMessageCount.coerceIn(0, (size - 1).coerceAtLeast(0))
                (size - keep).coerceAtLeast(covered).coerceIn(0, size - 1)
            }
        if (compression != null) add(compression.summary)
        for (i in start until messages.size) {
            val m = messages[i]
            add(m.content)
            add(m.thinking)
            for (p in m.parts) {
                add(p.text)
                add(p.toolArguments)
                add(p.toolResult)
            }
        }
        return bytes / 4L + SYSTEM_PROMPT_TOKEN_ALLOWANCE
    }

    private fun formatTokenEstimate(tokens: Long): String =
        if (tokens >= 1000) "上下文约 ${"%.1f".format(java.util.Locale.US, tokens / 1000.0)}K tokens"
        else "上下文约 $tokens tokens"

    /**
     * 刷新侧边栏的上下文占用。
     *
     * 显示口径：**实际会发给模型的体积**（已应用压缩）。
     * 已压缩时额外带上原始历史体积，用户才能看出压缩省了多少 ——
     * 旧实现只显示压缩后的数，用户以为「历史被删了」。
     */
    private fun refreshContextEstimate() {
        if (!sidebarVisible.value) return
        Thread {
            val sessionId = session.id
            val messages = runCatching {
                ChatStore.loadSession(this, sessionId)?.messages.orEmpty()
            }.getOrDefault(emptyList())
            val compression = runCatching {
                ChatStore.loadContextCompression(this, sessionId)
            }.getOrNull()
            val effective = estimateContextTokens(messages, compression)
            val raw = if (compression != null) estimateContextTokens(messages) else effective
            val text = if (compression != null) {
                // ⚠ 旧实现写的是 `原 ${raw / 1000}K`：raw < 1000 时显示「原 0K」，
                // 看起来像估算坏了。统一走 formatTokenEstimate，口径一致。
                "${formatTokenEstimate(effective)}（原本 ${formatTokenEstimate(raw).removePrefix("上下文约 ")}）"
            } else {
                formatTokenEstimate(effective)
            }
            runOnUiThread {
                if (!isFinishing) {
                    contextEstimateText.value = text
                    // 同步进 Compose 侧边栏状态，让面板文字立即更新
                    sidebarState.value = sidebarState.value.copy(contextEstimate = text)
                }
            }
        }.start()
    }

    private fun showCompressionDialog() {
        // ⚠ 旧实现这里是 `if (contextCompressionRunning) return` —— 静默返回。
        // 自动压缩在后台跑（网络请求最长 120s）时这个标志一直是 true，
        // 用户点侧边栏「压缩上下文」完全没反应，看起来就是「压缩功能坏了」。
        // 现在给出明确提示，并且允许用户在自动压缩卡住时先取消它。
        //
        // ⚠ 2026-12-06 修：这两个弹窗（冲突提示 + 参数设置）原来是
        //   android.app.AlertDialog + LinearLayout + EditText，系统皮，不跟 AColors。
        //   现在只置状态，弹窗本体见 CompressConflictDialog() / CompressSetupDialog()。
        if (contextCompressionRunning) {
            composeCompressConflict.value = true
            return
        }
        val existing = ChatStore.loadContextCompression(this, session.id)
        composeCompressSetup.value = existing?.round ?: 0
    }

    private fun startContextCompression(targetTokens: Int, keepRecentMessages: Int, additional: String, silent: Boolean = false) {
        // ⚠ 全程锁定 sessionId：压缩是异步的，完成时 session 可能已经切走，
        // 旧代码直接写 `this, session.id` 会把摘要存到**另一个会话**上。
        val sessionId = session.id
        val history = ChatStore.loadSession(this, sessionId)?.messages.orEmpty()
        // 已有摘要 = 上一轮；本轮只折叠「上一轮摘要之后」的对话，并把上一轮摘要
        // 一起交给模型做累积合并。这样压缩次数没有上限，也不会丢历史内容。
        val existing = ChatStore.loadContextCompression(this, sessionId)
        // ⚠ coveredBefore 必须自己夹紧，不能直接用落盘值。
        //
        // `covered` 记录的是「摘要在原始历史里折到了第几条」。用户删过消息、
        // 或者把保留窗口调大过之后，这个下标就可能 >= 当前历史长度。旧实现直接
        // 拿它比 `foldUntil <= coveredBefore` → 恒成立 → 永远走「没有新的消息
        // 需要压缩」分支，**手动压缩从那一刻起彻底失效**（正是用户报的现象：
        // 前面能用，压过几次/删过消息之后就再也压不动了）。
        //
        // 越界时按 0 处理：<previous_summary> 会把旧摘要一起带进提示词，
        // 模型会把「旧摘要 + 全量对话」合并，内容不会丢，只是多一次计算。
        // 保存时 covered 会重新写成正确的 foldUntil，指针自愈。
        val coveredRaw = existing?.coveredMessageCount ?: 0
        val coveredBefore = if (coveredRaw in 0..history.size) coveredRaw else 0
        val keep = keepRecentMessages.coerceIn(1, 512)
        var foldUntil = history.size - keep
        // ⚠ 关键：折叠边界必须对齐到「user 消息」上。
        // 否则保留尾部会以 assistant/tool 消息开头，很多网关直接 400
        // （"first message must be user"），表现为压缩后整个对话发不出去。
        while (foldUntil > coveredBefore && foldUntil > 0 && history[foldUntil].role != "user") foldUntil--
        if (foldUntil <= coveredBefore || foldUntil <= 0) {
            if (!silent) {
                val tip = if (existing == null) "历史消息不足，无需压缩"
                else "没有新的消息需要压缩，当前摘要已是最新"
                Toast.makeText(this, tip, Toast.LENGTH_SHORT).show()
            } else {
                // ⚠ 不能直接写死「上下文已压缩到最新」：那会把侧边栏里
                // 真实的 token 数字冲掉，用户下次看面板只看到一句话，
                // 以为估算坏了。这里按当前状态重算。
                contextEstimateText.value = formatTokenEstimate(estimateContextTokens(history, existing))
            }
            return
        }
        // 本次任务代次：收尾时比对，过期的任务不许改任何状态。
        compressionGeneration++
        val generation = compressionGeneration
        contextCompressionRunning = true
        contextCompressionCancelled = false
        if (!silent) {
            // ⚠ 2026-12-06：原来是 android.app.AlertDialog + TextView，系统弹窗不跟主题。
            //    现在只写文案状态，弹窗本体见 CompressProgressDialog()。
            composeCompressProgress.value =
                "正在生成上下文摘要…（0s）\n可以随时取消，原始历史不会改变。"
        }
        Thread {
            val result = runCatching {
                if (contextCompressionCancelled) return@runCatching ""
                // 只把「上一轮摘要之后、保留窗口之前」的这段对话交给模型；
                // 早于上一轮摘要的内容已经在 existing.summary 里了，不重复发送。
                // ⚠ 上界用 foldUntil 夹：用户删过消息时 coveredBefore 可能 > history.size，
                // 直接用会 subList(from > to) 抛 IndexOutOfBounds/IllegalArgument。
                val foldFrom = coveredBefore.coerceIn(0, foldUntil)
                val old = history.subList(foldFrom, foldUntil.coerceAtMost(history.size))
                // 总预算按消息数均分，再夹到 [400, 4000]：
                //   短会话（几十条）perMessage 会顶到 4000，和旧行为一致；
                //   长会话（几百条）自动摊薄，保证总量不超过 COMPRESSION_MATERIAL_BUDGET。
                val perMessage = (COMPRESSION_MATERIAL_BUDGET / old.size.coerceAtLeast(1))
                    .coerceIn(400, 4000)
                val material = old.joinToString("\n\n") { m ->
                    val body = when {
                        m.role == "assistant" && m.parts.isNotEmpty() -> m.parts.joinToString("\n") { p ->
                            when (p.type) {
                                "tool" -> "[工具 ${p.toolName}] 参数=${p.toolArguments.take(perMessage / 3)} 结果=${p.toolResult.take(perMessage / 2)}"
                                "reasoning" -> "[思考] ${p.text.take(perMessage / 3)}"
                                else -> p.text.take(perMessage)
                            }
                        }
                        else -> m.content.take(perMessage)
                    }
                    "${m.role}: $body"
                }.take(COMPRESSION_MATERIAL_BUDGET)
                val prompt = buildString {
                    appendLine(
                        if (existing == null) {
                            "你是对话上下文压缩助手。请把下面的历史压缩成可供后续模型继续工作的上下文摘要。"
                        } else {
                            "你是对话上下文压缩助手。这是第 ${existing.round + 1} 次压缩：" +
                                "请把【已有摘要】和【新增对话】合并成一份新的、可供后续模型继续工作的上下文摘要。"
                        },
                    )
                    appendLine(
                        "要求：保留关键事实、用户目标、已做决定、文件路径、工具执行结果、未完成事项和重要约束；" +
                            "使用原对话语言；直接输出摘要，不要解释压缩过程；目标约 $targetTokens tokens。",
                    )
                    appendLine(
                        if (existing == null) "摘要开头写[历史上下文摘要]。"
                        else "旧摘要里仍然有效的内容必须保留；已被新对话推翻或完成的事项要更新；不要再输出[历史上下文摘要]这个标题。",
                    )
                    if (additional.isNotBlank()) appendLine("附加要求：$additional")
                    if (existing != null) {
                        appendLine("<previous_summary>")
                        appendLine(existing.summary)
                        appendLine("</previous_summary>")
                    }
                    appendLine("<conversation>")
                    append(material)
                    appendLine("\n</conversation>")
                }
                // 计时与节流状态必须在这里声明：后面在 onProgress 回调里读写，
                // 声明在外层会跨轮共享，第二轮压缩的时间就永远算不对。
                val startedAt = android.os.SystemClock.elapsedRealtime()
                var lastPushAt = 0L
                requestCompressionSummary(prompt) { partial ->
                    // 这里还在后台线程：节流后再投递主线程，避免把 UI 线程淹掉。
                    if (silent) return@requestCompressionSummary
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastPushAt >= 250) {
                        lastPushAt = now
                        val secs = (now - startedAt) / 1000
                        runOnUiThread {
                            // 代次不匹配 = 已被取消/被新一轮取代，不许改任何 UI
                            if (generation != compressionGeneration) return@runOnUiThread
                            composeCompressProgress.value = buildString {
                                appendLine("正在生成上下文摘要…（${secs}s · 已生成 ${partial.length} 字）")
                                appendLine("可以随时取消，原始历史不会改变。")
                                appendLine()
                                append(partial.takeLast(240))
                            }
                        }
                    }
                }
            }.getOrElse { "\u0000${it.message ?: "网络异常"}" }
            runOnUiThread {
                // ⚠ 代次不匹配 = 这次任务已被取消/被新一轮取代。
                // 绝对不能再改 running / dialog：那会把新一轮的进度框关掉。
                if (generation != compressionGeneration) return@runOnUiThread
                contextCompressionRunning = false
                contextCompressionConnection = null
                composeCompressProgress.value = null
                if (!contextCompressionCancelled && result.startsWith("\u0000")) {
                    val reason = result.removePrefix("\u0000")
                    if (!silent) Toast.makeText(this, "上下文摘要生成失败：$reason", Toast.LENGTH_LONG).show()
                    // ⚠ 自动压缩失败不能只往 contextEstimateText 里塞一句话：
                    // 那个字段同时承担「上下文约 xxK tokens」的显示职责，
                    // 被覆盖之后侧边栏就再也看不到真实体积了（要等下次刷新）。
                    // 改用 Toast 告知，估算值仍在下面按真实数据重算。
                    else Toast.makeText(this, "自动压缩失败：${reason.take(60)}", Toast.LENGTH_LONG).show()
                    runCatching {
                        val cur = ChatStore.loadContextCompression(this, sessionId)
                        contextEstimateText.value = formatTokenEstimate(estimateContextTokens(history, cur))
                    }
                } else if (!contextCompressionCancelled && result.isNotBlank()) {
                    // 轮次只增不减：已有摘要的轮次 +1，没有上限。
                    val round = (existing?.round ?: 0) + 1
                    ChatStore.saveContextCompression(
                        this, sessionId,
                        ChatStore.ContextCompression(
                            summary = result,
                            keepRecentMessages = keep,
                            sourceMessageCount = history.size,
                            createdAt = System.currentTimeMillis(),
                            round = round,
                            // ⚠ 显式落盘折叠边界：不能再用「总数 - 保留数」反推，
                            // 用户改保留参数后会算出错的覆盖范围（见 ChatStore 注释）。
                            covered = foldUntil,
                        ),
                    )
                    if (!silent) {
                        val msg = if (round == 1) "上下文压缩已启用（第 1 次），原始历史保持不变"
                        else "已完成第 $round 次压缩，旧摘要已合并，可继续压缩"
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    }
                    // 压缩改变了请求上下文：这里直接把新的「实际请求体积」算出来写回，
                    // 不能只丢一句「上下文计算中…」—— refreshContextEstimate() 在
                    // 侧边栏关闭时会直接 return，那句话就会一直卡在侧边栏上。
                    val saved = ChatStore.loadContextCompression(this, sessionId)
                    val text = formatTokenEstimate(estimateContextTokens(history, saved))
                    contextEstimateText.value = text
                    refreshPlanPanel()
                } else if (!contextCompressionCancelled) {
                    // 摘要为空：说明这次请求实际没做事，必须让用户知道，
                    // 否则他只会觉得「点了压缩但什么都没变」。
                    Toast.makeText(this, "摘要为空，压缩未应用（可再试一次）", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    /**
     * 自动压缩：发消息前检查上下文是否超过阈值，超过则后台静默压缩（不弹窗、不打扰）。
     *
     * 修的是三个真正的「灭活」bug：
     *
     * 1. **旧实现拿 `conversationJson()` 来量 token**。那个函数会构建完整系统提示词
     *    + 全部工具清单（几百条消息时是几十 MB 的字符串拼装），并且内部还会调用
     *    `SkillStore.activationPrompt()` —— 那个方法**有副作用**，会消费/清除技能
     *    激活态。也就是说「自动压缩判定」本身就会把用户刚激活的技能吃掉。
     *    现在改用纯读的 [estimateContextTokens]。
     *
     * 2. **门槛 `history.size - keepRecent - covered < keepRecent` 过严**。
     *    默认 keepRecent=32，意味着每一轮压缩都要攒够 64 条新消息才动手，
     *    而 token 阈值 32000 大约 40 条就到了 —— 用户看到的就是
     *    「开关打开了，但从来没见过它压」。
     *    现在门槛是「有值得折叠的新内容即可」（保留窗口的一半，最少 4 条）。
     *
     * 3. **阈值口径**统一到「实际会发给模型的体积」= 摘要 + 未被摘要覆盖的原始消息。
     *    这个量在压缩后会变小、随后随新对话重新长大，所以能**无限轮**地周期性触发；
     *    若改用原始全量历史，一旦超过阈值，之后每条消息都会再触发一次压缩（白烧请求）。
     */
    private fun maybeAutoCompress() {
        // ⚠ 必须在主线程做判定：下面 synchronized 块里会调用
        // startContextCompression()，它内部要 new TextView / AlertDialog。
        // 在后台线程调它 = 后台线程碰 UI，直接崩。
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            runOnUiThread { maybeAutoCompress() }
            return
        }
        if (contextCompressionRunning) return
        val enabled = ChatStore.autoCompressEnabled(this)
        if (!enabled) return
        val threshold = ChatStore.autoCompressTokenThreshold(this)
        val keepRecent = ChatStore.autoCompressKeepRecent(this).coerceIn(1, 512)
        val summaryTokens = ChatStore.autoCompressSummaryTokens(this)
        val sessionId = session.id
        // 读历史 + 遍历估算放到后台：几百条消息（含工具结果）的遍历
        // 在主线程做会让「点发送」明显卡一下。判定和启动再回到主线程。
        Thread {
            val existing = runCatching { ChatStore.loadContextCompression(this, sessionId) }.getOrNull()
            val history = runCatching { ChatStore.loadSession(this, sessionId)?.messages.orEmpty() }
                .getOrDefault(emptyList())
            val effective = estimateContextTokens(history, existing)
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                // 无论压不压，都把真实占用写回侧边栏（旧实现只在没超阈值时才写，
                // 超了反而留着旧数字，用户看到的一直是过期值）。
                val text = formatTokenEstimate(effective)
                contextEstimateText.value = text
                sidebarState.value = sidebarState.value.copy(contextEstimate = text)
                if (session.id != sessionId) return@runOnUiThread
                if (effective < threshold) return@runOnUiThread
                if (history.size <= keepRecent) return@runOnUiThread
                // 每轮只折叠「上一轮摘要之后」的新消息。新消息太少就先不动 ——
                // 折 2 条消息进摘要毫无意义，还会白白烧一次请求。
                val covered = existing?.coveredMessageCount ?: 0
                val foldable = history.size - keepRecent - covered
                val minFoldable = (keepRecent / 2).coerceAtLeast(4)
                if (foldable < minFoldable) return@runOnUiThread
                // ⚠ 互斥：用户快速连发时可能有多条判定同时在飞，只放行一个。
                synchronized(autoCompressLock) {
                    if (contextCompressionRunning) return@synchronized
                    if (session.id != sessionId) return@synchronized
                    // startContextCompression() 自己会做边界检查并置 running；
                    // 它提前 return（没有可折叠内容）时不会留下脏状态。
                    startContextCompression(summaryTokens, keepRecent, "", silent = true)
                }
            }
        }.start()
    }

    private fun cancelContextCompression() {
        // 递增代次：让还在跑的那条线程收尾时认出自己已过期，不要重置状态、
        // 更不要去 dismiss 新一轮的进度框。
        compressionGeneration++
        contextCompressionCancelled = true
        runCatching { contextCompressionConnection?.disconnect() }
        contextCompressionConnection = null
        composeCompressProgress.value = null
        contextCompressionRunning = false
    }

    private fun requestCompressionSummary(
        prompt: String,
        onProgress: (String) -> Unit = {},
    ): String {
        val api = ChatStore.api(this)
        // ⚠ 配置缺失必须给出可读错误，否则会抛 MalformedURLException: no protocol，
        // 用户只看到一句莫名其妙的英文异常。
        val base = api.first.trim()
        if (base.isBlank() || api.third.isBlank()) error("还没有配置 API 地址 / 模型")
        val url = base.trimEnd('/') + "/chat/completions"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 15_000
            // 压缩是后台任务，卡住时用户只会觉得「压不动」。
            // 90s 足够生成 2000 token 摘要；超时就明确报错让用户重试，比干等 3 分钟好。
            readTimeout = 90_000
            setRequestProperty("Authorization", "Bearer ${api.second}")
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "text/event-stream")
        }
        contextCompressionConnection = conn
        try {
            val body = JSONObject()
                .put("model", api.third)
                // ⚠ 必须流式：非流式时整个请求期间界面完全静止（最长 90s），
                // 用户看到的就是「点压缩没反应」。流式能立刻显示已生成多少字，
                // 总耗时不变但感知快得多，也方便中途取消。
                .put("stream", true)
                // 摘要任务不需要思考：开着思考很多模型会把正文塞进 reasoning_content，
                // content 为空 → 上层判定「摘要为空，压缩未应用」，用户看到的就是压缩坏了。
                // ⚠ 只发 `thinking`（OpenAI 会忽略未知字段，Kimi/GLM/Qwen 认这个开关）。
                // 不要发 `reasoning_effort`：它是 OpenAI 的已知字段，但只接受
                // minimal/low/medium/high，写 "none" 会被严格校验的网关直接 400，
                // 于是压缩变成「每次都失败」。
                .put("thinking", JSONObject().put("type", "disabled"))
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code !in 200..299) {
                // ⚠ 旧实现只报 "HTTP 500"，用户完全不知道哪一步错了。
                // 这里把服务端返回体（通常是 JSON error.message）带出来。
                val err = runCatching {
                    (conn.errorStream ?: conn.inputStream).bufferedReader().use { it.readText() }
                }.getOrDefault("")
                val detail = runCatching {
                    JSONObject(err).optJSONObject("error")?.optString("message").orEmpty()
                }.getOrDefault("").ifBlank { err }.take(300)
                error(if (detail.isBlank()) "HTTP $code" else "HTTP $code：$detail")
            }
            // 流式解析：逐行读 SSE，累积 delta.content。
            // 同时兼容「网关忽略 stream=true 直接返回整包 JSON」——
            // 首行不是 data: 就退化成整包解析，不让压缩因此失败。
            val out = StringBuilder()
            var sawSse = false
            var lastNotify = 0L
            val plainJson = StringBuilder()
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (contextCompressionCancelled) break
                    if (line.isBlank()) continue
                    if (!line.startsWith("data:")) {
                        // 没进入 SSE 模式前，把内容攒起来当整包 JSON 兜底
                        if (!sawSse) plainJson.append(line)
                        continue
                    }
                    sawSse = true
                    val payload = line.removePrefix("data:").trim()
                    if (payload == "[DONE]") break
                    val obj = runCatching { JSONObject(payload) }.getOrNull() ?: continue
                    // kami 网关业务错误恒 HTTP 200：{code:401/402/404, msg}
                    if (!obj.has("choices") && obj.has("code") && obj.has("msg") && obj.optInt("code") != 200) {
                        error("官方模型：${obj.optString("msg")}")
                    }
                    val delta = obj.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta")
                        ?: continue
                    val chunk = delta.optString("content")
                    if (chunk.isEmpty()) continue
                    out.append(chunk)
                    // 节流：每 250ms 才通知一次 UI。每个 chunk 都跨线程投递会把主线程淹掉。
                    val now = System.currentTimeMillis()
                    if (now - lastNotify >= 250) {
                        lastNotify = now
                        val snapshot = out.toString()
                        runCatching { onProgress(snapshot) }
                    }
                }
            }
            if (out.isNotEmpty()) {
                val snapshot = out.toString()
                runCatching { onProgress(snapshot) }
                return snapshot.trim()
            }
            // 没有 SSE 内容：按整包 JSON 兜底解析一次。
            val text = plainJson.toString()
            if (text.isBlank()) error("服务端未返回内容")
            runCatching { JSONObject(text) }.getOrNull()?.let { j ->
                if (!j.has("choices") && j.has("code") && j.has("msg") && j.optInt("code") != 200) {
                    error("官方模型：${j.optString("msg")}")
                }
            }
            val message = JSONObject(text).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                ?: error("服务端未返回 choices")
            // 兼容两种形态：content 是字符串，或者 content 是 [{type:text,text:...}] 数组。
            return when (val raw = message.opt("content")) {
                is JSONArray -> buildString {
                    for (i in 0 until raw.length()) {
                        val o = raw.optJSONObject(i) ?: continue
                        if (o.optString("type") == "text") append(o.optString("text"))
                    }
                }
                null -> ""
                else -> raw.toString()
            }.trim()
        } finally {
            contextCompressionConnection = null
            runCatching { conn.disconnect() }
        }
    }

    private fun undoContextCompression() {
        val sessionId = session.id
        ChatStore.clearContextCompression(this, sessionId)
        // 撤回后立刻把「完整历史」的体积写回，否则侧边栏还留着压缩后的小数字。
        val history = runCatching { ChatStore.loadSession(this, sessionId)?.messages.orEmpty() }
            .getOrDefault(emptyList())
        contextEstimateText.value = formatTokenEstimate(estimateContextTokens(history))
        Toast.makeText(this, "已撤回上下文压缩，下一次请求恢复完整历史", Toast.LENGTH_LONG).show()
        refreshPlanPanel()
    }

    /**
     * 刷新侧边栏数据。
     *
     * 旧版这里是「removeAllViews() + 重建全部原生 View」，每个工具步骤都会跑一次，
     * 直接把主线程时间吃掉。现在是往 Compose 状态里写值，只有真正变化的文字重组。
     */
    private fun refreshPlanPanel() {
        refreshContextEstimate()
        val items = PlanStore.load(this, session.id)
        val active = items.firstOrNull { it.status == "in_progress" }
            ?: items.firstOrNull { it.status == "pending" }
        val compression = ChatStore.loadContextCompression(this, session.id)
        sidebarPlanItems.value = items.map { Triple(it.text, it.status, it.id) }
        sidebarState.value = com.agentpad.workspace.ui.SidebarState(
            activeTask = active?.text,
            contextEstimate = contextEstimateText.value,
            compressionOn = compression != null,
            compressionRound = compression?.round ?: 0,
            planDone = items.count { it.status == "done" },
            planTotal = items.size,
            mode = session.mode,
        )
    }


    // ---- 视频项目：用户自主渲染 ----

    /**
     * 用户点侧边栏「渲染视频」：在工作区**真实路径**下跑 bash build.sh，
     * 沙箱与原生工具看到的是同一个绝对路径（2026-11 起不再有 /workspace 别名），
     * 所以这里用 SandboxRunner 直接执行即可（等价于 AI 跑 terminal 工具）。
     *
     * 结果用 Toast 反馈，成功后提示去「预览视频」查看。
     */
    private fun renderVideoNow() {
        if (videoRendering) {
            Toast.makeText(this, "正在渲染中，请稍候…", Toast.LENGTH_SHORT).show()
            return
        }
        val initScript = com.agentpad.workspace.ai.SandboxInstaller.initScript(this)
        val rootfs = com.agentpad.workspace.ai.SandboxInstaller.rootfsDir(this)
        if (!rootfs.isDirectory || !initScript.isFile) {
            Toast.makeText(this, "沙箱尚未初始化，请先让 AI 执行一次终端命令", Toast.LENGTH_LONG).show()
            return
        }
        // 工具链没装时先拦一下，给出明确指引（避免用户干等）
        val toolchain = java.io.File(rootfs, "opt/video-buildchain/pypkgs")
        if (!toolchain.isDirectory) {
            android.app.AlertDialog.Builder(this)
                .setTitle("缺少视频工具链")
                .setMessage("渲染需要「视频工具链」。\n\n请到「设置 → 下载环境」里下载并安装『视频工具链』，安装完成后回来再点渲染。")
                .setPositiveButton("去下载环境") { _, _ ->
                    startActivity(android.content.Intent(this, DownloadEnvironmentActivity::class.java))
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        videoRendering = true
        runCatching { WorkingBubble.start(this, session.id) }
        Toast.makeText(this, "开始渲染视频…", Toast.LENGTH_SHORT).show()
        Thread {
            val runner = com.agentpad.workspace.ai.SandboxRunner(
                sandboxDir = com.agentpad.workspace.ai.SandboxInstaller.sandboxDir(this),
                rootfs = rootfs,
                nativeDir = com.agentpad.workspace.ai.SandboxInstaller.nativeDir(this),
                initScript = initScript,
                projectDir = sessionWorkspace,
                monitorSessionId = com.agentpad.workspace.ai.TerminalService.aiSessionId(session.id),
            )
            val out = runCatching {
                runner.run(com.agentpad.workspace.ai.TerminalRequest(
                    command = "cd " + sessionWorkspace.absolutePath + " && bash build.sh",
                    cwd = sessionWorkspace.absolutePath,
                    timeoutMs = 600_000L,
                ))
            }.getOrElse { com.agentpad.workspace.ai.TerminalOutput(-1, "", it.message ?: "渲染失败") }
            val ok = out.exitCode == 0 && java.io.File(sessionWorkspace, "out.mp4").exists()
            videoRendering = false
            runCatching { WorkingBubble.stopIfShowing(this, session.id) }
            runOnUiThread {
                if (ok) {
                    val size = java.io.File(sessionWorkspace, "out.mp4").length()
                    Toast.makeText(this, "渲染完成（${size / 1024} KB），点「预览视频」查看", Toast.LENGTH_LONG).show()
                } else {
                    val detail = (out.stderr.ifBlank { out.stdout }).takeLast(600)
                    android.app.AlertDialog.Builder(this)
                        .setTitle("渲染失败")
                        .setMessage(if (out.exitCode == 124) "渲染超时，请重试或减少场景时长。\n\n$detail" else "退出码 ${out.exitCode}\n\n$detail")
                        .setPositiveButton("好", null)
                        .show()
                }
            }
        }.start()
    }

    /** Model chip label for the Compose composer (the picker itself is
     *  showModelPicker(); the old native slot/menu wiring is gone). */
    private fun activeModelLabel(): String {
        val p = ChatStore.activeProfile(this)
        return p.optString("model").ifBlank { "选择模型" }
    }


    private fun bulbIconRes(level: ReasoningLevel): Int = when (level) {
        ReasoningLevel.OFF -> R.drawable.ic_bulb_off
        ReasoningLevel.AUTO -> R.drawable.ic_bulb_auto
        ReasoningLevel.LOW -> R.drawable.ic_bulb_low
        ReasoningLevel.MEDIUM -> R.drawable.ic_bulb_medium
        ReasoningLevel.HIGH -> R.drawable.ic_bulb_high
        ReasoningLevel.XHIGH -> R.drawable.ic_bulb_xhigh
        ReasoningLevel.MAX -> R.drawable.ic_bulb_max
    }

    /**
     * 「调整模型思考深度」弹窗。
     *
     * ⚠ 2026-12-06 修：原来这里手搓了一个 android.app.Dialog + LinearLayout + GradientDrawable，
     *   颜色直接写死成紫色 #8C6DF0、墨色 #10131A、灰 #EEF0F4 ── 这套东西完全不读 AColors，
     *   切主题时橙、绿、蓝统统一成紫，深色模式下白底还刺眼。
     *   现在只负责打开 Compose 版底窗（见 [ReasoningPickerSheet]），行为不变：
     *   选哪档当档就存哪档，且立即写入 ChatStore。
     */
    private fun showReasoningPicker() {
        composeReasoningPicker.value = true
    }

    /** Keeps the hidden EditText buffer (used by send()/attachments) mirrored
     *  into the Compose composer's state. */
    private fun setupSendButtonState() {
        binding.input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                val text = s?.toString().orEmpty()
                if (composeInput.value != text) composeInput.value = text
            }
        })
    }
private fun send(): String? {
        if (busy) { abortActiveRequests(); return null }
        val text = binding.input.text.toString().trim()
        val selected = attachments.current()
        if (text.isEmpty() && selected.isEmpty()) return null
        val apiContent = if (selected.isEmpty()) null else attachments.buildContent(sessionWorkspace, text)
        transientAttachmentContent = apiContent
        // 附件落盘为本地路径，气泡据此渲染：图片=缩略图瓦片，文件=图标+文件名胶囊。
        val persisted = if (selected.isEmpty()) emptyList() else attachments.persistAll(sessionWorkspace)
        // toolName 用原始显示名（落盘时可能因重名加了 -1 后缀，但气泡里要显示用户看到的文件名）
        val parts = persisted.mapIndexed { index, (path, image) ->
            val shown = selected.getOrNull(index)?.name?.takeIf { it.isNotBlank() }
                ?: path.substringAfterLast('/')
            ChatStore.Part(type = if (image) "image" else "file", text = path, toolName = shown)
        }
        // 附件不再拼进正文：气泡里由 parts 渲染缩略图 / 文件卡片，
        // 正文只保留用户输入的文本，避免「表情 + 文件名」再出现在气泡里。
        // 纯附件消息留一行可读摘要给会话列表/搜索用，气泡渲染时会按前缀过滤掉。
        val displayText = if (text.isNotBlank() || selected.isEmpty()) {
            text
        } else {
            "[附件] ${selected.size} 个文件"
        }
        binding.input.setText("")
        composeInput.value = ""
        // Persist only a short attachment summary. Image Base64 stays in memory for this request only.
        // ⚠ 主线程不做整段会话序列化：append() 会把整个 session 转成 JSON 再写盘，
        // 几百条消息时是几十 MB 的字符串拼装，放在点击回调里就是肉眼可见的卡顿。
        // 这里改为后台线程写，写完再启动本轮。
        userPagedBack = false
        windowStartIndex = -1
        attachments.clear()
        if (parts.isEmpty()) ChatStore.append(this, session.id, "user", displayText)
        else ChatStore.appendUserWithParts(this, session.id, displayText, parts)
        syncSessionFromStore()
        // ⚠ 自动压缩**不能**在这里做。
        //
        // 旧实现在这里调 maybeAutoCompress() 然后立刻 startTurn()：
        //   · 压缩是异步线程，当次请求的 conversationJson() 早就按旧上下文拼好了，
        //     所以**这一轮仍然把完整历史发给模型**（该省的没省）；
        //   · 压缩请求和主请求同时在飞，互相抢带宽，还可能撞上服务端并发限流。
        // 现在改到 completeTurn() 里（回合收尾后）触发：
        // 压缩完成后落盘的摘要会被**下一次**请求读取，时序才对得上。
        return startTurn()
    }


    /** 开始一轮请求：建 assistant 占位 + 忙于状态 + 悬浮窗 + 后台线程。 */
    private fun startTurn(): String? {
        if (busy) return null
        val assistantTurnId = ChatStore.addAssistantTurn(this, session.id).id
        busy = true
        abortRequested = false
        // Regeneration follows the standard single-turn agent loop.
        setBusyUi(true)
        roundStats = RoundStats()
        runCatching { WorkingBubble.start(this, session.id) }
        runOnUiThread { refreshComposeMessages() }
        Thread { request(assistantTurnId) }.start()
        return assistantTurnId
    }

    /**
     * 重新生成助手回复 —— 照抄 RikkaHub `ChatService.regenerateAtMessage` +
     * `runTurn(session, regenerateNodeId)`（ChatService.kt:466-521 / :577-607）。
     *
     * 原版语义：
     *   - `history = currentMessages.take(index)` ：只把该节点**之前**的消息发给模型
     *   - `replyNodeId = regenerateNodeId`        ：新回复挂回**同一个节点**，成为它的新分支
     *   - 用户消息原样保留，不 rewind、不重发、不新增消息
     *
     * 我们的实现：
     *   1. 清空该节点已有的临时输出（它就是要被重写的那一条）
     *   2. 旧分支归档进 alternatives（用 replaceMessage 落盘）
     *   3. 直接用**同一个 message id** 当作本轮 turnId 起请求
     *      —— request() 内部走 setAssistantPartsCached(messageId)，正好写回这条
     *   4. 流式过程中 selectIndex 指向"新回复"那个位置
     *
     * @param regenerateNodeId 被重新生成的消息 id（新回复写到这条上）
     * @param regenerateBranches 旧分支集合（旧回复 + 它原有的 alternatives）
     */
    private fun startTurn(regenerateNodeId: String, regenerateBranches: List<ChatStore.Message>) {
        if (busy) return
        // 1) 旧本体清空成占位 + 归档旧分支
        val current = ChatStore.loadSession(this, session.id)?.messages.orEmpty()
        val node = current.firstOrNull { it.id == regenerateNodeId } ?: return
        val placeholder = node.copy(
            content = "",
            thinking = "",
            stats = "",
            parts = emptyList(),
            kind = "snapshot",
            alternatives = regenerateBranches,
            // 合并视图 = alternatives + 本体，新回复本体排在最后
            selectIndex = regenerateBranches.size,
        )
        ChatStore.replaceMessage(this, session.id, placeholder)

        busy = true
        abortRequested = false
        // Regeneration starts a fresh single assistant turn.
        setBusyUi(true)
        roundStats = RoundStats()
        runCatching { WorkingBubble.start(this, session.id) }
        runOnUiThread { refreshComposeMessages() }
        // 2) 同一个 message id 起请求：流式内容会写回这条消息本体。
        //    同时把该 id 当作历史截断点 —— 只发它之前的消息（ChatService.kt:596-599）。
        Thread { request(regenerateNodeId, regenerateNodeId) }.start()
    }

/**
     * 把本轮统计序列化成 JSON 存进 message.stats。
     *
     * 旧实现是拼一串中文文本（"⏱ 3.2s · ↑123 · ↓456 · Σ579 tokens · 缓存 78%"），
     * 界面只能原样显示。换成 JSON 后，NerdLine 可以按 RikkaHub 的规格渲染成
     * 「步数 / 速度 / 上下文（已缓存）」三段 FlowRow，点击还能弹出用量详情面板。
     */
    private fun formatStats(s: RoundStats, running: Boolean): String {
        val secs = s.elapsedMs / 1000.0
        return buildString {
            append('{')
            append("\"secs\":").append(String.format(java.util.Locale.US, "%.2f", secs)).append(',')
            append("\"prompt\":").append(s.promptTokens).append(',')
            append("\"completion\":").append(s.completionTokens).append(',')
            append("\"cached\":").append(s.cachedTokens).append(',')
            append("\"steps\":").append(s.steps).append(',')
            append("\"lastPrompt\":").append(s.lastPromptTokens).append(',')
            append("\"lastCompletion\":").append(s.lastCompletionTokens).append(',')
            append("\"lastCached\":").append(s.lastCachedTokens).append(',')
            append("\"tps\":").append(String.format(java.util.Locale.US, "%.2f", s.tps)).append(',')
            append("\"running\":").append(running)
            append('}')
        }
    }

    /** Merge one API usage payload into the current round accumulator. */
    private fun accumulateUsage(u: JSONObject) {
        val s = roundStats ?: return
        val p = u.optLong("prompt_tokens")
        val c = u.optLong("completion_tokens")
        s.promptTokens += p
        s.completionTokens += c
        val cached = u.optJSONObject("prompt_tokens_details")?.optLong("cached_tokens")
            ?: u.optJSONObject("input_tokens_details")?.optLong("cached_tokens")
            ?: u.optLong("cache_hit_tokens")
        s.cachedTokens += cached
        // nerd line 的「上下文占用」只显示最后一次请求，不是累计值。
        // 每个 usage 块都是一次独立请求的统计，所以直接覆盖。
        if (p > 0 || c > 0) {
            s.lastPromptTokens = p
            s.lastCompletionTokens = c
            s.lastCachedTokens = cached
        }
    }

    private fun request(assistantTurnId: String, regenerateBeforeId: String? = null) {
        val generation = requestGeneration
        val api = ChatStore.api(this)
        if (api.first.isBlank() || api.second.isBlank() || api.third.isBlank()) {
            // 配置缺失也是「错误」，同样走提示框，不往上下文里塞一行文字。
            failTurn(
                assistantTurnId, generation,
                IllegalStateException("还没有配置 API 地址 / Key / 模型。请到「设置 → API 配置」填好再发。"),
            )
            return
        }
        var forceReasoningContext = ChatStore.reasoningInContext(this)
        // ⚠ 重新生成：只发该节点之前的消息（照抄 ChatService.kt:596-599）
        var loopMessages = JSONArray(conversationJson(regenerateBeforeId).toString())
        try {
            var turnId = assistantTurnId

            // Every round of this turn appends into ONE ordered part list, so
            // reasoning / tool / body stay in arrival order across all rounds.
            val allParts = mutableListOf<ChatStore.Part>()

            // `post()` streams chunks into a LOCAL list for this request only.
            // Here we merge the already-committed history with that live tail and
            // persist the union — that is what makes thinking appear token by
            // token without wiping earlier rounds.
            var liveRound: List<ChatStore.Part> = emptyList()
            fun publishLive() {
                // 流式 chunk：只更新内存 + 异步落盘，主线程 UI 刷新不再等锁。
                runCatching {
                    ChatStore.setAssistantPartsCached(
                        this, session.id, turnId,
                        allParts + liveRound, complete = false,
                    )
                }
                // ★ 节流：思考阶段 token 极密（每秒几十次），
                //   以前每个 chunk 都 refreshComposeMessages() 全量重载 session，
                //   主线程被 JSON 解析塞满 → 切后台回来卡死、背景动画停摆。
                //   现在合并成最多每 100ms 一次。
                requestStreamRefresh()
            }

            var response = post(api, loopMessages, true, turnId) { live ->
                liveRound = live
                publishLive()
            }
            var calls = ToolProtocol.extractToolCalls(response)
            fun roundText(resp: JSONObject): String = runCatching {
                resp.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content") ?: ""
            }.getOrDefault("")
            fun respParts(resp: JSONObject): List<ChatStore.Part> = runCatching {
                val arr = resp.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optJSONArray("_parts")
                buildList {
                    if (arr != null) for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        add(ChatStore.Part(
                            type = o.optString("type", "text"),
                            text = o.optString("text"),
                            toolCallId = o.optString("toolCallId"),
                            toolName = o.optString("toolName"),
                            toolArguments = o.optString("toolArguments"),
                            toolResult = o.optString("toolResult"),
                            addedLines = o.optInt("addedLines", 0),
                            removedLines = o.optInt("removedLines", 0),
                            running = o.optBoolean("running", false),
                        ))
                    }
                }
            }.getOrDefault(emptyList())

            var roundNo = 0
            while (true) {
                if (abortRequested) return
                roundNo++
                if (roundNo == 49) {
                    failTurn(turnId, generation, IllegalStateException("工具调用连续 48 轮仍未收敛，已自动停止（防死循环 / 内存膨胀）。"))
                    return
                }
                // This round finished: fold its live tail into the committed
                // history and clear the tail so the next round starts clean
                // (otherwise the next request would stack on top of it).
                allParts.addAll(respParts(response))
                liveRound = emptyList()
                ChatStore.setAssistantPartsCached(this, session.id, turnId, allParts.toList(), complete = calls.isEmpty())
                runOnUiThread { refreshComposeMessages() }

                if (calls.isEmpty()) {
                    // ⚠ 关键修复（2026-10-19）：收尾取正文必须是「用户已经看到的
                    // 那份原文」，不能再用 cleanAssistantText 二次加工。
                    // allParts 里的 text 片段就是流式阶段逐块显示的内容（未清洗），
                    // 一旦这里换成清洗后的版本，就会出现「流完了 → 字被吞」。
                    // 只有真·完全空白时才回退到接口原文，最后才是占位提示。
                    val streamedText = allParts.filter { it.type == "text" }
                        .joinToString("\n\n") { it.text }.trim()
                    val finalText = streamedText.ifBlank { roundText(response).trim() }
                    val finalThink = allParts.filter { it.type == "reasoning" }
                        .joinToString("\n\n") { it.text }.trim()
                    val msgObj = response.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                    val truncated = msgObj?.optBoolean("_stream_truncated") == true
                    val brokenMidway = msgObj?.optBoolean("_stream_broken_midway") == true
                    val parseFails = msgObj?.optInt("_parse_failures", 0) ?: 0
                    // finishReason 是 postOnce() 的局部量，这里只能从回传的
                    // message 里取（postOnce 已写进 _finish_reason）。
                    val finishReason = msgObj?.optString("_finish_reason").orEmpty()
                    // ★ 断流核心修复 ②：只有「一个字节都没收到」才算真失败。
                    //
                    // 旧逻辑是 `if (truncated || parseFails != 0) failTurn(...)`：
                    //   · 网关发一个畸形 chunk（很常见：心跳注释、半行 JSON、
                    //     被截断的 UTF-8 多字节字符）→ parseFailures 变成 1；
                    //   · 于是整轮被判失败，走 failTurn → busy 归零、胶囊熄灭、
                    //     agent 循环直接 return，模型辛苦流出来的几千字虽然还在，
                    //     但「这一轮结束了」，用户看到的就是「回答突然断掉不再继续」。
                    // 现在：只要正文/思考收到过内容，一律按正常收尾处理，
                    //       解析失败只作为「软提示」告知，不影响 turn 的完整性。
                    val noContent = finalText.isBlank() && finalThink.isBlank()
                    if (noContent) {
                        val why = when {
                            parseFails != 0 -> "有 $parseFails 个流数据块解析失败，且没收到任何正文"
                            truncated -> "上游提前断开（没收到 finish_reason / [DONE]）"
                            else -> "上游返回成功但正文为空（可能是中转站掉包或内容被过滤）"
                        }
                        failTurn(turnId, generation, java.io.IOException("$why。"))
                        return
                    }
                    // 有内容 → 正常收尾（这是本轮唯一正确的结局）。
                    completeTurn(turnId, finalText, finalThink, generation)
                    // 收尾之后才提示「可能不完整」，绝不因此中断 agent 循环。
                    val softHint = when {
                        brokenMidway -> "上游连接中途断开" to
                            "已收到 ${finalText.length} 字并已完整保留；如需更长的回答可点重试续写。"
                        finishReason.equals("length", true) -> "达到模型输出上限" to
                            "上游因 max_tokens / 长度限制截断，已收到 ${finalText.length} 字；可点重试续写。"
                        parseFails != 0 -> "部分内容在传输中丢失" to
                            "有 $parseFails 个流数据块解析失败，其余 ${finalText.length} 字已完整保留。"
                        else -> null
                    }
                    if (softHint != null) {
                        runOnUiThread {
                            runCatching {
                                showChatErrorBanner(
                                    title = softHint.first,
                                    detail = softHint.second,
                                    onRetry = java.lang.Runnable { retryTurn(turnId) },
                                    onDetail = java.lang.Runnable {
                                        showRequestErrorDialog(
                                            turnId, generation,
                                            java.io.IOException(softHint.first + "（已保留已收到内容）"), true,
                                        )
                                    },
                                )
                            }
                        }
                    }
                    return
                }

                val marker = calls.joinToString("\n") { "<tool_call>{\"name\":\"${it.name}\",\"arguments\":${it.argumentsJson}}</tool_call>" }
                // 这一轮的思考内容必须跟着 toolintent 一起落到存储里，否则下一轮
                // 回放时那条 assistant 消息没有 reasoning_content，网关 400。
                val roundThinking = allParts.filter { it.type == "reasoning" }.joinToString("\n\n") { it.text }.trim()
                ChatStore.appendAssistantTools(this, session.id, marker, roundThinking)
                // 当前工具调用由 agent loop 处理。
                roundStats?.let { it.steps += 1 }   // nerd line 的「N 步」
                val callIds = calls.mapIndexed { i, c -> c.id.ifBlank { "call_$i" } }
                calls.forEachIndexed { i, c ->
                    val callId = callIds[i]
                    val (added, removed) = completeToolLineStats(c.name, c.argumentsJson)
                    val existing = allParts.indexOfLast {
                        it.type == "tool" && (
                            it.toolCallId == callId ||
                                (it.toolCallId.startsWith("stream_") && it.toolName == c.name)
                            )
                    }
                    val next = ChatStore.Part(
                        type = "tool",
                        toolCallId = callId,
                        toolName = c.name,
                        toolArguments = c.argumentsJson,
                        addedLines = added,
                        removedLines = removed,
                        running = true,
                    )
                    if (existing >= 0) allParts[existing] = next else allParts.add(next)
                }
                ChatStore.setAssistantPartsCached(this, session.id, turnId, allParts.toList(), complete = false)
                runOnUiThread { refreshComposeMessages() }

                val transientImageResults = mutableMapOf<String, String>()
                calls.forEachIndexed { i, c ->
                    // ⚠ ask_user 会阻塞等用户答题（AskUserHub）。阻塞期间：
                    //   1) 每秒把 UI 状态刷一次，让「停止生成」按钮仍然可用；
                    //   2) abortRequested / AskUserHub.cancel 任一触发就打断等待。
                    // 这样既保住 RikkaHub 的「AI 停下来问、用户答完继续」语义，
                    // 又不会把请求线程永久挂住。
                    val result = if (c.name == "ask_user") {
                        var done = false
                        var res: ToolResult? = null
                        val fan = Thread {
                            res = toolRegistry.execute(c)
                            done = true
                        }
                        fan.isDaemon = true
                        fan.start()
                        while (!done) {
                            if (abortRequested) {
                                AskUserHub.cancel()
                                break
                            }
                            runOnUiThread { refreshComposeMessages() }
                            try { Thread.sleep(1000) } catch (_: InterruptedException) { }
                        }
                        res ?: ToolResult(callIds[i], c.name, "{\"success\":false,\"cancelled\":true}")
                    } else {
                        toolRegistry.execute(c)
                    }
                    if (com.agentpad.workspace.ai.ImageGenService.extractDataUrl(result.content) != null) {
                        transientImageResults[callIds[i]] = result.content
                    }
                    val idx = allParts.indexOfLast { it.type == "tool" && it.toolCallId == callIds[i] }
                    if (idx >= 0) allParts[idx] = allParts[idx].copy(toolResult = com.agentpad.workspace.ai.ImageGenService.stripDataUrl(result.content), running = false)
                    ChatStore.setAssistantPartsCached(this, session.id, turnId, allParts.toList(), complete = false)
                    runOnUiThread { refreshComposeMessages() }
                }

                val assistantTurn = JSONObject().put("role", "assistant").put("content", marker)
                val declaredCalls = JSONArray()
                calls.forEachIndexed { i, c ->
                    declaredCalls.put(JSONObject()
                        .put("id", callIds[i])
                        .put("type", "function")
                        .put("function", JSONObject().put("name", c.name).put("arguments", c.argumentsJson)))
                }
                assistantTurn.put("tool_calls", declaredCalls)
                loopMessages.put(assistantTurn)
                calls.forEachIndexed { i, item ->
                    val res = allParts.firstOrNull { it.type == "tool" && it.toolCallId == callIds[i] }?.toolResult.orEmpty()
                    val imgMsg = com.agentpad.workspace.ai.ImageGenService
                        .toolMessageWithImage(callIds[i], item.name, transientImageResults.remove(callIds[i]) ?: res)
                    loopMessages.put(imgMsg ?: JSONObject().put("role", "tool").put("tool_call_id", callIds[i]).put("name", item.name).put("content", res))
                }
                // Follow-up round reuses the same callback so its thinking
                // also streams into the bubble instead of landing at once.
                response = post(api, loopMessages, true, turnId) { live ->
                    liveRound = live
                    publishLive()
                }
                calls = ToolProtocol.extractToolCalls(response)
            }
        } catch (error: Exception) {
            if (abortRequested) return
            val msg = error.message ?: ""
            if (!forceReasoningContext && msg.contains("reasoning_content") && msg.contains("passed back")) {
                forceReasoningContext = true
                ChatStore.saveReasoningInContext(this, true)
                runOnUiThread { runCatching { Toast.makeText(this, "检测到思考模式：已自动开启思考回传并重试", Toast.LENGTH_LONG).show() } }
                try {
                    // 关键：重试必须用"开启了思考回传"重建成的新请求体。
                    // 直接复用旧 loopMessages 会原样再撞一次 400，用户看到的就是反复失败。
                    loopMessages = JSONArray(conversationJson().toString())
                    var rTurn = assistantTurnId
                    // Retry path keeps its own committed list + live tail, so its
                    // rounds also stream token-by-token.
                    val rParts = mutableListOf<ChatStore.Part>()
                    var rLive: List<ChatStore.Part> = emptyList()
                    fun publishRLive() {
                        runCatching {
                            ChatStore.setAssistantPartsCached(
                                this, session.id, rTurn, rParts + rLive, complete = false,
                            )
                        }
                        // 同样走节流，重试路径也是逐 token 回调
                        requestStreamRefresh()
                    }
                    var rResponse = post(api, loopMessages, true, rTurn) { live ->
                        rLive = live
                        publishRLive()
                    }
                    var rCalls = ToolProtocol.extractToolCalls(rResponse)
                    while (true) {
                        if (abortRequested) return
                        val (body, fold) = normalizeAnswer(
                            rResponse.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content") ?: "",
                            sanitize(rResponse.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("_streamed_reasoning") ?: ""),
                            hasToolCalls = rCalls.isNotEmpty()
                        )
                        // ⚠ 关键修复（2026-10-19）：重试路径原先直接
                        //   rLive = emptyList(); rParts.add(清洗后的 body)
                        // 等于把「已经流式显示的原文」换成 cleanAssistantText 二次
                        // 加工的结果。一旦清洗把它删空，气泡整段消失。
                        // 现在优先用这一轮真实的流式 parts（未清洗），只有拿不到
                        // _parts（非流式回包）时才退回清洗后的 body/fold。
                        val rMessage = rResponse.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                        val rawRoundParts = runCatching {
                            val arr = rMessage?.optJSONArray("_parts")
                            buildList {
                                if (arr != null) for (i in 0 until arr.length()) {
                                    val o = arr.optJSONObject(i) ?: continue
                                    val t = o.optString("type", "text")
                                    val tx = o.optString("text")
                                    if (tx.isNotEmpty() || t == "tool") add(ChatStore.Part(
                                        type = t,
                                        text = tx,
                                        toolCallId = o.optString("toolCallId"),
                                        toolName = o.optString("toolName"),
                                        toolArguments = o.optString("toolArguments"),
                                        toolResult = o.optString("toolResult"),
                                        addedLines = o.optInt("addedLines", 0),
                                        removedLines = o.optInt("removedLines", 0),
                                        running = o.optBoolean("running", false),
                                    ))
                                }
                            }
                        }.getOrDefault(emptyList())
                        rLive = emptyList()
                        if (rawRoundParts.isNotEmpty()) {
                            rParts.addAll(rawRoundParts)
                        } else {
                            if (fold.isNotBlank()) rParts.add(ChatStore.Part("reasoning", text = fold))
                            if (body.isNotBlank()) rParts.add(ChatStore.Part("text", text = body))
                        }
                        ChatStore.setAssistantPartsCached(this, session.id, rTurn, rParts.toList(), complete = rCalls.isEmpty())
                        runOnUiThread { refreshComposeMessages() }
                        if (rCalls.isEmpty()) {
                            val rStreamed = rParts.filter { it.type == "text" }
                                .joinToString("\n\n") { it.text }.trim()
                            val rFinal = rStreamed.ifBlank { body }
                            val rThink = rParts.filter { it.type == "reasoning" }
                                .joinToString("\n\n") { it.text }.trim().ifBlank { fold }
                            if (rFinal.isBlank() && rThink.isBlank()) {
                                // 同主路径：200 却全空 = 失败，绝不写占位文字进历史。
                                failTurn(rTurn, generation, IllegalStateException("上游返回成功但正文为空（可能是中转站掉包或内容被过滤）。"))
                                return
                            }
                            // ★ 同主路径：上游中途掐断但已有内容 → 正常收尾 + 软提示，
                            //   不要走 failTurn 把已经流出来的半截回答判成失败。
                            val rBroken = rMessage?.optBoolean("_stream_broken_midway") == true
                            val rFails = rMessage?.optInt("_parse_failures", 0) ?: 0
                            val rFinish = rMessage?.optString("_finish_reason").orEmpty()
                            completeTurn(rTurn, rFinal, rThink, generation)
                            // 与主路径一致：可能不完整只做软提示，不打断 turn。
                            val rHint = when {
                                rBroken -> "上游连接中途断开" to
                                    "已收到 ${rFinal.length} 字并已完整保留；如需更长的回答可点重试续写。"
                                rFinish.equals("length", true) -> "达到模型输出上限" to
                                    "上游因 max_tokens / 长度限制截断，已收到 ${rFinal.length} 字；可点重试续写。"
                                rFails != 0 -> "部分内容在传输中丢失" to
                                    "有 $rFails 个流数据块解析失败，其余 ${rFinal.length} 字已完整保留。"
                                else -> null
                            }
                            if (rHint != null) {
                                runOnUiThread {
                                    runCatching {
                                        showChatErrorBanner(
                                            title = rHint.first,
                                            detail = rHint.second,
                                            onRetry = java.lang.Runnable { retryTurn(rTurn) },
                                        )
                                    }
                                }
                            }
                            return
                        }
                        val marker = rCalls.joinToString("\n") { "<tool_call>{\"name\":\"${it.name}\",\"arguments\":${it.argumentsJson}}</tool_call>" }
                        // 重试路径同样要把这一轮思考带进 toolintent，否则下一轮继续 400。
                        val rRoundThinking = rParts.filter { it.type == "reasoning" }.joinToString("\n\n") { it.text }.trim()
                        ChatStore.appendAssistantTools(this, session.id, marker, rRoundThinking)
                        val callIdsR = rCalls.mapIndexed { i, c -> c.id.ifBlank { "call_$i" } }
                        rCalls.forEachIndexed { i, c ->
                            val callId = callIdsR[i]
                            val (added, removed) = completeToolLineStats(c.name, c.argumentsJson)
                            val existing = rParts.indexOfLast {
                                it.type == "tool" && (
                                    it.toolCallId == callId ||
                                        (it.toolCallId.startsWith("stream_") && it.toolName == c.name)
                                    )
                            }
                            val next = ChatStore.Part(
                                type = "tool",
                                toolCallId = callId,
                                toolName = c.name,
                                toolArguments = c.argumentsJson,
                                addedLines = added,
                                removedLines = removed,
                                running = true,
                            )
                            if (existing >= 0) rParts[existing] = next else rParts.add(next)
                        }
                        ChatStore.setAssistantPartsCached(this, session.id, rTurn, rParts.toList(), complete = false)
                        runOnUiThread { refreshComposeMessages() }
                        val declared = JSONArray()
                        rCalls.forEachIndexed { i, c ->
                            declared.put(JSONObject().put("id", callIdsR[i]).put("type", "function").put("function", JSONObject().put("name", c.name).put("arguments", c.argumentsJson)))
                        }
                        val assistantTurn = JSONObject().put("role", "assistant").put("content", marker).put("tool_calls", declared)
                        loopMessages.put(assistantTurn)
                        rCalls.forEachIndexed { i, c ->
                            val result = toolRegistry.execute(c)
                            val idx = rParts.indexOfLast { it.type == "tool" && it.toolCallId == callIdsR[i] }
                            if (idx >= 0) rParts[idx] = rParts[idx].copy(toolResult = com.agentpad.workspace.ai.ImageGenService.stripDataUrl(result.content), running = false)
                            ChatStore.setAssistantPartsCached(this, session.id, rTurn, rParts.toList(), complete = false)
                            runOnUiThread { refreshComposeMessages() }
                            val imgMsgR = com.agentpad.workspace.ai.ImageGenService
                                .toolMessageWithImage(callIdsR[i], c.name, result.content)
                            loopMessages.put(imgMsgR ?: JSONObject().put("role", "tool").put("tool_call_id", callIdsR[i]).put("name", c.name).put("content", result.content))
                        }
                        rTurn = ChatStore.addAssistantTurn(this, session.id).id
                        rResponse = post(api, loopMessages, true, rTurn) { live ->
                            rLive = live
                            publishRLive()
                        }
                        rCalls = ToolProtocol.extractToolCalls(rResponse)
                    }
                } catch (retryError: Exception) {
                    // ⚠ 2026-11-13：这里原来写的是
                    //   completeTurn(assistantTurnId, "⚠ 请求失败（已重试）：$detail", ...)
                    // 那就是把报错文本当成 assistant 正文落盘 —— 下一轮请求整段
                    // 带上去，模型把「HTTP 500」当上下文，越聊越歪。
                    // 现在改走提示框：一个字都不进 session。
                    failTurn(assistantTurnId, generation, retryError)
                    return
                }
            }
            runOnUiThread {
                // ⚠ 2026-11-13 主人要求：**报错不许污染上下文**。
                //
                // 旧实现（历史注释记录的就是当时现场）：
                //   persisted = 已落盘的 content
                //   text = if (persisted.isNotBlank()) persisted else "⚠ 请求失败：$msg"
                //   updateAssistantTurn(text)
                // 两个死症：
                //   1) 把「⚠ 请求失败：HTTP 500…」当 assistant 正文写进 session，
                //      下一轮请求整段带上去 → 上下文被污染；
//

                // 现在：正文已流出 → 只把流式态收成完成态，内容原样保留；
                //       一个字没有 → 直接删掉空占位（不留空气泡进历史）；
                //       错误只走提示框，一个字都不落盘。
                failTurn(assistantTurnId, generation, error)
            }
        }
    }

    /**
     * 请求彻底失败（重试 5 次仍失败）后的收尾 —— **错误不进上下文**。
     *
     * 对齐参考源码 RikkaHub 的错误呈现路径：
     *   `service/ChatService.kt:155-169` 把失败塞进 `_errors: StateFlow<List<ChatError>>`，
     *   由 `ui/components/ui/ErrorCard.kt:16-54 & 56-99` 在对话上方渲染红色卡片，
     *   卡片只显示 `error.error.message`，**从不写进消息列表、从不进入下一次请求**。
     * 我们这里没有 ChatError 流，改用等价的 AlertDialog（项目里到处都在用它）。
     *
     * 同时按主人要求加「重试」按钮，对应参考实现 `MediaCreationService.retry()`
     * 那种「失败可一键重发」的语义。
     */
    private fun failTurn(assistantTurnId: String, generation: Int, error: Throwable) = runOnUiThread {
        if (requestGeneration != generation) return@runOnUiThread
        val node = ChatStore.loadSession(this, session.id)?.messages
            ?.firstOrNull { it.id == assistantTurnId }
        val hasVisible = node != null && (
            node.content.isNotBlank() ||
                node.thinking.isNotBlank() ||
                node.parts.any { it.type == "text" && it.text.isNotBlank() }
            )
        busy = false
        setBusyUi(false)
        roundStats = null
        if (hasVisible) {
            // 半截正文留给用户看，但把 kind 从 "snapshot"(流式中) 收成完成态。
            runCatching { ChatStore.setAssistantStreaming(this, session.id, assistantTurnId, false) }
        } else if ((node?.alternatives?.size ?: 0) > 0) {
            // 「重新生成」失败：这条消息身上挂着旧分支，直接删会把分支一起丢掉。
            // 保留消息壳、内容清空即可 —— 空 assistant 消息在 conversationJson()
            // 里会被显式跳过（`m.role == "assistant" && content 空 && parts 空` → Unit），
            // 所以它既不会污染上下文，也不会丢失历史分支。
            runCatching {
                ChatStore.replaceMessage(
                    this, session.id,
                    node!!.copy(content = "", thinking = "", stats = "", parts = emptyList(), kind = "text"),
                )
            }
        } else {
            // 完全没内容 → 删掉空占位，绝不让「空气泡」留在历史里。
            runCatching { ChatStore.removeAssistantTurn(this, session.id, assistantTurnId) }
        }
        refreshComposeMessages()
        runCatching { refreshPlanPanel() }
        runCatching { WorkingBubble.stopIfShowing(this, session.id) }
        // 收尾后副标题恢复模型名（重试提示是临时占位）。
        runCatching { refreshTopBarSubtitle() }
        // ⚠ 失败**不再自动补「继续」**：那会往历史里塞用户消息，同样属于污染上下文。
        // 续跑与否交给提示框上的「重试」按钮，由用户决定。
        runCatching { com.agentpad.workspace.ai.ChatErrorLog.record(this, error, "turn") }
        showChatErrorBanner(
            title = errorTitleOf(error),
            detail = errorDetailOf(error, hasVisible),
            onRetry = java.lang.Runnable { retryTurn(assistantTurnId) },
            onDetail = java.lang.Runnable { showRequestErrorDialog(assistantTurnId, generation, error, hasVisible) },
        )
    }

    /**
     * 报错提示框 —— 就是参考源码 ErrorCard 的原生版。
     *
     * 内容只做一件事：把 `error.message` 原样摊给用户看（照抄 ErrorCard.kt:93-98
     * 的 `text = error.error.message ?: "Unknown error"`），
     * 再给三个动作：重试 / 复制错误 / 关闭。
     */
    // ---- 错误浮条（照 RikkaHub 3.2.0 ErrorCard 的语义：不打断输入，可重试 / 看详情）----

    private var chatErrorBanner: android.view.View? = null

    private fun errorTitleOf(error: Throwable): String = when {
        error is java.net.UnknownHostException -> "网络不可达"
        error is java.net.SocketTimeoutException -> "请求超时（上游长时间无响应）"
        error.message.orEmpty().contains("提前断开", true) -> "上游断开，回答不完整"
        error.message.orEmpty().contains("解析失败", true) -> "部分内容在传输中丢失"
        error is java.io.IOException -> "网络中断"
        else -> "请求失败"
    }

    private fun errorDetailOf(error: Throwable, hasVisible: Boolean): String {
        val base = (error.message ?: error.javaClass.simpleName).take(500)
        return if (hasVisible) base + "\n（本轮已收到的内容已保留在对话里）" else base
    }

    /** 重试：用同一个 assistant 占位重跑，保留已有分支。 */
    private fun retryTurn(assistantTurnId: String) {
        if (busy) return
        busy = false
        val node = ChatStore.loadSession(this, session.id)?.messages?.firstOrNull { it.id == assistantTurnId }
        if (node == null) {
            startTurn()
        } else {
            val oldBranches = (node.alternatives + node.copy(alternatives = emptyList(), selectIndex = 0))
                .filter { it.content.isNotBlank() || it.parts.isNotEmpty() || it.thinking.isNotBlank() }
            startTurn(regenerateNodeId = assistantTurnId, regenerateBranches = oldBranches)
        }
    }

    private fun dismissChatErrorBanner() {
        val v = chatErrorBanner
        chatErrorBanner = null
        runCatching { v?.let { vv -> (vv.parent as? android.view.ViewGroup)?.removeView(vv) } }
    }

    /** 非阻塞错误浮条：贴在内容区顶部，带 重试 / 详情 / 复制 / 关闭。 */
    private fun showChatErrorBanner(
        title: String,
        detail: String,
        onRetry: java.lang.Runnable? = null,
        onDetail: java.lang.Runnable? = null,
    ) {
        runCatching {
            dismissChatErrorBanner()
            val d = resources.displayMetrics.density
            fun dp(v: Int): Int = (v * d).toInt()
            val card = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(10))
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(0xF7FFF2F0.toInt())
                    setStroke(dp(1), 0x55D33025)
                }
            }
            card.addView(android.widget.TextView(this).apply {
                text = title
                setTextColor(0xFFB3261E.toInt())
                textSize = 13.5f
                setTypeface(Typeface.DEFAULT, android.graphics.Typeface.BOLD)
            })
            card.addView(android.widget.TextView(this).apply {
                text = detail
                setTextColor(0xFF7A2C26.toInt())
                textSize = 11.5f
                maxLines = 6
                setPadding(0, dp(4), 0, 0)
            })
            val row = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.END
                setPadding(0, dp(4), 0, 0)
            }
            fun action(label: String, act: java.lang.Runnable) {
                row.addView(android.widget.TextView(this).apply {
                    text = label
                    textSize = 12.5f
                    setTextColor(0xFFB3261E.toInt())
                    setPadding(dp(12), dp(6), dp(4), dp(6))
                    setOnClickListener { act.run() }
                })
            }
            if (onRetry != null) action("重试", java.lang.Runnable { dismissChatErrorBanner(); onRetry.run() })
            if (onDetail != null) action("详情", java.lang.Runnable { onDetail.run() })
            action("复制", java.lang.Runnable {
                runCatching {
                    val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("error", title + "\n" + detail))
                    toastShort("错误信息已复制")
                }
            })
            action("关闭", java.lang.Runnable { dismissChatErrorBanner() })
            card.addView(row)
            val lp = android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = android.view.Gravity.TOP
                setMargins(dp(10), dp(72), dp(10), 0)
            }
            addContentView(card, lp)
            chatErrorBanner = card
        }.onFailure { runCatching { toastShort(title + "：" + detail) } }
    }

    private fun showRequestErrorDialog(
        assistantTurnId: String,
        generation: Int,
        error: Throwable,
        hasVisibleContent: Boolean,
    ) {
        if (isFinishing) return
        val detail = (error.message ?: error.javaClass.simpleName).take(1200)
        val title = when {
            error is java.net.UnknownHostException -> "网络不可达"
            error is java.net.SocketTimeoutException -> "请求超时"
            detail.contains("HTTP 4", true) -> "请求被拒绝"
            else -> "请求失败（已重试 $MAX_API_RETRIES 次）"
        }
        // 附上重试轨迹，用户/开发者一眼能看出是不是反复撞同一个 4xx。
        val body = buildString {
            append(detail)
            append("\n\n— 已自动重试 $MAX_API_RETRIES 次仍未成功")
            if (hasVisibleContent) append("（本轮已有部分内容保留在对话里）")
            append("\n错误信息不会写入对话上下文，下一轮请求不会带上它。")
        }
        runCatching {
            AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(body)
                .setPositiveButton("重试") { _, _ ->
                    if (busy) return@setPositiveButton
                    busy = false
                    // 重试 = 用同一个 turn id 重跑本回合。错误没进上下文，重建的请求体是干净的。
                    // ⚠ 分支不能丢：这是「重新生成」失败时，旧的几条回复还挂在 alternatives 上。
                    // 直接调 startTurn(id, emptyList()) 会把它们清空，等于烧掉历史分支。
                    val node = ChatStore.loadSession(this, session.id)?.messages
                        ?.firstOrNull { it.id == assistantTurnId }
                    if (node == null) {
                        // failTurn 已经把「完全没内容的空气泡」删掉了，
                        // 此时没有节点可复用 → 走普通发送路径新建一条 assistant 占位。
                        startTurn()
                    } else {
                        val oldBranches =
                            (node.alternatives + node.copy(alternatives = emptyList(), selectIndex = 0))
                                .filter { it.content.isNotBlank() || it.parts.isNotEmpty() || it.thinking.isNotBlank() }
                        startTurn(regenerateNodeId = assistantTurnId, regenerateBranches = oldBranches)
                    }
                }
                .setNeutralButton("复制错误") { _, _ ->
                    runCatching {
                        val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("error", body))
                        toastShort("错误信息已复制")
                    }
                }
                .setNegativeButton("关闭", null)
                .setCancelable(true)
                .show()
        }.onFailure {
            // 极端情况（Activity 正在销毁）兜底成 Toast，绝不让用户什么都看不到。
            runCatching { toastShort("请求失败：$detail") }
        }
    }

    /** Finish a round: persist the final answer + stats, release the busy state. */
    private fun completeTurn(assistantTurnId: String, content: String, reasoning: String, generation: Int) = runOnUiThread {
        if (!busy || requestGeneration != generation) return@runOnUiThread
        // ⚠ 关键修复（2026-10-19）：这里**绝不能再清洗一次**。
        // content 已经是 request() 拼好的落盘文本，而 parts 在 post() 收尾时
        // 也已统一 clean 过。在这里再跑一次 normalizeAnswer ->
        // cleanAssistantText，会把已经流式显示完的正文做第二次裁剪：
        //   - 正文里出现 <tool_call> 片段 → 从该处起全删；
        //   - 正文里出现 {"name":...,"arguments":...} → stripBareToolJson 整块删；
        //   - 清洗后变空 → normalizeAnswer 返回 "" to think，正文归零。
        // 用户看到的就是「正文明明已经流出来了，一结束就被 App 吞了」。
        // 收尾只做「是否完成」判定，不再二次改写正文。
        val cleanContent = content
        val cleanReasoning = reasoning
        val finalStats = roundStats?.let { s ->
            s.elapsedMs = System.currentTimeMillis() - s.startedAt
            formatStats(s, running = false)
        }.orEmpty()
        ChatStore.updateAssistantTurn(this, session.id, assistantTurnId, cleanContent, thinking = cleanReasoning, stats = finalStats, complete = true)
        roundStats = null
        busy = false
        setBusyUi(false)
        runCatching { WorkingBubble.stopIfShowing(this, session.id) }
        refreshComposeMessages()
        runCatching { refreshPlanPanel() }
        runCatching { maybeAutoTitle() }
        // 回合结束后检查是否需要自动压缩：此时本轮的 user + assistant 都已经落盘，
        // 上下文体积才是「真实值」；压出来的摘要下一次请求立刻生效。
        // 放在 busy=false 之后，不会阻塞用户看到回复。
        runCatching { maybeAutoCompress() }
    }

    // ── AI 自动命名会话标题 ───────────────────────────────────────────────
    //
    // 触发时机：第 1 轮对话真正收尾之后（completeTurn 里 done || 不再自动继续）。
    // 触发条件：本会话从未自动命名过，且用户没手动改过标题。
    // 做法：把「用户第一句 + AI 首轮回复（截断）」丢给模型，只要求它回一个短标题。
    // 失败静默：网络/解析失败一律不打扰用户，标题保持占位，用户可随时手改。

    /** 已发起过自动命名（防重入，避免同一次收尾被重复触发）。 */
    @Volatile private var autoTitleRunning = false

    private fun maybeAutoTitle(force: Boolean = false) {
        if (autoTitleRunning) return
        // Project mode is shown by its icon. All modes can generate a content-based title.
        if (!force) {
            if (ChatStore.isTitleAutoGenerated(this, session.id)) return
            if (ChatStore.isTitleLocked(this, session.id)) return
            // 至少要有一轮完整往来，否则模型没素材可总结。
            val hasReply = ChatStore.loadSession(this, session.id)
                ?.messages?.any { it.role == "assistant" && it.content.isNotBlank() } == true
            if (!hasReply) return
        } else {
            // 手动触发也尊重「用户已经改过名字」这一事实
            if (ChatStore.isTitleLocked(this, session.id)) {
                Toast.makeText(this, "标题已手动设置，未覆盖", Toast.LENGTH_SHORT).show()
                return
            }
        }
        val sid = session.id
        autoTitleRunning = true
        Thread {
            val title = runCatching { requestAutoTitle() }.getOrNull()
            runOnUiThread {
                autoTitleRunning = false
                if (!title.isNullOrBlank()) {
                    val ok = ChatStore.applyAutoTitle(this, sid, title)
                    if (ok) {
                        refreshChatTitle()
                        Toast.makeText(this, "标题已自动生成：$title", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }.start()
    }

    /** 组一段极简对话素材，请求模型返回一个标题（非流式，短超时）。
     *
     * 参考 RikkaHub `ChatService.generateTitle` + `TitleSummary.kt`：
     *  - 素材取最近 4 条消息，每条截断 500 字（不是只取第一条）
     *  - 提示词用编号约束 + <content> 包裹
     *  - ⚠ 后台任务必须显式关闭思考，否则模型把「我要起标题…」的思考当正文返回
     *    （真机踩过：标题变成「我们需要回答标题。需要为对话起标题。中文不超」）
     */
    private fun requestAutoTitle(): String? {
        val history = ChatStore.loadSession(this, session.id)?.messages ?: return null
        if (history.isEmpty()) return null

        val api = ChatStore.api(this)
        if (api.first.isBlank() || api.second.isBlank() || api.third.isBlank()) return null

        // 素材：最近 4 条，每条最多 500 字，附件转成占位符。
        val content = history.takeLast(4).joinToString("\n\n") { m ->
            val role = when (m.role) {
                "user" -> "User"
                "assistant" -> "Assistant"
                else -> "System"
            }
            val body = m.content
                .replace(Regex("(?s)ATTACHMENT_JSON:.*"), "[附件]")
                .trim()
                .take(500)
            if (body.isBlank()) "" else "[$role]: $body"
        }.trim()
        if (content.isBlank()) return null

        // 与 RikkaHub DEFAULT_TITLE_PROMPT 对齐的模板。
        val prompt = buildString {
            appendLine("I will give you some dialogue content in the <content> block.")
            appendLine("You need to summarize the conversation between user and assistant into a short title.")
            appendLine("1. The title language should be consistent with the user's primary language")
            appendLine("2. Do not use punctuation or other special symbols")
            appendLine("3. Reply directly with the title, no explanation, no thinking")
            appendLine("4. The title should not exceed 10 characters")
            appendLine()
            appendLine("<content>")
            appendLine(content)
            appendLine("</content>")
        }

        val conn = (URL(api.first.trimEnd('/') + "/chat/completions").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 15_000
            readTimeout = 45_000
            setRequestProperty("Authorization", "Bearer ${api.second}")
            setRequestProperty("Content-Type", "application/json")
        }
        try {
            val body = JSONObject()
                .put("model", api.third)
                .put("stream", false)
                .put("max_tokens", 64)
                // ⚠ 关键：后台任务一律关闭思考。不传这个，模型会把 reasoning
                // 内容写进 content，标题就会变成一段自问自答。
                .put("thinking", JSONObject().put("type", "disabled"))
                .put("reasoning_effort", "none")
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode !in 200..299) return null
            val resp = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val raw = resp.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                ?.optString("content").orEmpty().trim()
            if (raw.isBlank()) return null
            // 对齐 RikkaHub：只取正文（toText().trim() 语义），不做内容判定。
            return raw.lineSequence().firstOrNull { it.isNotBlank() }
                ?.replace(Regex("^(标题|Title)\\s*[:：]\\s*"), "")
                ?.trim()
                ?.takeIf { it.isNotBlank() }
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    /**
     * 带自动重试的请求入口（主人 2026-11-13 要求：失败自动重试 5 次）。
     *
     * 对齐参考源码 RikkaHub `ai/agent/Retry.kt` 的 `withRetry(RetryPolicy.NETWORK)`：
     *   `AgentLoop.kt:106` 把整个「一次 provider 调用」包在 withRetry 里，
     *   失败时发 `AgentEvent.Retrying`（`ChatService.kt:19-22` 变成 processingStatus 提示），
     *   退避 = initialDelay * (1 shl (retries-1))（Retry.kt:34），
     *   并且每次重试都**从头重放本步**，不会把两次尝试的输出接在一起
     *   （`AgentLoop.kt:107-109` 注：各次尝试共用同一个消息 id，调用方直接覆盖）。
     *
     * 这里把次数按主人要求提到 5，退避 1s→2s→4s→8s→8s。
     * 重试只重放一次请求：postOnce 内部的 parts 是局部变量，
     * 新一次尝试会整段覆盖上一尝试的 live tail，不会拼接半截输出。
     */
    private fun post(
        api: Triple<String, String, String>,
        messages: JSONArray,
        stream: Boolean,
        assistantTurnId: String,
        onLiveParts: ((List<ChatStore.Part>) -> Unit)? = null,
    ): JSONObject {
        var lastError: Exception? = null
        for (attempt in 0..MAX_API_RETRIES) {
            if (abortRequested) throw InterruptedException("aborted")
            try {
                val r = postOnce(api, messages, stream, assistantTurnId, onLiveParts)
                // 重试成功后把副标题从「重试 n/5…」恢复成模型名（参考实现里
                // ChatService.kt:403-404 收到新内容就把 processingStatus 清空）。
                runOnUiThread {
                    if (!isFinishing) runCatching { refreshTopBarSubtitle() }
                }
                return r
            } catch (e: Exception) {
                if (e is InterruptedException) throw e
                lastError = e
                if (!isRetryableError(e) || attempt >= MAX_API_RETRIES) throw e
                // 参考实现语义（AgentLoop.kt:107-109）：重试时**本步从头重放**，
                // 上一次尝试流出来的半截内容必须整段丢掉，不能和新尝试拼接。
                // 这里把 live tail 清空 → 调用方落盘的只剩已提交的 allParts。
                runCatching { onLiveParts?.invoke(emptyList()) }
                // 1-based：第 N 次重试（共 MAX_API_RETRIES 次）
                notifyRetrying(attempt + 1, MAX_API_RETRIES, e)
                val wait = RETRY_DELAYS_MS[attempt.coerceAtMost(RETRY_DELAYS_MS.size - 1)]
                try {
                    Thread.sleep(wait)
                } catch (_: InterruptedException) {
                    throw InterruptedException("aborted")
                }
            }
        }
        throw lastError ?: IllegalStateException("请求失败")
    }

    /**
     * 哪些错误值得重试。
     *
     * 参考实现只重试 IOException（`Retry.kt:5` `retryOn = { it is IOException }`），
     * 4xx「请求本身非法」不重试（`AgentLoopTest` 里明确断言
     * `errors other than network failures are not retried`）。这里按同一原则，
     * 但把 HTTP 5xx / 429 也算进去 —— 那是上游抖动，重试有意义。
     */
    private fun isRetryableError(e: Throwable): Boolean {
        if (e is InterruptedException) return false
        // 连不上、读到一半断开、DNS 失败：一律重试
        if (e is java.io.IOException) return true
        val m = e.message.orEmpty()
        if (m.contains("timeout", true) || m.contains("timed out", true)) return true
        if (m.contains("Connection reset", true)) return true
        if (m.contains("unexpected end of stream", true)) return true
        if (m.contains("Broken pipe", true)) return true
        // HTTP 状态码：5xx / 429 / 408 可重试；其它 4xx 是请求非法，重试只会再撞一次
        val code = Regex("HTTP\\s+(\\d{3})").find(m)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        if (code > 0) return code >= 500 || code == 429 || code == 408
        // kami 网关业务错误恒 200，凭据/余额问题重试无意义
        if (m.contains("官方模型：")) {
            return !(m.contains("余额") || m.contains("登录") || m.contains("密钥") ||
                m.contains("key", true) || m.contains("未授权") || m.contains("过期"))
        }
        return true
    }

    /**
     * 重试中的状态提示：顶栏副标题显示「重试 2/5…」，
     * 对应参考实现 `ChatService.retryStatus()`（ChatService.kt:36-48，
     * 按 UnknownHost / Timeout / Disconnected 给不同文案）。
     * 一句话就恢复，不能留着占位。
     */
    private fun notifyRetrying(retry: Int, maxRetries: Int, cause: Throwable) {
        val why = when {
            cause is java.net.UnknownHostException -> "网络不可达"
            cause is java.net.SocketTimeoutException -> "请求超时"
            cause.message?.contains("timeout", true) == true -> "请求超时"
            else -> "连接中断"
        }
        runOnUiThread {
            if (isFinishing) return@runOnUiThread
            topBarSubtitle.value = "$why，正在重试 $retry/$maxRetries…"
        }
        try {
            Thread.sleep(60)
        } catch (_: InterruptedException) {
        }
    }

    /** Streams one request. [onLiveParts] receives THIS request's accumulated
     *  parts tail on every meaningful chunk so the caller can merge it with the
     *  already-committed rounds and repaint. */
    private fun postOnce(
        api: Triple<String, String, String>,
        messages: JSONArray,
        stream: Boolean,
        assistantTurnId: String,
        onLiveParts: ((List<ChatStore.Part>) -> Unit)? = null,
    ): JSONObject {
        if (abortRequested) throw InterruptedException("aborted")
        val conn = (URL(api.first.trimEnd('/') + "/chat/completions").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true; connectTimeout = 20_000
            readTimeout = if (stream) STREAM_READ_TIMEOUT_MS else 120_000
            setRequestProperty("Authorization", "Bearer ${api.second}"); setRequestProperty("Content-Type", "application/json"); setRequestProperty("Accept", if (stream) "text/event-stream" else "application/json")
        }
        activeConnections.add(conn)
        try {
            if (abortRequested) throw InterruptedException("aborted")
            val specs = toolRegistry.specs()
            val body = JSONObject().put("model", api.third).put("messages", messages).put("stream", stream)
            // OpenAI 原生 tool call：tools + tool_choice 必须成对出现。
            // 照 Operit OpenAIProvider 的做法（jsonObject.put("tool_choice", "auto")），
            // 否则部分中转站会忽略 tools、退回「纯文本回答」，模型再也不调工具。
            if (specs.isNotEmpty()) {
                body.put("tools", ToolProtocol.buildToolsJson(specs))
                body.put("tool_choice", "auto")
            }
            // 思考模式开关（按 DeepSeek 官方文档）：
            //   thinking: {"type":"enabled"|"disabled"}
            //   reasoning_effort: none | low | high | max   （none = 关闭思考）
            //
            // ⚠ 旧实现把 OFF 映射成 "low"（注释说"OpenAI 兼容端点拒绝 none"），
            // 但 low 是【开启】思考模式——用户点「关闭」反而打开思考，随后所有
            // 历史 assistant 消息都缺 reasoning_content，第一个字就 400。
            // 现在严格按官方语义传，并把 AUTO 也显式钉成 disabled，
            // 避免服务端默认 enabled 导致普通对话也被要求回传思考内容。
            when (reasoningLevel) {
                ReasoningLevel.OFF, ReasoningLevel.AUTO ->
                    body.put("thinking", JSONObject().put("type", "disabled"))
                else -> body.put("reasoning_effort", reasoningLevel.wireEffort)
            }
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            if (conn.responseCode !in 200..299) throw IllegalStateException("HTTP ${conn.responseCode}: ${conn.errorStream?.bufferedReader()?.use { it.readText() }?.take(300)}")
            if (!stream) {
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                // kami 网关（官方模型）业务错误恒 HTTP 200：{code:401/402/404, msg}
                // 如无 choices 却有 code/msg，说明是网关错误（余额不足/登录过期等）。
                runCatching { JSONObject(text) }.getOrNull()?.let { j ->
                    if (!j.has("choices") && j.has("code") && j.has("msg") && j.optInt("code") != 200) {
                        throw IllegalStateException("官方模型：${j.optString("msg")}")
                    }
                }
                val json = JSONObject(text)
                json.optJSONObject("usage")?.let { u -> accumulateUsage(u) }
                return json
            }
            // 流式首行探测：kami 网关错误也走 HTTP 200，但 body 是 JSON 而非 SSE。
            // ⚠️ HttpURLConnection 的响应流（ChunkedInputStream 等）不支持 mark/reset，
            // 直接调 mark() 会抛 "mark/reset not supported"（真机踩过），
            // 所以自己用 BufferedInputStream 包一层——它的 markSupported() 恒为 true。
            val rawStream = conn.inputStream
            val stream = if (rawStream.markSupported()) rawStream else java.io.BufferedInputStream(rawStream, 8192)
            stream.mark(512)
            val probe = ByteArray(256).let { buf ->
                val n = stream.read(buf); String(buf, 0, if (n > 0) n else 0)
            }
            runCatching { JSONObject(probe.trim()) }.getOrNull()?.let { j ->
                if (!j.has("choices") && j.has("code") && j.has("msg") && j.optInt("code") != 200) {
                    throw IllegalStateException("官方模型：${j.optString("msg")}")
                }
            }
            stream.reset()
        val content = StringBuilder()
        val reasoning = StringBuilder()
        var finishReason = ""
        var sawDone = false
        /** 流是否在中途被上游掐断（但已经收到过内容）。 */
        var streamBrokenMidway = false
        var parseFailures = 0
        var lastPersist = 0L
        var snapshotStarted = false
        val toolIds = linkedMapOf<Int, String>()
        val toolNames = linkedMapOf<Int, String>()
        val toolArguments = linkedMapOf<Int, StringBuilder>()
        // Ordered parts (RikkaHub model): text and reasoning are appended as
        // separate parts in arrival order, so each thinking block renders on its
        // own instead of being merged into the body.
        val parts = mutableListOf<ChatStore.Part>()
        val textSanitizer = ToolProtocol.StreamSanitizer()
        fun appendPartText(type: String, chunkText: String) {
            if (chunkText.isEmpty()) return
            val chunk = if (type == "text") textSanitizer.feed(chunkText) else chunkText
            if (chunk.isEmpty()) return
            val last = parts.lastOrNull()
            if (last != null && last.type == type) {
                parts[parts.size - 1] = last.copy(text = last.text + chunk)
            } else {
                parts.add(ChatStore.Part(type = type, text = chunk))
            }
        }
        fun refreshStreamingToolParts() {
            toolNames.keys.sorted().forEach { slot ->
                val name = toolNames[slot].orEmpty()
                if (name.isBlank()) return@forEach
                val callId = toolIds[slot] ?: "stream_$slot"
                val args = toolArguments[slot]?.toString().orEmpty()
                val (added, removed) = streamedToolLineStats(name, args)
                val existing = parts.indexOfFirst {
                    it.type == "tool" && (it.toolCallId == callId || it.toolCallId == "stream_$slot")
                }
                val next = ChatStore.Part(
                    type = "tool",
                    toolCallId = callId,
                    toolName = name,
                    // Keep the live part light. The complete JSON is attached
                    // only after the stream ends and the call is about to run.
                    toolArguments = "",
                    addedLines = added,
                    removedLines = removed,
                    running = true,
                )
                if (existing >= 0) parts[existing] = next else parts.add(next)
            }
        }
        // ── 断流看门狗 ──────────────────────────────────────────────
        // 进入 SSE 读取段就开始计时，读到任何一行（含 `data:`、心跳空行）都刷新
        // 心跳；无论正常结束、读异常还是被 ✕ 中止，都必须在 finally 里熄灭看门狗，
        // 否则 Handler 会一直空转、把后续「工具执行」阶段误判成断流。
        streamWatchConnection = conn
        beginStreamWatch()
        try {
        stream.bufferedReader().useLines { lines ->
            for (line in lines) {
                if (abortRequested) break   // ✕ 中断：立即退出流式读取，不等待上游断开
                touchStreamWatch()          // 收到数据：心跳刷新 + 断流自愈（切回淡蓝）
                if (!line.startsWith("data:")) continue
                val payload = line.removePrefix("data:").trim()
                if (payload.isEmpty()) continue
                // ★ 断流核心修复 ①：收到 [DONE] 必须 break，不能 continue。
                //
                // OpenAI 兼容网关（尤其 one-api / new-api / 各类中转站）几乎都用
                // chunked + keep-alive：发完 [DONE] 之后**不关 TCP 连接**，留给下
                // 一个请求复用。旧代码 `continue` 会继续挂在 readLine() 上等下一
                // 行，永远等不到 → 75s 后看门狗 disconnect / 或 readTimeout 到点
                // 抛 SocketTimeoutException → post() 判可重试 → onLiveParts(空)
                // 清屏 + 整段重放。用户看到的就是「答完了却突然卡住，然后从头再
                // 来一遍」的典型断流。
                // 正常结束标志已经拿到（sawDone=true），直接跳出循环收尾即可。
                if (payload == "[DONE]") { sawDone = true; break }
                runCatching {
                    if (!snapshotStarted) {
                        snapshotStarted = true
                        ChatStore.updateAssistantTurn(this@ChatActivity, session.id, assistantTurnId, "")
                    }
                    val choice = JSONObject(payload).optJSONArray("choices")?.optJSONObject(0) ?: JSONObject()
                    if (choice.has("finish_reason") && !choice.isNull("finish_reason")) finishReason = choice.optString("finish_reason")
                    val delta = choice.optJSONObject("delta") ?: JSONObject()
                    val text = sanitize(delta.optString("content", ""))
                    val thought = sanitize(delta.optString("reasoning_content", delta.optString("reasoning", "")))
                    if (text.isNotEmpty()) content.append(text)
                    if (thought.isNotEmpty()) reasoning.append(thought)
                    // Ordered parts (RikkaHub): reasoning and text are SEPARATE
                    // parts, so thinking never becomes the body.
                    appendPartText("reasoning", thought)
                    appendPartText("text", text)
                    // Usage may ride on any chunk (usually the last); accumulate.
                    JSONObject(payload).optJSONObject("usage")?.let { u -> accumulateUsage(u) }
                    delta.optJSONArray("tool_calls")?.let { calls ->
                        for (i in 0 until calls.length()) {
                            val call = calls.optJSONObject(i) ?: continue
                            val fn = call.optJSONObject("function") ?: continue
                            // Streamed deltas identify their call via "index";
                            // never key by array position (always 0 mid-stream).
                            val slot = call.optInt("index", i)
                            call.optString("id").takeIf { it.isNotEmpty() }?.let { toolIds[slot] = it }
                            fn.optString("name").takeIf { it.isNotEmpty() }?.let { toolNames[slot] = it }
                            fn.optString("arguments").takeIf { it.isNotEmpty() }?.let { toolArguments.getOrPut(slot) { StringBuilder() }.append(it) }
                        }
                        refreshStreamingToolParts()
                    }
                    val hasToolDelta = delta.optJSONArray("tool_calls")?.length()?.let { it > 0 } == true
                    if (text.isNotEmpty() || thought.isNotEmpty() || hasToolDelta) {
                        val now = System.currentTimeMillis()
                        // Throttle to ~5/s. `parts` here is THIS request's tail
                        // only; the caller merges it with the committed rounds
                        // and repaints. Reasoning-only chunks must also fire, or
                        // a model that thinks first would show nothing until the
                        // whole block lands at once.
                        if (now - lastPersist >= 200L) {
                            lastPersist = now
                            runCatching { onLiveParts?.invoke(parts.toList()) }
                        }
                    }
                }.onFailure { err ->
                    // ★ 断流修复 ③：只有「本该是 JSON 却解析不了」的块才算解析失败。
                    // 网关的 keep-alive 注释（`: ping`）、`event: xxx` 行、
                    // 空 data 都不该被计成坏块 —— 旧实现会把它们算进
                    // parseFailures，上层 `parseFails != 0` 直接判整轮失败，
                    // 于是明明完整收到的回答被判成「断流」。
                    if (payload.startsWith("{")) {
                        parseFailures++
                        runCatching {
                            com.agentpad.workspace.ai.ChatErrorLog.record(
                                this@ChatActivity, err, "sse-chunk-parse",
                            )
                        }
                    }
                }
                // ★ 断流核心修复 ④：拿到 finish_reason 就等于本轮已经结束。
                //
                // 有一部分网关（自建 vLLM / Ollama / 某些企业代理）既不发
                // `[DONE]`，也不在结束后关闭连接，只是不再写数据。旧逻辑会一直
                // 挂在 readLine() 上，直到看门狗 / readTimeout 到点报错 → 整段
                // 重放。既然 finish_reason 是 OpenAI 规范里的「本轮结束」信号，
                // 收到就立刻收尾，不再等一个可能永远不会来的 [DONE]。
                //
                // 注意：`break` 不能写在 runCatching 的 lambda 里（Kotlin 不支持
                // 非局部 break），所以放在 lambda 外面判断。
                if (finishReason == "stop" || finishReason == "length" ||
                    finishReason == "tool_calls" || finishReason == "function_call" ||
                    finishReason == "content_filter"
                ) {
                    break
                }
            }
        }
        } catch (e: java.io.IOException) {
            // ★ 断流核心修复 ────────────────────────────────────────────
            // 上游把连接掐掉（ChunkedInputStream 提前结束 / 网关 reset /
            // 我们自己 disconnect）时，useLines 会把异常抛出来，post() 判定
            // 可重试 → 先 onLiveParts(emptyList()) 清空可见正文 → 整段重放。
            // 主人看到的就是「字打了一半，忽然全没了，然后又从头开始」，
            // 也就是所谓的「断流」。
            //
            // 现在：只要已经收到过正文 / 思考，就把已收到的部分当成结果返回，
            // 并打上 streamBrokenMidway 标记，让上层用「已保留内容 + 重试按钮」
            // 的方式收尾，绝不悄悄抹掉。
            //
            // ⚠ 三种情况必须继续抛，交给 post() 正常重试：
            //   1) 用户点了 ✕ —— abortActiveRequests() 也是 disconnect() 打断，
            //      同样抛 IOException；不排除就会把半截回答 completeTurn 落盘。
            //   2) 一个字节正文/思考都没收到 —— 没有任何东西可保留。
            //   3) 只收到半截 tool_calls（content 与 reasoning 皆空）——
            //      工具参数不完整根本没法执行，保留下来只会喂给工具一段坏 JSON。
            if (abortRequested) throw InterruptedException("aborted")
            if (sawDone || finishReason.isNotBlank()) {
                // 已经拿到 [DONE] / finish_reason = 本轮正常结束。
                // 这里抛的 IOException 只可能来自 useLines 提前关闭 reader
                // （chunked 流未读完就 close），不是真断流，忽略即可。
                runCatching { com.agentpad.workspace.ai.ChatErrorLog.record(this, e, "stream-close-after-done") }
            } else if (content.isEmpty() && reasoning.isEmpty()) {
                throw e
            } else {
                streamBrokenMidway = true
                runCatching { com.agentpad.workspace.ai.ChatErrorLog.record(this, e, "stream-broken-midway") }
            }
        } finally {
            // 正常收尾 / 读异常 / ✕ 中止，一律熄灭断流看门狗。
            endStreamWatch()
        }
        // 流结束把增量过滤器扣住的最后一段正文补进 parts；不再过 feed，避免二次遮罩。
        run {
            val tail = textSanitizer.finish()
            if (tail.isNotEmpty()) {
                val at = parts.indexOfLast { it.type == "text" }
                if (at >= 0) {
                    val hit = parts[at]
                    parts[at] = hit.copy(text = hit.text + tail)
                } else {
                    parts.add(ChatStore.Part(type = "text", text = tail))
                }
            }
        }
        // The live tool part intentionally carries only counters. Once the SSE
        // stream is complete, attach the full JSON exactly once for the detail
        // dialog and for the following tool execution round.
        toolNames.keys.sorted().forEach { slot ->
            val name = toolNames[slot].orEmpty()
            val callId = toolIds[slot] ?: "stream_$slot"
            val args = toolArguments[slot]?.toString().orEmpty()
            val (added, removed) = completeToolLineStats(name, args)
            val index = parts.indexOfLast {
                it.type == "tool" && (it.toolCallId == callId || it.toolCallId == "stream_$slot")
            }
            if (index >= 0) {
                parts[index] = parts[index].copy(
                    toolCallId = callId,
                    toolName = name,
                    toolArguments = args,
                    addedLines = added,
                    removedLines = removed,
                    running = true,
                )
            }
        }
        // 截断判定放宽：只要正文/思考流出了内容，就算完整收尾。
        // 上游网关偶尔漏发 finish_reason / [DONE]，但正文其实已经完整 ——
        // 旧逻辑会把这轮误判成「上游提前断开」，导致整段回答被当失败丢掉。
        // 现在只有「一个字节正文都没收到」才算截断。
        // ⚠ streamBrokenMidway 单独成标记：那是「上游中途掐断但已有内容」，
        //   上层要用「保留内容 + 提示可重试」收尾，不能当整轮失败丢弃。
        val truncated = content.isEmpty() && reasoning.isEmpty() && !sawDone && finishReason.isBlank()
        val rawContent = content.toString()
        val cleanContent = ToolProtocol.cleanAssistantText(rawContent)
        // NOTE: this method must NOT persist anything. `parts` here is only THIS
        // request's tail, while the assistant turn accumulates every round in
        // request()'s `allParts`. Writing here would overwrite the committed
        // history on each follow-up request — that is what made a half-streamed
        // answer vanish right after a tool round. The caller owns persistence.
        val message = JSONObject().put("role", "assistant").put("content", cleanContent).put("reasoning_content", reasoning.toString())
            .put("_finish_reason", finishReason)
            .put("_incomplete_tool_payload", ToolProtocol.hasIncompleteToolPayload(rawContent))
            .put("_stream_truncated", truncated)
            .put("_stream_broken_midway", streamBrokenMidway)
            .put("_parse_failures", parseFailures)
        message.put("_parts", org.json.JSONArray().apply {
            parts.forEach { p ->
                put(JSONObject().apply {
                    put("type", p.type)
                    if (p.text.isNotEmpty()) put("text", p.text)
                    if (p.toolCallId.isNotEmpty()) put("toolCallId", p.toolCallId)
                    if (p.toolName.isNotEmpty()) put("toolName", p.toolName)
                    if (p.toolArguments.isNotEmpty()) put("toolArguments", p.toolArguments)
                    if (p.toolResult.isNotEmpty()) put("toolResult", p.toolResult)
                    if (p.addedLines > 0) put("addedLines", p.addedLines)
                    if (p.removedLines > 0) put("removedLines", p.removedLines)
                    if (p.running) put("running", true)
                })
            }
        })
        if (toolNames.isNotEmpty()) {
            val calls = JSONArray()
            toolNames.keys.sorted().forEach { index ->
                calls.put(JSONObject().put("id", toolIds[index] ?: "call_$index").put("type", "function").put("function", JSONObject().put("name", toolNames[index]).put("arguments", toolArguments[index]?.toString() ?: "{}")))
            }
            message.put("tool_calls", calls)
        }
        // Expose this round's streamed reasoning to the caller so it can be
        // persisted per-round (tool-only rounds used to lose their thinking).
        message.put("_streamed_reasoning", reasoning.toString())
        return JSONObject().put("choices", JSONArray().put(JSONObject().put("message", message)))
        } finally {
            activeConnections.remove(conn)
        }
    }

    /** Operit-style corrective follow-up for blocked duplicate calls: a
     *  protocol-valid assistant(tool_calls) + role:tool pair whose results
     *  carry a BLOCKED notice instead of a re-execution, so the model can
     *  pivot using <executed_tools_history> and still produce a final answer. */
    /** org.json's optString() returns the literal string "null" for JSON null
     *  values (and for absent keys with no default). Strip those artifacts —
     *  they were leaking into the chat body/thinking text. */
    private fun sanitize(raw: String?): String =
        if (raw == null || raw == "null" || raw.equals("undefined", true)) "" else raw

    /** Count logical lines in a possibly incomplete JSON string field.
     * This only scans the short tool delta snapshot and never touches the file
     * system or renders the full argument payload. */
    private fun partialJsonLineCount(raw: String, key: String): Int {
        val marker = "\"$key\""
        val keyStart = raw.indexOf(marker)
        if (keyStart < 0) return 0
        var i = keyStart + marker.length
        while (i < raw.length && raw[i].isWhitespace()) i++
        if (i >= raw.length || raw[i] != ':') return 0
        i++
        while (i < raw.length && raw[i].isWhitespace()) i++
        if (i >= raw.length || raw[i] != '\"') return 0
        i++
        var lines = 1
        var hasText = false
        var escaped = false
        while (i < raw.length) {
            val c = raw[i]
            if (escaped) {
                if (c == 'n') {
                    lines++
                    hasText = true
                } else if (c != 'u') {
                    hasText = true
                }
                escaped = false
            } else {
                when (c) {
                    '\\' -> escaped = true
                    '\"' -> break
                    else -> {
                        hasText = true
                        if (c == '\n') lines++
                    }
                }
            }
            i++
        }
        return if (hasText) lines else 0
    }

private fun streamedToolLineStats(name: String, rawArguments: String): Pair<Int, Int> = when (name) {
        "write_file" -> partialJsonLineCount(rawArguments, "content") to 0
        "edit_file" -> partialJsonLineCount(rawArguments, "new") to partialJsonLineCount(rawArguments, "old")
        else -> 0 to 0
    }

    private fun completeToolLineStats(name: String, argumentsJson: String): Pair<Int, Int> = runCatching {
        val args = JSONObject(argumentsJson)
        fun lineCount(value: String): Int = if (value.isBlank()) 0 else value.count { it == '\n' } + 1
        when (name) {
            "write_file" -> lineCount(args.optString("content")) to 0
            "edit_file" -> lineCount(args.optString("new")) to lineCount(args.optString("old"))
            else -> 0 to 0
        }
    }.getOrDefault(0 to 0)

    /**
     * Single source of truth for "what is the answer vs what is the thinking".
     *
     * Some gateways (e.g. ai.lcog.cn + deepseek) put the ANSWER in
     * `reasoning_content` and leave `content` empty, or echo the SAME text in
     * both. Naively rendering content→body and reasoning→fold produced
     * "answer inside 思考过程" and duplicate paragraphs.
     *
     * Rules:
     *  - content is the answer when present;
     *  - if content is empty but reasoning has text, that reasoning IS the answer;
     *  - the thinking fold is only shown when its text differs from the answer.
     */
    private fun normalizeAnswer(content: String, reasoning: String, hasToolCalls: Boolean = false): Pair<String, String> {
        // ⚠ 2026-10-19 对齐 Operit 参考实现（OpenAIProvider.kt:2234 processContentDelta）：
        // 参考实现里流式/收尾两处都只是「原样 emitContent」，**从不**对正文做
        // 任何内容清理；它在渲染层也不清理，只在「发给 API 的历史消息」里做
        // think 标签拆分。我们这里的 cleanAssistantText 会删 <tool_call> 之后的
        // 全部正文 / 整块裸工具 JSON，是「正文流完就被吞」的根源。
        // 因此正文只保留 sanitize（去掉 org.json 的 "null"/"undefined" 字符串），
        // 不再做任何内容裁剪。
        val body = sanitize(content)
        val think = sanitize(reasoning)
        if (hasToolCalls) {
            return body to (think.takeIf { it.isNotBlank() && it != body } ?: "")
        }
        return when {
            body.isNotBlank() -> body to (if (think.isNotBlank() && think != body) think else "")
            else -> "" to think
        }
    }

    private fun conversationJson(beforeMessageId: String? = null) = JSONArray().apply {
        val allMessages = ChatStore.loadSession(this@ChatActivity, session.id)?.messages ?: emptyList()
        // ⚠ 照抄 RikkaHub ChatService.kt:596-599：
        //   history = if (regenerateNodeId != null) currentMessages.take(index) else currentMessages
        // 重新生成时必须**只发被重生成节点之前**的消息，
        // 否则模型会看到"自己已经答过"的那条，导致回答错乱或重复。
        val fullHistory = if (beforeMessageId != null) {
            val cut = allMessages.indexOfFirst { it.id == beforeMessageId }
            if (cut >= 0) allMessages.take(cut) else allMessages
        } else allMessages
        val compression = ChatStore.loadContextCompression(this@ChatActivity, session.id)
        val history = if (compression != null && fullHistory.size > 1) {
            // 原始尾部窗口的下界不能低于「摘要已覆盖」的位置，
            // 否则被折叠过的消息会同时以「摘要」和「原始消息」两份出现。
            //
            // ⚠ keepRecentMessages 在这里必须重新夹紧：它来自 SharedPreferences，
            // 旧版本/损坏数据里可能是 0，那样 start 会等于 fullHistory.size，
            // 下面的 fullHistory[start] 会直接 IndexOutOfBounds。
            val keep = compression.keepRecentMessages.coerceIn(1, 512)
            // ⚠ covered 必须夹到 size-1，**不能**夹到 size。
            // 旧实现写的是 coerceIn(0, fullHistory.size)：一旦用户删过消息，
            // 或者只是「重新生成」某条早期回复（beforeMessageId 把 fullHistory
            // 截短了），covered 就可能等于 size —— 于是 start == size，
            // fullHistory.drop(size) 得到**空列表**，请求里一条消息都没有：
            // 轻则网关 400，重则模型彻底失忆，看起来就是「压缩把对话弄坏了」。
            val covered = compression.coveredMessageCount
                .coerceIn(0, (fullHistory.size - 1).coerceAtLeast(0))
            var start = (fullHistory.size - keep).coerceAtLeast(covered)
            if (start >= fullHistory.size) start = fullHistory.size - 1
            // 折叠边界对齐到 user 消息：保留尾部不能以 assistant / tool 开头，
            // 否则部分网关直接 400（"first message must be user"）。
            while (start > covered && start > 0 && fullHistory[start].role != "user") start--
            // ⚠ 兜底：宁可多带一点旧消息，也不能发出「非 user 开头」的请求。
            // 上面的循环下界是 covered，当 covered 本身已经过期（用户删过消息 /
            // beforeMessageId 把历史截短）时会一次都不执行，start 可能停在
            // assistant 或 tool 上 —— 这种情况直接让网关 400，用户看到的是
            // 「压缩之后整个对话发不出去」。这里继续往前找第一条 user。
            if (fullHistory[start].role != "user") {
                while (start > 0 && fullHistory[start].role != "user") start--
            }
            // start 恒 < size，所以一定非空。
            fullHistory.drop(start)
        } else fullHistory
        // Executed-tools summary (Operit-style): the model must SEE what it
        // already ran, otherwise every new request starts blind and it
        // re-executes the same commands — the root cause of repeat loops.
        val executed = history.flatMap { m ->
            when {
                // Legacy grouped records.
                m.kind == "toolgroup" -> runCatching {
                    val arr = JSONArray(m.content)
                    (0 until arr.length()).mapNotNull { i ->
                        val o = arr.optJSONObject(i) ?: return@mapNotNull null
                        o.optString("arguments") to o.optString("result")
                    }
                }.getOrDefault(emptyList())
                // Current model: tool steps are parts of the assistant turn.
                // They were never collected here, so the "already executed"
                // system-prompt block stayed empty and the model re-ran things.
                m.role == "assistant" && m.parts.any { it.type == "tool" } ->
                    m.parts.filter { it.type == "tool" }
                        .map { it.toolArguments to it.toolResult }
                else -> emptyList()
            }
        }
        // ⚠ 工作区绝对路径必须写进系统提示词。
        // 以前只发工具清单，模型不知道自己在哪工作，只能 find/ls 满盘摸。
        // 照参考源码 SystemPromptConfig.getWorkspaceGuidelines 的做法。
        val wsGuide = ToolProtocol.workspaceGuidance(sessionWorkspace.absolutePath)
        val sysBase = ToolProtocol.systemPrompt(toolRegistry.specs())
        // 工具 / 工作区纪律整块：默认语气与工具机制都在这里，**排在最后**。
        val toolBlock = if (executed.isNotEmpty()) {
            wsGuide + sysBase + "\n" + ToolProtocol.executedToolsSummary(executed)
        } else {
            wsGuide + sysBase
        }
        // ── 用户侧设置（自定义提示词 / 角色 / 记忆 / 技能目录 / 口令激活）──
        //
        // ⚠ 2026-12-05 十改：这四类全部**前置**到 system 最开头，并加最高优先级声明。
        //   旧版把它们追加在 system 末尾，而 system 开头是几十行英文工具纪律 +
        //   "You are an AI assistant"（默认身份）。后果有两个：
        //     ① 模型先入为主按默认人格回答 —— 角色/自定义提示词形同虚设；
        //     ② 网关截断 system 尾部时，用户设置是最先被丢掉的那一段。
        //   角色卡（<about_user>）的语义仍是「用户是谁」，不是让 AI 演的人；
        //   这里改的是位置与权重，不改语义。
        val userCue = com.agentpad.workspace.ai.PromptStore.combined(this@ChatActivity, session.id)
        val characterCue = runCatching {
            val lastUser = fullHistory.lastOrNull { it.role == "user" }?.content.orEmpty()
            com.agentpad.workspace.data.CharacterStore.activePrompt(this@ChatActivity, lastUser)
        }.getOrDefault("")
        // 记忆（Memory）：AI 自己的长期笔记 MEMORY.md，结构化成 <memory> 区块。
        // 受「设置 → 记忆」开关与注入预算控制：关闭时返回空串。
        val memoryCue = runCatching {
            com.agentpad.workspace.data.MemoryStore.injection(this@ChatActivity)
        }.getOrDefault("")
        // 自定义 skill 激活词：口令命中后，该技能进入本会话激活态，正文每轮注入。
        val activationCue = runCatching {
            val lastUser = fullHistory.lastOrNull { it.role == "user" }?.content.orEmpty()
            com.agentpad.workspace.data.SkillStore.activationPrompt(this@ChatActivity, session.id, lastUser)
        }.getOrDefault("")
        // 技能自动路由（意图驱动）：不需要唤醒词，也不需要模型自觉调 use_skill。
        val autoCue = runCatching {
            val lastUser = fullHistory.lastOrNull { it.role == "user" }?.content.orEmpty()
            val activeName = com.agentpad.workspace.data.skills.SkillActivationStore
                .active(this@ChatActivity, session.id)
            val skip = if (activeName.isNullOrBlank()) emptySet() else setOf(activeName)
            com.agentpad.workspace.data.skills.SkillAutoRouter
                .autoPrompt(this@ChatActivity, lastUser, skip)
        }.getOrDefault("").let { if (it.isBlank()) "" else "\n\n$it" }
        // 技能目录：列出已启用技能，并明确「无唤醒词也可用、必须先调 use_skill」。
        val skillCatalog = runCatching {
            com.agentpad.workspace.data.skills.SkillAutoRouter
                .catalogPrompt(this@ChatActivity)
        }.getOrDefault("")

        // autoCue（技能正文）刻意仍然拼在「最后一条用户消息」之前（见 history.forEachIndexed），
        // 因为它必须离当前输入最近，模型才会真的照做。
        val userBlocks = listOf(userCue, characterCue, memoryCue, skillCatalog, activationCue)
            .filter { it.isNotBlank() }
            .joinToString("\n\n") { it.trim() }

        val sysFinal = if (userBlocks.isBlank()) {
            toolBlock
        } else {
            ToolProtocol.userPriorityHeader() + "\n\n" + userBlocks + "\n\n" + toolBlock
        }
        // 破甲：启用时把当前选中版本的正文追加到系统提示词末尾。
        // 关闭时 injection() 返回空串，这里拼不进去，等于完全没效果。
        val pojiaBlock = runCatching {
            com.agentpad.workspace.data.PojiaStore.injection(this@ChatActivity)
        }.getOrDefault("")
        val sysWithPojia = if (pojiaBlock.isBlank()) sysFinal else sysFinal + "\n\n" + pojiaBlock
        // Project mode (APK session): append the project-specific discipline —
        // this session is dedicated to APK/toolchain build work.
        if (session.mode == "apk") {
            put(JSONObject().put("role", "system").put("content", sysWithPojia + "\n" + ToolProtocol.projectModePrompt()))
        } else if (session.mode == "web") {
            put(JSONObject().put("role", "system").put("content", sysWithPojia + "\n" + ToolProtocol.webModePrompt()))
        } else if (session.mode == "video") {
            put(JSONObject().put("role", "system").put("content", sysWithPojia + "\n" + ToolProtocol.videoModePrompt()))
        } else if (session.mode == "kt") {
            put(JSONObject().put("role", "system").put("content", sysWithPojia + "\n" + ToolProtocol.ktModePrompt()))
        } else if (session.mode == "reverse") {
            put(JSONObject().put("role", "system").put("content", sysWithPojia + "\n" + ToolProtocol.reverseModePrompt()))
        } else {
            put(JSONObject().put("role", "system").put("content", sysWithPojia))
        }
        // Request-time summary sits after system instructions and before the
        // retained raw tail. Clearing the config restores the full raw history.
        if (compression != null) {
            put(JSONObject().put("role", "user").put("content", "[请求级历史上下文摘要]\n${compression.summary}"))
        }
        val reasoningContext = ChatStore.reasoningInContext(this@ChatActivity)
        // 思考模式网关（deepseek / 智谱 thinking 等）有一条硬规则：只要历史里
        // 有任何 assistant 轮次回过 reasoning_content，后续每次请求都必须把该轮
        // 的 reasoning_content 原样带回去，否则直接 400：
        //   "The `reasoning_content` in the thinking mode must be passed back to the API."
        // 所以这里不能只看用户开关：历史上只要存过 thinking，就必须回传。
        val mustEchoReasoning = reasoningContext || history.any { it.role == "assistant" && it.thinking.isNotBlank() }
        // 思考模式真的开着时（低/中/高/最大），网关要求【每一条】assistant 消息都
        // 携带 reasoning_content——缺一条就整单 400。老会话、被编辑/删改过的消息
        // 往往没有 thinking，所以这里用空串兜底，而不是跳过。
        val thinkingModeOn = reasoningLevel.isEnabled && reasoningLevel != ReasoningLevel.AUTO
        history.forEachIndexed { historyIndex, m ->
            when {
                // Notices are UI-only and must never enter the next API request.
                m.role == "notice" -> Unit
                // Full tool-history replay (Rikkahub-style): rebuild each
                // persisted tool-intent round as a proper assistant(tool_calls)
                // turn with its results as role:tool messages. Without this the
                // model starts every new user turn blind — it cannot see its
                // own prior tool calls, so it claims "nothing was done".
                m.kind == "toolintent" -> {
                    val intentMsg = JSONObject().put("role", "assistant").put("content", m.content)
                    // 工具调用轮同样是 assistant 消息：思考模式下这一轮的
                    // reasoning_content 也必须回传，否则网关只看到"有 content 没
                    // reasoning"就整单 400。老数据没有 thinking 时补空串占位。
                    if (mustEchoReasoning || thinkingModeOn) intentMsg.put("reasoning_content", m.thinking)
                    put(intentMsg)
                }
                m.kind == "toolgroup" -> {
                    val brief = toolGroupBrief(m.content)
                    if (brief.isNotBlank()) {
                        // MUST NOT be role:tool: a tool message without a matching
                        // preceding assistant(tool_calls) turn makes the gateway
                        // reject the whole request (HTTP 400 "function_call_output
                        // requires item_reference ids"). Replay as a user-side
                        // history note instead — same context, no pairing rule.
                        put(JSONObject().put("role", "user").put("content", "[历史工具执行记录]\n$brief"))
                    }
                }
                m.kind == "tool" -> Unit
                // 本轮 startTurn() 刚插入的空 assistant 占位（content/parts/thinking 全空）
                // 绝不能发给网关：思考模式网关看到一条 assistant 消息却没有
                // reasoning_content，第一句话就 400。它不是历史，只是 UI 占位。
                m.role == "assistant" && m.content.isBlank() && m.parts.isEmpty() && m.thinking.isBlank() -> Unit
                else -> {
                    val savedAttachment = m.content.removePrefix("ATTACHMENT_JSON:").takeIf { m.content.startsWith("ATTACHMENT_JSON:") }
                    // Attachments belong to the newest USER message. An assistant
                    // placeholder is appended before this runs, so the old
                    // `historyIndex == history.lastIndex` test never matched and
                    // the base64 image payload was dropped (model saw only a name).
                    val lastUserIndex = history.indexOfLast { it.role == "user" }
                    val currentContent = if (historyIndex == lastUserIndex && m.role == "user") transientAttachmentContent else null
                    val msg = when {
                        currentContent != null -> JSONObject().put("role", m.role).put("content", currentContent)
                        savedAttachment != null && savedAttachment.length < 200_000 -> runCatching { JSONObject().put("role", m.role).put("content", JSONArray(savedAttachment)) }.getOrElse { JSONObject().put("role", m.role).put("content", "[附件消息已保存，请查看会话工作区附件]" ) }
                        savedAttachment != null -> JSONObject().put("role", m.role).put("content", "[附件消息已保存，请查看会话工作区附件]")
                        else -> JSONObject().put("role", m.role).put("content", m.content.take(20_000))
                    }
                    // 技能正文（autoCue）作为「最后一条用户消息」的前缀注入：
                    //   · 位置离当前输入最近 → 模型注意力最高；
                    //   · 不受 system 长度截断影响；
                    //   · 不引入额外 system 消息，role 交替保持合法，兼容所有网关。
                    // 只对纯文本 content 生效；附件消息的 content 是 JSONArray，不拼（避免破坏多模态结构）。
                    if (m.role == "user" && historyIndex == lastUserIndex && autoCue.isNotBlank()) {
                        val plain = msg.opt("content")
                        if (plain is String && plain.isNotBlank()) {
                            msg.put("content", autoCue.trim() + "\n\n" + plain)
                        }
                    }
                    // 只有 assistant 消息才带 reasoning_content；user/system/tool 带上会被网关
                    // 判为非法字段。思考模式开启时即使 thinking 为空也补空串占位。
                    if (m.role == "assistant" && (mustEchoReasoning || thinkingModeOn)) {
                        msg.put("reasoning_content", m.thinking)
                    }
                    put(msg)
                    // Tool rounds live inside this assistant message's `parts`
                    // (message.content only holds the final prose). Without
                    // replaying them, a new user turn starts with the model
                    // unable to see any tool it ran or what came back — the
                    // "amnesia" symptom. Replayed as a user-side note because a
                    // bare role:tool message without its pairing
                    // assistant(tool_calls) turn is rejected by some gateways.
                    if (m.role == "assistant" && m.parts.any { it.type == "tool" }) {
                        val note = m.parts.filter { it.type == "tool" }.joinToString("\n") { p ->
                            val args = p.toolArguments.replace("\n", " ").trim().take(300)
                            val res = p.toolResult.replace("\n", " ").trim().take(400)
                            "- ${p.toolName}($args) -> $res"
                        }
                        if (note.isNotBlank()) {
                            put(JSONObject().put("role", "user").put("content", "[历史工具执行记录]\n$note"))
                        }
                    }
                }
            }
        }
    }

    /** Compact per-tool summary of a persisted toolgroup record: name +
     *  arguments + full result so the model sees what was done. */
    private fun toolGroupBrief(content: String): String = buildString {
        runCatching {
            val arr = JSONArray(content)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                appendLine("tool: ${o.optString("name")} args: ${o.optString("arguments").take(200)}")
                appendLine("result: ${o.optString("result").take(800)}")
            }
        }
    }.trim()

    /** Refresh the cached session snapshot from the store. */
    private fun syncSessionFromStore() {
        ChatStore.loadSession(this, session.id)?.let { session = it }
    }

    /** 顶栏标题：每次进入/回前台从存储读最新标题（重命名后立即生效） */
    // ---- 显示窗口分页（Operit 同款）----
    /**
     * 当前显示窗口在完整消息列表里的起始下标。
     * 只有这一段会交给 Compose 渲染，往上翻一页就把起点前移一页。
     * -1 表示"还没初始化"，首次刷新时自动落到最新两页。
     */
    private var windowStartIndex = -1
    /** 用户是否主动往上翻过历史。翻过之后不再自动重锚窗口，避免刚补的页被裁掉。 */
    private var userPagedBack = false
    /** 上次计算窗口起点时的消息总数：数量没变就跳过 O(n) 重算。 */
    private var lastWindowCalcSize = -1

    private fun refreshComposeMessages() {
        if (::session.isInitialized && com.agentpad.workspace.floating.FloatingSessionHub.showing) {
            com.agentpad.workspace.floating.FloatingSessionHub.refresh(this, session.id)
        }
        if (!::composeView.isInitialized || isFinishing) return
        val all = ChatStore.loadSession(this, session.id)?.messages ?: session.messages
        if (windowStartIndex < 0) {
            windowStartIndex = ChatStore.windowStartForNewestPages(all)
            lastWindowCalcSize = all.size
        } else if (!userPagedBack) {
            if (all.size != lastWindowCalcSize) {
                lastWindowCalcSize = all.size
                val newestStart = ChatStore.windowStartForNewestPages(all)
                if (newestStart > windowStartIndex) windowStartIndex = newestStart
            }
        }
        windowStartIndex = windowStartIndex.coerceIn(0, all.size)
        val latest = if (windowStartIndex == 0) all else all.subList(windowStartIndex, all.size).toList()
        composeHasOlder.value = windowStartIndex > 0
        composeMessages.value = latest
        composeModel.value = activeModelLabel()
        composeStreaming.value = latest
            .lastOrNull { it.role == "assistant" && it.kind != "toolintent" }
            ?.kind == "snapshot"
        if (::attachments.isInitialized) {
            composeAttachments.value = attachments.current().map { it to it.name }
        }
    }

    // ---- 流式刷新节流 ----
    /**
     * 流式期间**不要**每个 token 都全量刷新。
     *
     * 旧行为：`publishLive()`（每个 SSE chunk 一次）→ 主线程
     *   ChatStore.loadSession()  → 解析整份 session JSON（O(n)）
     *   refreshComposeMessages() → 重建消息列表
     * 思考阶段 token 密集（每秒几十次），主线程任务队列被塞满。
     * 切后台再切回时，队列还没消化完 → UI 整体卡住、动画停摆；
     * 直到思考结束、开始调工具（token 流暂停）队列才排空，界面“瞬间恢复”。
     *
     * 现在：请求里来的刷新走 [requestStreamRefresh]，最多每
     * [STREAM_REFRESH_MS] 合并一次；非流式刷新（发送、工具完成、
     * 用户操作）仍然直接走 [refreshComposeMessages] 保证即时性。
     */
    private var lastStreamRefreshAt = 0L
    private var streamRefreshPending = false
    /**
     * 前后台状态。
     *
     * ⚠ 这是「切后台回来卡死」的真正开关：
     *   后台时 Choreographer 停止回调，Compose 不再重组；
     *   但流式线程如果继续写 composeMessages.value，状态会不断累积。
     *   回前台时一次性消费全部积压 → 主线程卡死。
     *   所以后台期间必须彻底停止 UI 状态写入。
     */
    @Volatile private var appInForeground = false
    /** 后台期间攒下的脏标记：回前台时补一次刷新即可。 */
    @Volatile private var streamRefreshDirtyWhileBackground = false
    private val streamRefreshHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val streamRefreshRunnable = Runnable {
        streamRefreshPending = false
        lastStreamRefreshAt = android.os.SystemClock.uptimeMillis()
        refreshComposeMessages()
    }

    /** 流式专用：合并高频刷新，主线程最多每 100ms 重建一次列表。 */
    private fun requestStreamRefresh() {
        if (::session.isInitialized && com.agentpad.workspace.floating.FloatingSessionHub.showing) {
            com.agentpad.workspace.floating.FloatingSessionHub.refresh(this, session.id)
        }
        if (isFinishing || !::composeView.isInitialized) return
        // ★ 核心：后台期间**完全不碰 Compose 状态**。
        //
        // 为什么这才是根因：
        //   前台时 Choreographer 每帧消费一次状态写入，写入/消费大致平衡，
        //   所以看起来流畅（其实一直满负荷）。
        //   切后台后 Android 暂停帧回调，Recomposer 不再消费，
        //   但流式线程仍在不停 composeMessages.value = latest（每次都 new List）、
        //   不停 loadSession()、不停标记脏状态。
        //   30 秒思考 = 几百上千份待处理重组。
        //   切回前台时 Recomposer 恢复，一次性处理全部积压 + Looper 队列里的
        //   排队任务 → 主线程被卡死，直到 token 流暂停（调工具）才排空。
        //
        // 所以后台期间要做的不是"降频"，而是"什么都不做"，只记一个脏标记。
        if (!appInForeground) {
            streamRefreshDirtyWhileBackground = true
            return
        }
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            streamRefreshHandler.post { requestStreamRefresh() }
            return
        }
        val now = android.os.SystemClock.uptimeMillis()
        val elapsed = now - lastStreamRefreshAt
        if (elapsed >= STREAM_REFRESH_MS) {
            streamRefreshHandler.removeCallbacks(streamRefreshRunnable)
            streamRefreshPending = false
            lastStreamRefreshAt = now
            refreshComposeMessages()
        } else if (!streamRefreshPending) {
            streamRefreshPending = true
            streamRefreshHandler.postDelayed(streamRefreshRunnable, STREAM_REFRESH_MS - elapsed)
        }
    }

    /**
     * 往上翻一页（对应 Operit 的 loadOlderMessagesForCurrentChat）。
     *
     * 把窗口起点前移一页：新数据插到列表头部，用户视线会跳，所以这里
     * 前移后把列表滚到"新加载的第一条"，而不是继续贴底。
     */
    private fun loadOlderPage() {
        if (composeLoadingOlder.value) return
        val all = ChatStore.loadSession(this, session.id)?.messages ?: return
        if (windowStartIndex <= 0) {
            composeHasOlder.value = false
            return
        }
        composeLoadingOlder.value = true
        userPagedBack = true
        val previousStart = windowStartIndex
        val previousCount = composeMessages.value.size
        val nextStart = ChatStore.olderWindowStart(all, previousStart)
        windowStartIndex = nextStart.coerceIn(0, all.size)
        val latest = if (windowStartIndex == 0) all else all.subList(windowStartIndex, all.size).toList()
        composeHasOlder.value = windowStartIndex > 0
        composeMessages.value = latest
        composeLoadingOlder.value = false
        // 新补进来的条数 = 新窗口长度 - 旧窗口长度（按 item 数比较），
        // 滚到"新补的第一条"，用户视线不动。
        // ⚠ LazyColumn 的 index 是「可见消息」的下标（toolintent/tool/toolgroup
        // 不渲染、不占位），而 latest/previousCount 是原始消息数。直接用原始
        // 差值会导致 added 虚高 → scrollToItem 越界被 coerceIn 钳到底部，
        // 表现就是"加载更早后跳回最底"。这里只统计可见增量。
        val added = (latest.size - previousCount).coerceAtLeast(0)
        val addedVisible = latest.take(added).count {
            it.kind != "toolintent" && it.kind != "tool" && it.kind != "toolgroup"
        }
        runOnUiThread {
            composeScrollToIndex.value = addedVisible
            composeScrollToIndexSignal.value = composeScrollToIndexSignal.value + 1
        }
    }

    // ---- Compose message actions ----

    private fun displayTextOf(message: ChatStore.Message): String =
        if (message.role == "assistant") {
            val clean = { raw: String -> ToolProtocol.stripProtocolMarkers(raw, stripBare = true) }
            message.parts.filter { it.type == "text" }.joinToString("\n\n") { clean(it.text) }
                .ifBlank { clean(message.content) }
        } else {
            // 用户消息里的附件占位行（[附件] n 个文件 / [附件] 名字 / 路径 / 大小）不进复制与编辑框，
            // 只留用户真正打进去的那段话。
            message.content
                .replace(Regex("(?m)^\\[(附件|图片)\\].*$"), "")
                .replace(Regex("(?m)^(路径|大小)：.*$"), "")
                .trim()
                .ifBlank { message.content }
        }

    /**
     * 编辑消息：只负责把目标消息交给 [EditMessageDialog]。
     *
     * ⚠ 2026-12-06 修：原来这里用 android.app.AlertDialog.Builder + android.widget.EditText，
     *   属于系统原生弹窗，完全不读 AColors 色板 —— 切主题、开深色模式时它永远是一套
     *   白底灰字，和消息页、输入框不是一个东西。
     *   现在改成 Compose 弹窗（见 EditMessageDialog），颜色全部走 AColors，随主题实时联动。
     *   除此外没有任何行为改动：保存 / 重新发送 / 取消 三条路径与原实现逐行等价。
     */
    private fun editMessage(message: ChatStore.Message) {
        composeEditTarget.value = message
    }

    /**
     * 编辑消息弹窗（Compose 版）。
     *
     * 用全限定名调用 material3 / runtime，是有意为之：
     *   本文件同时 import 了 android.app.AlertDialog（旧代码到处在用 Builder），
     *   再 import material3.AlertDialog 会撞名，编译直接红。
     *   所以这里不改 import 区，全部写全限定 —— 只修这一个弹窗，别的都不动。
     */
    @androidx.compose.runtime.Composable
    private fun EditMessageDialog() {
        val target = composeEditTarget.value ?: return
        val draft = androidx.compose.runtime.remember(target.id) {
            androidx.compose.runtime.mutableStateOf(displayTextOf(target))
        }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { composeEditTarget.value = null },
            containerColor = com.agentpad.workspace.ui.AColors.Surface,
            titleContentColor = com.agentpad.workspace.ui.AColors.Ink,
            textContentColor = com.agentpad.workspace.ui.AColors.InkSoft,
            title = {
                androidx.compose.material3.Text(
                    "编辑消息",
                    fontSize = 16.sp,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                    color = com.agentpad.workspace.ui.AColors.Ink,
                )
            },
            text = {
                androidx.compose.material3.OutlinedTextField(
                    value = draft.value,
                    onValueChange = { draft.value = it },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 140.dp),
                    textStyle = androidx.compose.ui.text.TextStyle(
                        color = com.agentpad.workspace.ui.AColors.Ink,
                        fontSize = 14.sp,
                    ),
                    colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                        focusedTextColor = com.agentpad.workspace.ui.AColors.Ink,
                        unfocusedTextColor = com.agentpad.workspace.ui.AColors.Ink,
                        focusedContainerColor = com.agentpad.workspace.ui.AColors.SurfaceAlt,
                        unfocusedContainerColor = com.agentpad.workspace.ui.AColors.SurfaceAlt,
                        cursorColor = com.agentpad.workspace.ui.AColors.Accent,
                        focusedBorderColor = com.agentpad.workspace.ui.AColors.Accent,
                        unfocusedBorderColor = com.agentpad.workspace.ui.AColors.LineSoft,
                    ),
                )
            },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    val updated = draft.value
                    if (updated.isNotBlank()) {
                        ChatStore.updateMessageContent(this@ChatActivity, session.id, target.id, updated)
                        refreshComposeMessages()
                    }
                    composeEditTarget.value = null
                }) {
                    androidx.compose.material3.Text(
                        "保存", fontSize = 14.sp,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                        color = com.agentpad.workspace.ui.AColors.Accent,
                    )
                }
            },
            dismissButton = {
                Row {
                    androidx.compose.material3.TextButton(onClick = {
                        val updated = draft.value
                        if (updated.isNotBlank() && !busy) {
                            ChatStore.updateMessageContent(this@ChatActivity, session.id, target.id, updated)
                            if (chatStore_rewindTo(target)) {
                                binding.input.setText(updated)
                                composeInput.value = updated
                                refreshComposeMessages()
                                send()
                            }
                        }
                        composeEditTarget.value = null
                    }) {
                        androidx.compose.material3.Text(
                            "重新发送", fontSize = 13.sp,
                            color = com.agentpad.workspace.ui.AColors.Muted,
                        )
                    }
                    androidx.compose.material3.TextButton(onClick = { composeEditTarget.value = null }) {
                        androidx.compose.material3.Text(
                            "取消", fontSize = 13.sp,
                            color = com.agentpad.workspace.ui.AColors.Muted,
                        )
                    }
                }
            },
        )
    }

    /**
     * 调整模型思考深度 · Compose 底部弹窗。
     *
     * 和 EditMessageDialog 一样全部写全限定名：本文件已经 import 了
     * android.app.AlertDialog / android.graphics.Color，再引 Compose 同名符号会撞名。
     * 颜色一律走 AColors，所以主题色板一变，这层皮立刻跟着变；深色模式同一套。
     */
    @androidx.compose.runtime.Composable
    private fun ReasoningPickerSheet() {
        if (!composeReasoningPicker.value) return
        val levels = androidx.compose.runtime.remember {
            listOf(
                ReasoningLevel.OFF,
                ReasoningLevel.AUTO,
                ReasoningLevel.LOW,
                ReasoningLevel.MEDIUM,
                ReasoningLevel.HIGH,
                ReasoningLevel.XHIGH,
            )
        }
        val initial = levels.indexOf(reasoningLevel).takeIf { it >= 0 } ?: 1
        val selectedState = androidx.compose.runtime.remember {
            androidx.compose.runtime.mutableStateOf(initial)
        }
        fun pick(index: Int) {
            selectedState.value = index
            reasoningLevel = levels[index]
            ChatStore.saveReasoningLevel(this@ChatActivity, levels[index].name)
        }
        // 长按 + 横向滑动连续选档：轨道宽度按像素量出来，手指 x 落哪格就选哪格。
        // pointerInput(Unit) 不随重组重启，回调用 rememberUpdatedState 保活，
        // 避免闭包里拿到旧的 levels/selectedState。
        val trackWidthPx = androidx.compose.runtime.remember {
            androidx.compose.runtime.mutableStateOf(0f)
        }
        val pickRef = androidx.compose.runtime.rememberUpdatedState { index: Int -> pick(index) }
        val pickAtPosition: (Float) -> Unit = androidx.compose.runtime.remember {
            { x: Float ->
                if (trackWidthPx.value > 0f) {
                    val raw = ((x / trackWidthPx.value) * levels.size).toInt()
                    pickRef.value(raw.coerceIn(0, levels.size - 1))
                }
            }
        }

        // 下滑关闭：跟手位移 + 松手判定。
        // 往下拖过 40% 自身高度（或快速一甩）就取消退出；不足则弹回原位。
        val dragOffset = androidx.compose.runtime.remember {
            androidx.compose.runtime.mutableStateOf(0f)
        }
        val sheetHeightPx = androidx.compose.runtime.remember {
            androidx.compose.runtime.mutableStateOf(0f)
        }
        val animatedOffset = androidx.compose.animation.core.animateFloatAsState(
            targetValue = dragOffset.value,
            animationSpec = androidx.compose.animation.core.spring(
                dampingRatio = 0.85f, stiffness = 700f,
            ),
            label = "sheet-offset",
        ).value

        // 展开动画：从下方 180px 滑入 + 0.3→1 的淡入。
        // 收起不走这里（Dialog 关闭即整层移除），所以只做入场，逻辑最简。
        val enterAnim = androidx.compose.animation.core.Animatable(0f)
        androidx.compose.runtime.LaunchedEffect(Unit) {
            enterAnim.animateTo(
                1f,
                androidx.compose.animation.core.tween(
                    durationMillis = 360,
                    easing = androidx.compose.animation.core.CubicBezierEasing(0f, 0f, 0.2f, 1f),
                ),
            )
        }

        androidx.compose.ui.window.Dialog(
            onDismissRequest = { composeReasoningPicker.value = false },
            properties = androidx.compose.ui.window.DialogProperties(
                usePlatformDefaultWidth = false,
                dismissOnClickOutside = true,
            ),
        ) {
            // ⚠ 2026-12-06 修复「弹窗下方缺一块」：
            //    原先面板贴的是 Dialog 窗口内容区的底边，而内容区被系统栏裁掉一截，
            //    于是面板下面漏出聊天页那条「回答由 AI 生成，仅供参考」灰带，
            //    看上去就像这个页面被从下面切掉了。
            //    这里把 Dialog 窗口改成真正的全屏绘制（decorFitsSystemWindows = false），
            //    面板才能贴到屏幕最底、把那一条盖住。
            val rootView = LocalView.current.rootView
            androidx.compose.runtime.LaunchedEffect(rootView) {
                val provider = rootView.parent as? androidx.compose.ui.window.DialogWindowProvider
                val w = provider?.window ?: return@LaunchedEffect
                androidx.core.view.WindowCompat.setDecorFitsSystemWindows(w, false)
                w.setLayout(
                    android.view.WindowManager.LayoutParams.MATCH_PARENT,
                    android.view.WindowManager.LayoutParams.MATCH_PARENT,
                )
                w.setBackgroundDrawable(
                    android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
                )
                // 遮罩保持半透明：窗口背景被清成透明，不显式给 dim 会完全没有遮罩
                w.setDimAmount(0.38f)
            }
            // 铺满全屏后，手势条区域会盖住底部标签，所以底部内边距要自己加上这一段。
            // 用 WindowInsets.getBottom(density) 直接取像素再转 Dp：
            // 它是对所有版本都稳定的成员函数，不依赖 PaddingValues 那几个扩展导入。
            val navDensity = LocalDensity.current
            val navBarBottom = with(navDensity) {
                WindowInsets.navigationBars.getBottom(this).toDp()
            }
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                // ⚠ 2026-12-06 二次修复：主人要的不是「空出来」，而是面板下方的白色要一直连到屏幕最底。
                //    原来面板底边和屏幕底之间那段露出的是聊天页的灰页脚（「回答由 AI 生成，仅供参考」），
                //    看上去像面板被从下面切掉、中间断了一截。
                //    这里在 Column 之下先铺一块同色（Surface）实心矩形，从面板底一直填到屏幕底；
                //    Column 绘制在它上面，所以正常高度下完全看不见这块，只有在面板没贴到底时才露出来 ——
                //    而那正是需要补白的地方。颜色与面板同 token，拼接处没有任何色差或缝。
                Box(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(navBarBottom + 120.dp)
                        .background(com.agentpad.workspace.ui.AColors.Surface),
                )
                Column(
                    Modifier
                        .fillMaxWidth()
                        // 按内容包高度：不再有多余空白（原来固定 52% 高度留下一条空白带）。
                        .wrapContentHeight(Alignment.Bottom)
                        .heightIn(max = 560.dp)
                        .offset {
                            androidx.compose.ui.unit.IntOffset(
                                0,
                                // 入场位移（越接近 1 越小）+ 下滑关闭位移
                                ((1f - enterAnim.value) * 180f).toInt() + animatedOffset.toInt(),
                            )
                        }
                        .graphicsLayer { alpha = 0.30f + 0.70f * enterAnim.value }
                        .pointerInput(sheetHeightPx.value) {
                            var startOffset = 0f
                            var velocity = 0f
                            detectVerticalDragGestures(
                                onDragStart = { startOffset = dragOffset.value },
                                onVerticalDrag = { change, dragAmount ->
                                    change.consume()
                                    velocity = dragAmount
                                    val next = (startOffset + dragAmount)
                                        .coerceIn(0f, sheetHeightPx.value + 400f)
                                    dragOffset.value = next
                                },
                                onDragEnd = {
                                    val h = sheetHeightPx.value
                                    val fastFlick = velocity > 18f
                                    if (dragOffset.value > h * 0.4f || fastFlick) {
                                        composeReasoningPicker.value = false
                                    } else {
                                        dragOffset.value = 0f
                                    }
                                },
                                onDragCancel = { dragOffset.value = 0f },
                            )
                        }
                        .onSizeChanged { sheetHeightPx.value = it.height.toFloat() }
                        .clip(
                            RoundedCornerShape(
                                topStart = 28.dp, topEnd = 28.dp,
                                bottomStart = 0.dp, bottomEnd = 0.dp,
                            ),
                        )
                        .background(com.agentpad.workspace.ui.AColors.Surface)
                        .padding(horizontal = 26.dp, vertical = 18.dp)
                        // 底部再留 18dp + 手势条高度：面板一直铺到屏幕底，
                        // 但「关闭/自动/低/中等/高/超高」这一行不会被手势条压住
                        .padding(bottom = 18.dp + navBarBottom),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    // 顶部拖柄
                    Box(
                        Modifier
                            .width(54.dp)
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(com.agentpad.workspace.ui.AColors.Line),
                    )
                    Spacer(Modifier.height(28.dp))
                    androidx.compose.material3.Text(
                        "调整模型思考深度",
                        fontSize = 26.sp,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                        color = com.agentpad.workspace.ui.AColors.Ink,
                    )
                    androidx.compose.material3.Text(
                        "#非所有模型都支持深度调整。请参考模型和提供商文档。",
                        fontSize = 13.sp,
                        color = com.agentpad.workspace.ui.AColors.InkSoft,
                        modifier = Modifier.padding(top = 10.dp, bottom = 24.dp),
                    )
                    val level = levels[selectedState.value]
                    androidx.compose.animation.Crossfade(
                        targetState = level,
                        animationSpec = androidx.compose.animation.core.tween(220),
                        label = "reasoning-icon",
                    ) { shown ->
                        androidx.compose.material3.Icon(
                            painter = androidx.compose.ui.res.painterResource(id = bulbIconRes(shown)),
                            contentDescription = null,
                            tint = if (shown == ReasoningLevel.OFF)
                                com.agentpad.workspace.ui.AColors.Ink
                            else com.agentpad.workspace.ui.AColors.Accent,
                            modifier = Modifier.width(52.dp).height(52.dp),
                        )
                    }
                    androidx.compose.animation.Crossfade(
                        targetState = level,
                        animationSpec = androidx.compose.animation.core.tween(200),
                        label = "reasoning-label",
                    ) { shown ->
                        androidx.compose.material3.Text(
                            if (shown == ReasoningLevel.MEDIUM) "中等" else shown.label,
                            fontSize = 23.sp,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                            color = com.agentpad.workspace.ui.AColors.Ink,
                            modifier = Modifier.padding(top = 6.dp, bottom = 22.dp),
                        )
                    }

                    // 分段轨：≤ 当前档位填充主题色
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(34.dp)
                            .onSizeChanged {
                                trackWidthPx.value = it.width.toFloat()
                            }
                            .pointerInput(Unit) {
                                detectDragGesturesAfterLongPress(
                                    onDragStart = { offset -> pickAtPosition(offset.x) },
                                    onDrag = { change, _ -> pickAtPosition(change.position.x) },
                                )
                            }
                            .clip(RoundedCornerShape(14.dp))
                            .background(com.agentpad.workspace.ui.AColors.SurfaceAlt),
                    ) {
                        levels.forEachIndexed { index, _ ->
                            Box(
                                Modifier
                                    .weight(1f)
                                    .height(34.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(
                                        androidx.compose.animation.animateColorAsState(
                                            targetValue = if (index <= selectedState.value)
                                                com.agentpad.workspace.ui.AColors.Accent
                                            else androidx.compose.ui.graphics.Color.Transparent,
                                            animationSpec = androidx.compose.animation.core.tween(220),
                                            label = "seg-fill",
                                        ).value,
                                    )
                                    .clickable { pick(index) },
                                contentAlignment = Alignment.Center,
                            ) {
                                androidx.compose.material3.Text(
                                    "•",
                                    fontSize = 18.sp,
                                    color = if (index <= selectedState.value)
                                        androidx.compose.ui.graphics.Color.White
                                    else com.agentpad.workspace.ui.AColors.Muted,
                                )
                            }
                        }
                    }

                    // 档位名：条形 + 文字，点击直接生效
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(top = 20.dp)
                            .onSizeChanged {
                                trackWidthPx.value = it.width.toFloat()
                            }
                            .pointerInput(Unit) {
                                detectDragGesturesAfterLongPress(
                                    onDragStart = { offset -> pickAtPosition(offset.x) },
                                    onDrag = { change, _ -> pickAtPosition(change.position.x) },
                                )
                            },
                    ) {
                        levels.forEachIndexed { index, lv ->
                            Column(
                                Modifier.weight(1f).clickable { pick(index) },
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Box(
                                    Modifier
                                        .width(36.dp)
                                        .height(6.dp)
                                        .clip(RoundedCornerShape(3.dp))
                                        .background(
                                            androidx.compose.animation.animateColorAsState(
                                                targetValue = if (index == selectedState.value)
                                                    com.agentpad.workspace.ui.AColors.Accent
                                                else com.agentpad.workspace.ui.AColors.LineSoft,
                                                animationSpec = androidx.compose.animation.core.tween(220),
                                                label = "tick-fill",
                                            ).value,
                                        ),
                                )
                                androidx.compose.material3.Text(
                                    if (lv == ReasoningLevel.MEDIUM) "中等" else lv.label,
                                    fontSize = 14.sp,
                                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                                    color = if (index == selectedState.value)
                                        com.agentpad.workspace.ui.AColors.Accent
                                    else com.agentpad.workspace.ui.AColors.InkSoft,
                                    modifier = Modifier.padding(top = 8.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * 「切换模型配置」· Compose 版。
     * 选择后的动作与原来的 setItems 回调逐行等价：
     * 切 activeProfileId → 同步输入栏模型名 → Toast → 再问要不要换模型。
     */
    @androidx.compose.runtime.Composable
    private fun ProfilePickerDialog() {
        if (!composeProfilePicker.value) return
        val profiles = androidx.compose.runtime.remember { ChatStore.apiProfiles(this) }
        val activeId = androidx.compose.runtime.remember { ChatStore.activeProfileId(this) }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { composeProfilePicker.value = false },
            containerColor = com.agentpad.workspace.ui.AColors.Surface,
            titleContentColor = com.agentpad.workspace.ui.AColors.Ink,
            title = {
                androidx.compose.material3.Text(
                    "切换模型配置",
                    fontSize = 16.sp,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                    color = com.agentpad.workspace.ui.AColors.Ink,
                )
            },
            text = {
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 380.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    profiles.forEach { p ->
                        val active = p.optString("id") == activeId
                        Box(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    composeProfilePicker.value = false
                                    ChatStore.setActiveProfileId(this@ChatActivity, p.optString("id"))
                                    composeModel.value = p.optString("model")
                                    Toast.makeText(
                                        this@ChatActivity,
                                        "已切换到「${p.optString("name")}」"
                                            + p.optString("model").takeIf { it.isNotBlank() }
                                                ?.let { " · $it" }.orEmpty(),
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                    maybeOfferModelSwitch(p)
                                }
                                .padding(vertical = 10.dp, horizontal = 4.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    androidx.compose.material3.Text(
                                        p.optString("name"),
                                        fontSize = 14.sp,
                                        fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                                        color = com.agentpad.workspace.ui.AColors.Ink,
                                    )
                                    androidx.compose.material3.Text(
                                        p.optString("model").ifBlank { "未设置模型" },
                                        fontSize = 11.sp,
                                        color = com.agentpad.workspace.ui.AColors.Muted,
                                        modifier = Modifier.padding(top = 3.dp),
                                    )
                                }
                                if (active) {
                                    androidx.compose.material3.Text(
                                        "✓",
                                        fontSize = 15.sp,
                                        color = com.agentpad.workspace.ui.AColors.Success,
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                androidx.compose.material3.TextButton(
                    onClick = { composeProfilePicker.value = false },
                ) {
                    androidx.compose.material3.Text(
                        "取消", fontSize = 14.sp,
                        color = com.agentpad.workspace.ui.AColors.Muted,
                    )
                }
            },
        )
    }

    /**
     * 「选择模型」· Compose 版。
     * 选择结果仍交给 pickModel()，保持「写入配置 + hub_model + 输入栏同步」不变。
     */
    @androidx.compose.runtime.Composable
    private fun ModelPickerDialog() {
        val target = composeModelPicker.value ?: return
        val profile = target.first
        val items = target.second

        // 展开/收起动画：Dialog 一打开就组合，这里用 shown 从 false→true 触发入场，
        // 关闭时 Dialog 整体销毁，底层布局原样恢复。
        val shown = androidx.compose.runtime.remember {
            androidx.compose.runtime.mutableStateOf(false)
        }
        androidx.compose.runtime.LaunchedEffect(Unit) { shown.value = true }

        androidx.compose.ui.window.Dialog(
            onDismissRequest = { composeModelPicker.value = null },
            properties = androidx.compose.ui.window.DialogProperties(
                usePlatformDefaultWidth = false,
                dismissOnClickOutside = true,
            ),
        ) {
            // ⚠ 2026-12-06「展开覆盖 / 收起复原」：
            //   面板做成独立窗口里的浮层（覆盖式），**不参与底层布局测量**：
            //   展开时不会把消息列表、输入框挤上去；关闭时整层移除，
            //   底层一个像素都没动，自然回到原布局。
            val rootView = LocalView.current.rootView
            androidx.compose.runtime.LaunchedEffect(rootView) {
                val provider = rootView.parent as? androidx.compose.ui.window.DialogWindowProvider
                val w = provider?.window ?: return@LaunchedEffect
                androidx.core.view.WindowCompat.setDecorFitsSystemWindows(w, false)
                w.setLayout(
                    android.view.WindowManager.LayoutParams.MATCH_PARENT,
                    android.view.WindowManager.LayoutParams.MATCH_PARENT,
                )
                w.setBackgroundDrawable(
                    android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
                )
                w.setDimAmount(0.38f)
            }

            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                androidx.compose.animation.AnimatedVisibility(
                    visible = shown.value,
                    enter = androidx.compose.animation.slideInVertically(
                        animationSpec = androidx.compose.animation.core.tween(
                            durationMillis = 320,
                            easing = androidx.compose.animation.core.CubicBezierEasing(0f, 0f, 0.2f, 1f),
                        ),
                        initialOffsetY = { it / 2 },
                    ) + androidx.compose.animation.fadeIn(
                        animationSpec = androidx.compose.animation.core.tween(240),
                    ),
                    exit = androidx.compose.animation.slideOutVertically(
                        animationSpec = androidx.compose.animation.core.tween(240),
                        targetOffsetY = { it / 2 },
                    ) + androidx.compose.animation.fadeOut(
                        animationSpec = androidx.compose.animation.core.tween(180),
                    ),
                ) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .wrapContentHeight(Alignment.Bottom)
                            .heightIn(max = 520.dp)
                            .clip(
                                RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
                            )
                            .background(com.agentpad.workspace.ui.AColors.Surface)
                            .padding(horizontal = 22.dp, vertical = 18.dp)
                            // 底部留白：面板一直铺到屏幕底，取消按钮不贴手势条
                            .padding(bottom = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(
                            Modifier
                                .width(54.dp)
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(com.agentpad.workspace.ui.AColors.Line),
                        )
                        androidx.compose.material3.Text(
                            "选择模型",
                            fontSize = 20.sp,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                            color = com.agentpad.workspace.ui.AColors.Ink,
                            modifier = Modifier.padding(top = 18.dp),
                        )
                        androidx.compose.material3.Text(
                            profile.optString("name"),
                            fontSize = 12.sp,
                            color = com.agentpad.workspace.ui.AColors.Muted,
                            modifier = Modifier.padding(top = 4.dp, bottom = 12.dp),
                        )
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(max = 340.dp)
                                .verticalScroll(rememberScrollState()),
                        ) {
                            items.forEachIndexed { index, model ->
                                val current = model == profile.optString("model")
                                Box(
                                    Modifier.fillMaxWidth()
                                        // 动效：列表逐条淡入上浮（最多延迟到第 10 条）
                                        .fadeSlideIn(
                                            delayMillis = index.coerceAtMost(10) * 28,
                                            durationMillis = 260,
                                            fromY = 8.dp,
                                        )
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable {
                                            composeModelPicker.value = null
                                            pickModel(profile, model)
                                        }
                                        .padding(vertical = 11.dp, horizontal = 6.dp),
                                ) {
                                    androidx.compose.material3.Text(
                                        if (current) "✓ $model" else model,
                                        fontSize = 14.sp,
                                        color = if (current) com.agentpad.workspace.ui.AColors.Success
                                        else com.agentpad.workspace.ui.AColors.Ink,
                                    )
                                }
                            }
                        }
                        androidx.compose.material3.TextButton(
                            onClick = { composeModelPicker.value = null },
                            modifier = Modifier.padding(top = 6.dp),
                        ) {
                            androidx.compose.material3.Text(
                                "保持当前模型",
                                fontSize = 13.sp,
                                color = com.agentpad.workspace.ui.AColors.Muted,
                            )
                        }
                    }
                }
            }
        }
    }

    /**
     * 「压缩任务进行中」冲突弹窗 · Compose 版。
     * 两个按钮语义与原 setNegativeButton/setPositiveButton 完全一致。
     */
    @androidx.compose.runtime.Composable
    private fun CompressConflictDialog() {
        if (!composeCompressConflict.value) return
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { composeCompressConflict.value = false },
            containerColor = com.agentpad.workspace.ui.AColors.Surface,
            titleContentColor = com.agentpad.workspace.ui.AColors.Ink,
            textContentColor = com.agentpad.workspace.ui.AColors.InkSoft,
            title = {
                androidx.compose.material3.Text(
                    "压缩任务进行中",
                    fontSize = 16.sp,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                    color = com.agentpad.workspace.ui.AColors.Ink,
                )
            },
            text = {
                androidx.compose.material3.Text(
                    "当前已有一轮上下文压缩在后台运行（可能是自动压缩触发）。\n要现在取消它、改为手动压缩吗？",
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = com.agentpad.workspace.ui.AColors.InkSoft,
                )
            },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    composeCompressConflict.value = false
                    cancelContextCompression()
                    showCompressionDialog()
                }) {
                    androidx.compose.material3.Text(
                        "取消并手动压缩", fontSize = 13.sp,
                        color = com.agentpad.workspace.ui.AColors.Accent,
                    )
                }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(
                    onClick = { composeCompressConflict.value = false },
                ) {
                    androidx.compose.material3.Text(
                        "等它跑完", fontSize = 13.sp,
                        color = com.agentpad.workspace.ui.AColors.Muted,
                    )
                }
            },
        )
    }

    /**
     * 「压缩上下文 / 继续压缩」参数弹窗 · Compose 版。
     * 三个输入与原来的 EditText 一一对应：摘要目标 tokens、保留最近消息数、附加要求。
     * 开始压缩时仍按原范围夹紧（300..8000 / 4..128）。
     */
    @androidx.compose.runtime.Composable
    private fun CompressSetupDialog() {
        val round = composeCompressSetup.value ?: return
        val existing = androidx.compose.runtime.remember { ChatStore.loadContextCompression(this, session.id) }
        val targetState = androidx.compose.runtime.remember {
            androidx.compose.runtime.mutableStateOf("2000")
        }
        val keepState = androidx.compose.runtime.remember {
            androidx.compose.runtime.mutableStateOf((existing?.keepRecentMessages ?: 32).toString())
        }
        val extraState = androidx.compose.runtime.remember {
            androidx.compose.runtime.mutableStateOf("")
        }
        val tip = if (round == 0) {
            "原始聊天记录不会被删除。压缩后请求只携带摘要和最近消息，可随时撤回。\n压缩次数没有上限，可以反复继续压缩。"
        } else {
            "已完成 $round 轮压缩。这次是第 ${round + 1} 轮：会把「上一轮摘要 + 这段新对话」合并成一份新摘要，" +
                "旧内容不会丢失。压缩次数没有上限，可随时撤回全部压缩。"
        }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { composeCompressSetup.value = null },
            containerColor = com.agentpad.workspace.ui.AColors.Surface,
            titleContentColor = com.agentpad.workspace.ui.AColors.Ink,
            textContentColor = com.agentpad.workspace.ui.AColors.InkSoft,
            title = {
                androidx.compose.material3.Text(
                    if (round == 0) "压缩上下文" else "继续压缩上下文（第 ${round + 1} 次）",
                    fontSize = 16.sp,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                    color = com.agentpad.workspace.ui.AColors.Ink,
                )
            },
            text = {
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    androidx.compose.material3.Text(
                        tip, fontSize = 12.sp, lineHeight = 18.sp,
                        color = com.agentpad.workspace.ui.AColors.Muted,
                        modifier = Modifier.padding(bottom = 12.dp),
                    )
                    androidx.compose.material3.OutlinedTextField(
                        value = targetState.value,
                        onValueChange = { v -> targetState.value = v.filter { it.isDigit() } },
                        label = { androidx.compose.material3.Text("摘要目标 token 数") },
                        placeholder = { androidx.compose.material3.Text("例如 2000") },
                        singleLine = true,
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            keyboardType = androidx.compose.ui.text.input.KeyboardType.Number,
                        ),
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    )
                    androidx.compose.material3.OutlinedTextField(
                        value = keepState.value,
                        onValueChange = { v -> keepState.value = v.filter { it.isDigit() } },
                        label = { androidx.compose.material3.Text("保留最近消息数") },
                        placeholder = { androidx.compose.material3.Text("例如 32") },
                        singleLine = true,
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            keyboardType = androidx.compose.ui.text.input.KeyboardType.Number,
                        ),
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    )
                    androidx.compose.material3.OutlinedTextField(
                        value = extraState.value,
                        onValueChange = { extraState.value = it },
                        label = { androidx.compose.material3.Text("附加要求（可选）") },
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    val t = targetState.value.toIntOrNull()?.coerceIn(300, 8000) ?: 2000
                    val k = keepState.value.toIntOrNull()?.coerceIn(4, 128) ?: 32
                    val extra = extraState.value
                    composeCompressSetup.value = null
                    startContextCompression(t, k, extra)
                }) {
                    androidx.compose.material3.Text(
                        "开始压缩", fontSize = 14.sp,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                        color = com.agentpad.workspace.ui.AColors.Accent,
                    )
                }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(
                    onClick = { composeCompressSetup.value = null },
                ) {
                    androidx.compose.material3.Text(
                        "取消", fontSize = 14.sp,
                        color = com.agentpad.workspace.ui.AColors.Muted,
                    )
                }
            },
        )
    }

    /**
     * 「上下文压缩中」进度弹窗 · Compose 版。
     * 取消语义与原 setNegativeButton / setOnCancelListener 完全一致：
     * 两条路径都调 cancelContextCompression()（它会 ++ 代次并断开连接）。
     */
    @androidx.compose.runtime.Composable
    private fun CompressProgressDialog() {
        val text = composeCompressProgress.value ?: return
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { cancelContextCompression() },
            containerColor = com.agentpad.workspace.ui.AColors.Surface,
            titleContentColor = com.agentpad.workspace.ui.AColors.Ink,
            textContentColor = com.agentpad.workspace.ui.AColors.InkSoft,
            title = {
                androidx.compose.material3.Text(
                    "上下文压缩中",
                    fontSize = 16.sp,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                    color = com.agentpad.workspace.ui.AColors.Ink,
                )
            },
            text = {
                androidx.compose.material3.Text(
                    text,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = com.agentpad.workspace.ui.AColors.InkSoft,
                )
            },
            confirmButton = {},
            dismissButton = {
                androidx.compose.material3.TextButton(
                    onClick = { cancelContextCompression() },
                ) {
                    androidx.compose.material3.Text(
                        "取消", fontSize = 14.sp,
                        color = com.agentpad.workspace.ui.AColors.Muted,
                    )
                }
            },
        )
    }

    /** Cut the session back to just before this message (used by 重新发送/回溯). */
    private fun chatStore_rewindTo(message: ChatStore.Message): Boolean {
        val prior = ChatStore.loadSession(this, session.id)?.messages.orEmpty()
        val index = prior.indexOfFirst { it.id == message.id }
        if (index < 0) return false
        val keep = if (message.role == "user") index else index
        return ChatStore.rewindToIndex(this, session.id, keep)
    }

    private fun deleteMessage(message: ChatStore.Message) {
        ChatStore.deleteMessage(this, session.id, message.id)
        refreshComposeMessages()
    }

    private fun shareMessage(text: String) {
        if (text.isBlank()) return
        val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(android.content.Intent.EXTRA_TEXT, text)
        }
        startActivity(android.content.Intent.createChooser(intent, "分享消息"))
    }

    private fun forkFrom(text: String) {
        if (busy) { Toast.makeText(this, "请先等待当前回复结束", Toast.LENGTH_SHORT).show(); return }
        if (!ChatStore.rewindFromUser(this, session.id, text)) return
        syncSessionFromStore()
        refreshComposeMessages()
        Toast.makeText(this, "已回溯，可编辑后重新发送", Toast.LENGTH_SHORT).show()
    }

    /** Model/profile picker — shared by the composer chip and the legacy slot.
     *
     *  设计原则（为什么这么改）：
     *  「切换配置」和「换模型」是两件事。切换配置是纯本地动作，只改
     *  activeProfileId，不联网、不弹错。换模型才需要模型列表，且列表来源
     *  按「配置固定表 → 本地缓存 → 在线 /models」逐级兜底，任何一级失败都
     *  降级到下一种，绝不因为拉不到列表就报错。 */
    private fun showModelPicker() {
        // ⚠ 2026-12-06 修：原来是 AlertDialog.Builder + setItems，系统弹窗，
        //   跟 AColors 完全无关，切主题不变、深色也不跟。
        //   现在只负责打开 Compose 版（见 ProfilePickerDialog），选择逻辑原样留在那边。
        composeProfilePicker.value = true
    }

    /** 切完配置后，仅当「能拿到模型清单」时才提示换模型。
     *  拿不到清单（固定表为空 + 无缓存 + 网络不可用）就安静跳过 —— 配置已经切好了。 */
    private fun maybeOfferModelSwitch(picked: JSONObject) {
        // 固定模型表（default2 / sponsor 这类）→ 直接给列表。
        val fixed = picked.optJSONArray("fixedModels")
        if (fixed != null && fixed.length() > 0) {
            val items = Array(fixed.length()) { k -> fixed.optString(k) }
            showModelList(picked, items)
            return
        }
        // 官方模型（hub）：必须联网拿清单，但失败也只是「不提示」，不报错。
        if (picked.optBoolean("hub", false)) {
            val hubToken = com.agentpad.workspace.data.UserStore.token(this)
            if (hubToken.isBlank()) return   // 没登录就不弹，切配置本身已完成
            ChatStore.fetchHubModels(this, hubToken) { hubModels, _ ->
                if (hubModels.isNotEmpty()) {
                    ChatStore.saveCachedModels(this, "hub", hubModels)
                    showModelList(picked, hubModels.toTypedArray())
                }
            }
            return
        }
        // 普通自定义配置：先用本地缓存，缓存没有才联网去拉。
        val cached = ChatStore.cachedModels(this, picked.optString("id"))
        if (cached.isNotEmpty()) {
            showModelList(picked, cached.toTypedArray())
            return
        }
        val base = picked.optString("url").trimEnd('/')
        val key = picked.optString("key")
        if (base.isBlank() || key.isBlank()) return   // 配置没填全，不弹提示
        Thread {
            val models = ChatStore.fetchModelsFrom(base, key)
            if (models.isEmpty()) return@Thread
            ChatStore.saveCachedModels(this, picked.optString("id"), models)
            runOnUiThread { showModelList(picked, models.toTypedArray()) }
        }.start()
    }

    /** 展示某配置下的模型清单；选中的模型立即生效。 */
    private fun showModelList(profile: JSONObject, items: Array<String>) {
        if (items.isEmpty()) return
        // 同上：系统弹窗改成 Compose，选择结果仍走原来的 pickModel()。
        composeModelPicker.value = profile to items.toList()
    }

    private fun pickModel(profile: JSONObject, model: String) {
        ChatStore.updateProfile(
            this, profile.optString("id"), profile.optString("name"),
            profile.optString("url"), profile.optString("key"), model,
        )
        // 官方模型额外写一份 hub_model，保证 ApiConfigActivity 与这里读取一致。
        if (profile.optBoolean("hub", false)) ChatStore.saveHubModel(this, model)
        composeModel.value = model
        Toast.makeText(this, "已切到模型：$model", Toast.LENGTH_SHORT).show()
    }

    private fun refreshChatTitle() {
        val s = ChatStore.loadSession(this, session.id) ?: session
        val shown = s.title
        // 原生 TextView 已随旧顶部栏一起移除，现在只喂 Compose 顶部栏。
        topBarTitle.value = shown
    }

    override fun onResume() {
        super.onResume()
        // ★ 先置前台标志：下面的补刷新才有意义
        appInForeground = true
        if (::session.isInitialized) {
            if (ChatStore.loadSession(this, session.id) == null) { finish(); return }
            getSharedPreferences("navigation_prefs", MODE_PRIVATE).edit().putString("last_session_id", session.id).apply()
        }
        // 从「设置 → 技能」返回时技能可能刚被导入 / 启停 / 删除：
        // 重新注册一次，让 <skill_catalog> 和 use_skill 的工具描述立刻反映最新状态。
        // 不刷新的话，聊天页停留期间新导入的技能模型永远看不到 —— 这正是
        // 「导入了还是要靠口令激活」的一个来源。
        if (::toolRegistry.isInitialized) {
            // 放后台线程：loadSkills 要扫技能目录并逐个解析 SKILL.md frontmatter，
            // 内置技能 20+ 时在主线程做会掉帧。
            Thread { runCatching { toolRegistry.loadSkills() } }.start()
        }
        val legacy = com.agentpad.workspace.ui.ThemeStore.legacyUi.value
        if (legacy != previousLegacyUi) {
            previousLegacyUi = legacy
            closeSidebar()
            sessionDrawerVisible.value = false
        }
        if (::binding.isInitialized) {
            releaseInputFocus()
            com.agentpad.workspace.ai.BrowserTools.bindActivity(this)
            // 从 AgentBrowserActivity 回来时 WebView 还挂在那个 Activity 的 slot 上，
            // 接管层会变成一块空白。这里重新挂回自己的 slot（幂等，没变化就什么都不做）。
            if (binding.aiBrowserLayer.visibility == android.view.View.VISIBLE) {
                ensureBrowserAttached()
            }
            // An existing chat Activity may return from history after its folder binding changed.
            if (::sessionWorkspace.isInitialized && !busy) {
                val resolved = ChatStore.workspaceDir(this, session.id)
                if (resolved.absolutePath != sessionWorkspace.absolutePath) {
                    sessionWorkspace = ChatStore.setCurrentWorkspace(this, session.id)
                    val registry = ToolRegistry(this, sessionWorkspace, session.id) {
                        runOnUiThread { refreshPlanPanel(); refreshComposeMessages() }
                    }
                    toolRegistry = registry
                    Thread { runCatching { registry.loadRemoteTools() } }.start()
                }
            }
            refreshChatTitle()
            // Existing conversations can obtain a subject title immediately on open.
            if (!busy && !composeStreaming.value) runCatching { maybeAutoTitle() }
            // 从主题页 / 背景页返回时重新上色
            runCatching { applyThemeToNativeUi() }
            runCatching { reloadChatBackground() }
            // 后台期间流式刷新被完全跳过（只记脏标记），
            // 回前台时把这段时间的内容一次性补上 —— 只要一次，不是几百次。
            if (streamRefreshDirtyWhileBackground || composeStreaming.value || composeBusy.value) {
                streamRefreshDirtyWhileBackground = false
                lastStreamRefreshAt = android.os.SystemClock.uptimeMillis()
                runCatching { refreshComposeMessages() }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        // ★ 置后台标志：流式刷新从此只记脏标记，不写任何 Compose 状态。
        //   这是「切后台回来卡死」的根因修复点。
        appInForeground = false
        // 清掉已排队的节流回调，避免它在后台白白唤起主线程
        runCatching { streamRefreshHandler.removeCallbacks(streamRefreshRunnable) }
        streamRefreshPending = false
    }

    /** Handle reordered instances and external entry points; a different ID gets its own engine. */
    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        val targetId = intent.getStringExtra("session_id")
        if (targetId != null && ::session.isInitialized && targetId != session.id) {
            startActivity(Intent(this, ChatActivity::class.java).putExtra("session_id", targetId))
            return
        }
        setIntent(intent)
        releaseInputFocus()
        runCatching {
            refreshChatTitle()
            refreshComposeMessages()
        }
    }

    // ---- Full history rendering (no pagination) ----
    // Every message lives in the View tree. The per-session store keeps reads
    // cheap and tool results render as summaries, so this stays responsive;
    // jump/locate can always find any message without window gymnastics.
    /**
     * Render a complete immutable store snapshot in one transaction-like pass.
     * The old frame-chunked renderer allowed send/tool callbacks to mutate the
     * same container while a stale snapshot was still being appended. That was
     * the source of duplicated bubbles and history overwrites.
     */
    /** Render one message (any kind) into the container. */
    /** Append a new round's calls to an existing (live) group so consecutive
     *  pure-tool rounds render as ONE "工具 ×N" block. Re-opens the body. */
    /** One tool call inside a group: name + status chip, expandable args, result preview. */
    // ---- Ordered-part renderers (RikkaHub-style assistant message) ----

    /**
     * One collapsible block containing consecutive steps (reasoning / tool),
     * mirroring RikkaHub's ThinkingBlock. A step is either a reasoning
     * paragraph or a tool line — never the answer body.
     */
    /**
     * RikkaHub's ChatMessage layout: consecutive thinking steps (reasoning +
     * tool) become ONE chain-of-thought card; a Text part ends the chain and is
     * rendered as the answer below it. Used by history AND live turns.
     */
    /**
     * RikkaHub ChainOfThought: a rounded card listing steps on a vertical
     * timeline. Steps collapse to the last 2 when there are more than 2.
     */
    /** One chain-of-thought step: icon + label, optionally expandable content. */
    /** Re-render one assistant bubble from its parts (live + history). */
    /** A markdown-rendered answer block. */
    // (Pagination removed — full render with per-session store + summarized tool results.)

    // ---- Native list renderers removed ----
    // The transcript renders in Compose (ui/AgentChatMessages.kt and
    // ui/MarkdownView.kt); this Activity no longer builds message views.

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}