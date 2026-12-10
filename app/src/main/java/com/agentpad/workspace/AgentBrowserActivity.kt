package com.agentpad.workspace

import android.os.Bundle
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.agentpad.workspace.ai.BrowserSession
import com.agentpad.workspace.ui.*

/**
 * Agent 浏览器 —— 「离屏渲染 + 随时接管」的可视化外壳。
 *
 * 【它和 ChatActivity 里那层浮层的关系】
 *   底层都是同一个 [BrowserSession]（全局唯一一个 WebView）。
 *   ChatActivity 的 ai_browser_layer 是「AI 主动把页面甩给你」时的接管层；
 *   这个 Activity 是「你自己想看 / 想自己点」时的完整页面。
 *   两者不会同时显示：谁 attach，WebView 就挂在谁的 slot 里
 *   （[BrowserSession.attach] 会把它从旧父容器移过来）。
 *
 * 【为什么不自己 new 一个 WebView】
 *   那会让 AI 那边的会话和用户这边看到的变成两个不同的页面，
 *   「AI 打开 → 你接管 → 交回 AI 继续读」这条链路就断了。
 *   所以这里必须复用同一个 session。
 *
 * 【要求对应的四件事】
 *   · 离屏打开网页、保持可接管会话 → 复用 BrowserSession（WebView 永不销毁重建）
 *   · 阅读网页、提取正文与链接       → 模型侧 browser_read
 *   · 网页交互（查找 / 点击 / 输入）  → 模型侧 browser_find / click / type
 *   · 页面截图交给视觉模型           → 模型侧 browser_screenshot
 *   这个页面负责「看得见 + 能手动操作」，那 6 个工具负责「AI 能操作」，
 *   两边操作的是同一个 WebView —— 用户手点过的状态，AI 下一轮就读得到。
 */
class AgentBrowserActivity : ComponentActivity() {

    /** 页面状态变化的刷新计数器（BrowserSession 是普通 object，不会自己触发重组）。 */
    private var tick by mutableStateOf(0)

    /** WebView 当前挂在哪个容器里。Activity 从后台回来时要重新 attach 一次。 */
    private var slot: FrameLayout? = null

    private fun toast(msg: String) =
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        // 「页面移交」入口：任何地方 startActivity(EXTRA_URL) 都能把链接交给
        // 这个内置浏览器，而不是甩给系统浏览器。AI 与用户看到的是同一个实例。
        val incoming = intent?.getStringExtra(EXTRA_URL)?.trim().orEmpty()
        if (incoming.isNotEmpty()) {
            pendingUrl = incoming
            intent?.removeExtra(EXTRA_URL)
        }
        setContent { AgentTheme { Content() } }
    }

    /** onCreate 收到、等 slot 就绪后再加载的 URL。 */
    private var pendingUrl: String = ""

    companion object {
        /** 交给内置浏览器的目标地址。 */
        const val EXTRA_URL = "url"
    }

    override fun onResume() {
        super.onResume()
        // WebView 可能被 ChatActivity 的接管浮层抢走过，回来要重新挂到自己的 slot
        slot?.let { s ->
            if (BrowserSession.isAlive) {
                runCatching { BrowserSession.attach(s) }
            }
        }
        tick++
    }

    override fun onDestroy() {
        // 只把 WebView 从自己的容器里摘下来，**不销毁会话** ——
        // 用户回到对话后 AI 还要接着用同一个页面（这是「可接管」的前提）。
        // 不摘的话，已销毁的 FrameLayout 会一直持有 WebView，泄漏整个 Activity。
        runCatching {
            val wv = slot?.getChildAt(0)
            if (wv != null) slot?.removeView(wv)
        }
        super.onDestroy()
    }

    /** 把用户输入的「网址或域名」补成完整 URL；看着不像域名就返回 null。 */
    private fun normalizeUrl(raw: String): String? {
        val t = raw.trim()
        if (t.isEmpty()) return null
        return when {
            t.startsWith("http://") || t.startsWith("https://") -> t
            // 没写协议：看着像域名才补 https（避免把搜索词当成网址）
            t.contains('.') && !t.contains(' ') -> "https://$t"
            else -> null
        }
    }

    @Composable
    private fun Content() {
        var address by remember { mutableStateOf(BrowserSession.currentUrl()) }

        // BrowserSession 状态变化 → 触发重组 + 地址栏跟随重定向。
        // ⚠ 退出时必须把**原来的**回调还回去，不能直接置 null：
        //   ChatActivity 的接管浮层也用这个回调刷新顶栏，置 null 会让它变哑巴。
        DisposableEffect(Unit) {
            val prev = BrowserSession.onUiStateChanged
            BrowserSession.onUiStateChanged = {
                runOnUiThread {
                    tick++
                    val u = BrowserSession.currentUrl()
                    if (u.isNotBlank()) address = u
                }
            }
            onDispose { BrowserSession.onUiStateChanged = prev }
        }

        val revision = tick
        val st = remember(revision) { BrowserSession.state() }
        val progress = remember(revision) { BrowserSession.progressPercent() }
        val hasPage = st.url.isNotBlank()

        fun open(raw: String) {
            val url = normalizeUrl(raw)
            if (url == null) {
                toast("请输入网址，例如 example.com")
                return
            }
            address = url
            // 两种情况要区分：
            //   · 首次进入 —— BrowserSurface 的 factory 已经 attach 过，直接 load 即可；
            //   · 用户点过「关闭并回收」—— webView 已销毁，此时 load() 会静默 return。
            //     必须拿回 slot 重新 attach（attach 在 webView 为 null 时会新建一个），
            //     否则「输入网址 → 什么都没发生」，用户完全看不出问题在哪。
            slot?.let { s -> if (!BrowserSession.isAlive) BrowserSession.attach(s) }
            BrowserSession.load(url)
            tick++
        }

        AgentPage {
            // ---------- 返回 ----------
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth()) {
                Box(
                    Modifier.size(40.dp).clip(RoundedCornerShape(12.dp))
                        .clickable { finish() },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回",
                        tint = AColors.Ink, modifier = Modifier.size(22.dp),
                    )
                }
            }

            // ---------- 大标题 ----------
            Spacer(Modifier.height(6.dp))
            Text(
                "Agent 浏览器", fontSize = 30.sp,
                fontWeight = FontWeight.Bold, color = AColors.Ink,
            )
            Spacer(Modifier.height(14.dp))

            // ---------- 地址栏 ----------
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                    .background(AColors.SurfaceAlt)
                    .padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Outlined.Language, contentDescription = null,
                    tint = AColors.Muted, modifier = Modifier.size(19.dp),
                )
                Spacer(Modifier.width(8.dp))
                Box(Modifier.weight(1f)) {
                    AgentTextField(
                        value = address,
                        onValueChange = { address = it },
                        placeholder = "网址或域名",
                        singleLine = true,
                    )
                }
                Box(
                    Modifier.size(34.dp).clip(RoundedCornerShape(10.dp))
                        .clickable { open(address) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.AutoMirrored.Outlined.ArrowForward, contentDescription = "打开",
                        tint = AColors.Accent, modifier = Modifier.size(20.dp),
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            // ---------- 浏览器卡片 ----------
            Column(
                Modifier.weight(1f).fillMaxWidth()
                    .clip(RoundedCornerShape(ADimens.CardRadius))
                    .background(AColors.SurfaceAlt),
            ) {
                // 工具栏
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ToolbarIcon(Icons.AutoMirrored.Outlined.ArrowBack, "后退", enabled = hasPage) {
                        if (BrowserSession.canGoBack()) BrowserSession.goBack() else toast("没有上一页")
                    }
                    ToolbarIcon(Icons.AutoMirrored.Outlined.ArrowForward, "前进", enabled = hasPage) {
                        if (BrowserSession.canGoForward()) BrowserSession.goForward() else toast("没有下一页")
                    }
                    ToolbarIcon(Icons.Outlined.Sync, "刷新", enabled = hasPage) {
                        BrowserSession.reload()
                    }

                    Text(
                        st.title.ifBlank { "Agent 浏览器" },
                        fontSize = 13.sp, color = AColors.Ink,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
                    )

                    ToolbarIcon(Icons.Outlined.OpenInNew, "在系统浏览器打开", enabled = hasPage) {
                        val u = BrowserSession.currentUrl()
                        if (u.isBlank()) {
                            toast("还没有打开网页")
                        } else {
                            runCatching {
                                startActivity(
                                    android.content.Intent(
                                        android.content.Intent.ACTION_VIEW,
                                        android.net.Uri.parse(u),
                                    )
                                )
                            }
                        }
                    }
                    ToolbarIcon(Icons.Outlined.DeleteOutline, "关闭并回收", enabled = st.alive) {
                        BrowserSession.destroy()
                        address = ""
                        tick++
                        toast("已关闭浏览器会话")
                    }
                }

                Box(Modifier.fillMaxWidth().height(1.dp).background(AColors.LineSoft))

                // 进度条
                if (st.loading && progress in 1..99) {
                    Box(Modifier.fillMaxWidth().height(2.dp).background(AColors.LineSoft)) {
                        Box(
                            Modifier.fillMaxWidth(progress / 100f).height(2.dp)
                                .background(AColors.Accent),
                        )
                    }
                }

                // 内容区：WebView 容器**始终**存在（否则第一次打开网页时无处可挂，
                // 会陷入「没页面→不创建 WebView→永远没页面」的死锁）；
                // 没有页面时用空状态覆盖在上面。
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    BrowserSurface()
                    if (!hasPage) EmptyBrowserState()
                }
            }

            Spacer(Modifier.height(12.dp))
            Text(
                when {
                    st.loading -> "加载中…"
                    hasPage && st.handed -> "控制权在你手上 · 处理完回到对话点「交给 AI」"
                    hasPage -> "页面只在应用内打开 · AI 与你共用同一个会话"
                    else -> "输入网址，或让 AI 打开网页。页面只在应用内打开。"
                },
                fontSize = 11.sp, color = AColors.Faint,
            )
            Spacer(Modifier.height(10.dp))
        }
    }

    /** WebView 的家。常驻组合，保证任何时候都有容器可以 attach。 */
    @Composable
    private fun BrowserSurface() {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                FrameLayout(ctx).also { s ->
                    slot = s
                    // attach 幂等：WebView 已存在就只是把它搬到这个 slot
                    runCatching { BrowserSession.attach(s) }
                    // 从别处「移交」进来的链接：容器一就绪就加载，不用用户再点一次
                    if (pendingUrl.isNotEmpty()) {
                        val target = pendingUrl
                        pendingUrl = ""
                        runCatching { BrowserSession.load(target) }
                        tick++
                    }
                }
            },
        )
    }

    /** 空状态：照参考截图的样式 —— 圆角方块里一个地球 + 两行说明。 */
    @Composable
    private fun EmptyBrowserState() {
        Column(
            Modifier.fillMaxSize().background(AColors.SurfaceAlt).padding(horizontal = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(
                Modifier.size(96.dp).clip(RoundedCornerShape(28.dp))
                    .background(AColors.AccentGhost),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Outlined.Language, contentDescription = null,
                    tint = AColors.Accent, modifier = Modifier.size(46.dp),
                )
            }
            Spacer(Modifier.height(24.dp))
            Text(
                "浏览器尚未打开网页", fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold, color = AColors.Ink,
            )
            Spacer(Modifier.height(10.dp))
            Text(
                "输入网址，或让 AI 读取网页。\n页面只在应用内打开。",
                fontSize = 13.sp, color = AColors.Muted,
                lineHeight = 20.sp,
                textAlign = TextAlign.Center,
            )
        }
    }

    /** 工具栏上的小图标按钮，[enabled] 为 false 时变灰且不响应点击。 */
    @Composable
    private fun ToolbarIcon(
        icon: ImageVector,
        label: String,
        enabled: Boolean = true,
        onClick: () -> Unit,
    ) {
        Box(
            Modifier.size(36.dp).clip(RoundedCornerShape(10.dp))
                .clickable(enabled = enabled) { onClick() },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                icon, contentDescription = label,
                tint = if (enabled) AColors.InkSoft else AColors.Faint,
                modifier = Modifier.size(19.dp),
            )
        }
    }
}
